"""Redis Streams consumer for EVT-006 (catalog-events / ProductChanged)."""

import asyncio
import logging
import time
from collections.abc import Callable, Mapping
from typing import Any

from redis.asyncio import Redis
from redis.exceptions import RedisError, ResponseError
from sqlalchemy.exc import (
    DataError,
    DBAPIError,
    DisconnectionError,
    IntegrityError,
    InterfaceError,
    OperationalError,
)
from sqlalchemy.exc import TimeoutError as SQLAlchemyTimeoutError
from sqlalchemy.orm import sessionmaker
from starlette.concurrency import run_in_threadpool

from app.core.config import Settings
from app.core.database import create_db_engine
from app.services.product_changed_handler import (
    EVENT_TYPE,
    InvalidEventError,
    ProductChangedHandler,
    parse_event_envelope,
)

ERROR_MAX_LENGTH = 500
_OUTAGE_SQLSTATE_PREFIXES = ("08", "40", "53", "57", "58")

log = logging.getLogger(__name__)


def _extract_sqlstate(exc: BaseException) -> str | None:
    orig = getattr(exc, "orig", None)
    if orig is None:
        return None
    for attr in ("sqlstate", "pgcode"):
        code = getattr(orig, attr, None)
        if isinstance(code, str) and code:
            return code
    return None


def _is_unique_violation(exc: IntegrityError) -> bool:
    sqlstate = _extract_sqlstate(exc)
    if sqlstate == "23505":
        return True
    orig_text = str(getattr(exc, "orig", "")).lower()
    return "unique constraint" in orig_text or "duplicate key" in orig_text


def _is_outage(exc: BaseException) -> bool:
    """DB/Redis/network infrastructure outage: retry without counting attempts."""
    if isinstance(
        exc,
        (
            RedisError,
            OperationalError,
            InterfaceError,
            DisconnectionError,
            SQLAlchemyTimeoutError,
            TimeoutError,
            OSError,
        ),
    ):
        return True
    if isinstance(exc, DBAPIError):
        if getattr(exc, "connection_invalidated", False):
            return True
        sqlstate = _extract_sqlstate(exc)
        if sqlstate is not None and sqlstate.startswith(_OUTAGE_SQLSTATE_PREFIXES):
            return True
    return False


def _is_permanent(exc: BaseException) -> bool:
    """Non-retryable contract/schema/constraint error: move to dead-letter immediately."""
    if isinstance(exc, (InvalidEventError, DataError)):
        return True
    if isinstance(exc, IntegrityError):
        return not _is_unique_violation(exc)
    return False


def _error_summary(exc: BaseException) -> str:
    """Return a PII-safe error summary matching common-event/Failures.java."""
    if isinstance(exc, InvalidEventError):
        return str(exc)[:ERROR_MAX_LENGTH]
    root = exc
    while True:
        nxt = root.__cause__ if root.__cause__ is not None else root.__context__
        if nxt is None or nxt is root:
            break
        root = nxt
    summary = type(exc).__name__
    if root is not exc:
        summary = f"{summary} <- {type(root).__name__}"
    return summary[:ERROR_MAX_LENGTH]


def _decode_id(raw: bytes | str) -> str:
    if isinstance(raw, bytes):
        return raw.decode("utf-8", errors="replace")
    return str(raw)


def _decode_fields(raw_fields: Mapping[Any, Any]) -> dict[str, str]:
    """Strictly decode stream entry keys and values from UTF-8 bytes or str."""
    decoded: dict[str, str] = {}
    try:
        for raw_key, raw_val in raw_fields.items():
            key = raw_key.decode("utf-8") if isinstance(raw_key, bytes) else str(raw_key)
            val = raw_val.decode("utf-8") if isinstance(raw_val, bytes) else str(raw_val)
            decoded[key] = val
    except UnicodeDecodeError:
        raise InvalidEventError("스트림 필드 UTF-8 디코딩 오류") from None
    return decoded


def _sanitize_dead_fields(raw_fields: Mapping[Any, Any]) -> dict[str, str]:
    """Convert raw stream fields to UTF-8-safe strings for the dead-letter stream."""
    sanitized: dict[str, str] = {}
    for raw_key, raw_val in raw_fields.items():
        key = (
            raw_key.decode("utf-8", errors="replace")
            if isinstance(raw_key, bytes)
            else str(raw_key)
        )
        val = (
            raw_val.decode("utf-8", errors="replace")
            if isinstance(raw_val, bytes)
            else str(raw_val)
        )
        sanitized[key] = val
    return sanitized


class ProductChangedStreamConsumer:
    """Consumes EVT-006 messages from Redis Streams per common-event/README.md rules."""

    def __init__(
        self,
        redis: Redis,
        handler: ProductChangedHandler,
        *,
        stream: str = "catalog-events",
        event_type: str | None = None,
        group: str = "combination-service",
        consumer_name: str | None = None,
        dead_max_len: int = 1000,
        max_attempts: int = 5,
        claim_idle_ms: int = 3000,
        unknown_hold_seconds: float = 1800.0,
        block_ms: int = 1000,
        batch_size: int = 10,
        ignored_types: frozenset[str] = frozenset(),
        clock: Callable[[], float] | None = None,
    ):
        self.redis = redis
        self.handler = handler
        self.stream = stream
        self.event_type = (
            event_type
            if event_type is not None
            else getattr(handler, "expected_event_type", EVENT_TYPE)
        )
        self.group = group
        self.consumer_name = consumer_name or group
        self.dead_stream = f"{stream}:{group}:dead"
        self.dead_max_len = dead_max_len
        self.max_attempts = max_attempts
        self.claim_idle_ms = claim_idle_ms
        self.unknown_hold_seconds = unknown_hold_seconds
        self.block_ms = block_ms
        self.batch_size = batch_size
        self.ignored_types = ignored_types
        self._clock = clock or time.monotonic

        self._attempts: dict[str, int] = {}
        self._held_since: dict[str, float] = {}
        self._reported_unknown_types: set[str] = set()

    async def ensure_group(self) -> None:
        """Create consumer group from offset 0 (MKSTREAM), ignoring BUSYGROUP."""
        try:
            await self.redis.xgroup_create(self.stream, self.group, id="0", mkstream=True)
        except ResponseError as exc:
            if "BUSYGROUP" not in str(exc):
                raise

    async def recover_pending(self) -> int:
        """Process own un-ACKed messages left in PEL before restart (XREADGROUP 0)."""
        processed = 0
        cursor = "0"
        while True:
            response = await self.redis.xreadgroup(
                groupname=self.group,
                consumername=self.consumer_name,
                streams={self.stream: cursor},
                count=self.batch_size,
            )
            entries = self._extract_entries(response)
            if not entries:
                break
            for msg_id, fields in entries:
                can_continue = await self._process_message(msg_id, fields)
                processed += 1
                if not can_continue:
                    return processed
            cursor = entries[-1][0]
        return processed

    async def _reclaim_idle_pending_scan(self) -> tuple[int, bool]:
        """Scan entire PEL via XAUTOCLAIM until cursor returns to 0-0."""
        processed = 0
        cursor = "0-0"
        visited_cursors: set[str] = {cursor}
        seen_ids: set[str] = set()
        while True:
            reply = await self.redis.xautoclaim(
                self.stream,
                self.group,
                self.consumer_name,
                min_idle_time=self.claim_idle_ms,
                start_id=cursor,
                count=self.batch_size,
            )
            next_cursor = _decode_id(reply[0])
            entries = reply[1] or []
            deleted_ids = reply[2] if len(reply) > 2 and reply[2] else []
            for raw_deleted_id in deleted_ids:
                deleted_id = _decode_id(raw_deleted_id)
                log.warning(
                    "EVT-006 trimmed before ACK (XAUTOCLAIM): stream=%s group=%s streamId=%s",
                    self.stream,
                    self.group,
                    deleted_id,
                )
                self._clear_tracking(deleted_id)
            for raw_msg_id, fields in entries:
                msg_id = _decode_id(raw_msg_id)
                if msg_id in seen_ids:
                    continue
                seen_ids.add(msg_id)
                can_continue = await self._process_message(msg_id, fields)
                processed += 1
                if not can_continue:
                    return processed, False
            if next_cursor in ("0-0", "0") or next_cursor in visited_cursors:
                break
            visited_cursors.add(next_cursor)
            cursor = next_cursor
        return processed, True

    async def reclaim_idle_pending(self) -> int:
        """Reclaim and retry idle pending messages across the full PEL via XAUTOCLAIM."""
        processed, _completed = await self._reclaim_idle_pending_scan()
        return processed

    async def read_new(self, *, block_ms: int | None = None) -> int:
        """Read and process newly arrived stream entries (XREADGROUP >)."""
        effective_block = self.block_ms if block_ms is None else block_ms
        response = await self.redis.xreadgroup(
            groupname=self.group,
            consumername=self.consumer_name,
            streams={self.stream: ">"},
            count=self.batch_size,
            block=effective_block,
        )
        entries = self._extract_entries(response)
        processed = 0
        for msg_id, fields in entries:
            can_continue = await self._process_message(msg_id, fields)
            processed += 1
            if not can_continue:
                break
        return processed

    async def poll_once(self, *, block_ms: int | None = None) -> int:
        """Run one steady-state cycle: XAUTOCLAIM idle pending, then XREADGROUP new."""
        reclaimed, completed_pending = await self._reclaim_idle_pending_scan()
        if not completed_pending:
            return reclaimed
        new_count = await self.read_new(block_ms=block_ms)
        return reclaimed + new_count

    async def _process_message(
        self,
        msg_id: str,
        raw_fields: Mapping[Any, Any] | None,
    ) -> bool:
        """Process one message.

        Returns True when the caller may advance to subsequent entries, False when a
        non-outage retryable failure keeps the message pending (preventing overtaking).
        Infrastructure outages propagate so the outer loop backs off and retries
        without counting attempts or dead-lettering.
        """
        if not raw_fields:
            log.warning(
                "EVT-006 trimmed before ACK: stream=%s group=%s streamId=%s",
                self.stream,
                self.group,
                msg_id,
            )
            await self._ack(msg_id)
            return True

        try:
            fields = _decode_fields(raw_fields)
        except InvalidEventError as exc:
            await self._move_to_dead(msg_id, raw_fields, exc)
            await self._ack(msg_id)
            return True

        event_type = fields.get("eventType")
        if isinstance(event_type, str) and event_type.strip() and event_type != self.event_type:
            if event_type in self.ignored_types:
                await self._ack(msg_id)
                return True
            if not self._hold_expired(msg_id, event_type):
                return True
            await self._move_to_dead(
                msg_id,
                fields,
                InvalidEventError("모르는 eventType. 구독에도 ignored에도 없음"),
            )
            await self._ack(msg_id)
            return True

        try:
            envelope = parse_event_envelope(fields)
            await run_in_threadpool(self.handler.handle_envelope, envelope)
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            if _is_outage(exc):
                log.warning(
                    "EVT-006 infrastructure outage; keeping pending without counting attempts: "
                    "stream=%s group=%s streamId=%s error=%s",
                    self.stream,
                    self.group,
                    msg_id,
                    _error_summary(exc),
                )
                raise
            if _is_permanent(exc):
                await self._move_to_dead(msg_id, fields, exc)
                await self._ack(msg_id)
                return True

            attempt = await self._record_failure_attempt(msg_id)
            if attempt >= self.max_attempts:
                await self._move_to_dead(msg_id, fields, exc)
                await self._ack(msg_id)
                return True
            log.warning(
                "EVT-006 processing failed (%d/%d), keeping pending: "
                "stream=%s group=%s streamId=%s error=%s",
                attempt,
                self.max_attempts,
                self.stream,
                self.group,
                msg_id,
                _error_summary(exc),
            )
            return False

        await self._ack(msg_id)
        return True

    def _hold_expired(self, msg_id: str, event_type: str) -> bool:
        if event_type not in self._reported_unknown_types:
            self._reported_unknown_types.add(event_type)
            log.warning(
                "Unknown eventType kept pending before dead-lettering: "
                "stream=%s group=%s eventType=%s holdSeconds=%.1f",
                self.stream,
                self.group,
                event_type,
                self.unknown_hold_seconds,
            )
        now = self._clock()
        since = self._held_since.setdefault(msg_id, now)
        return (now - since) >= self.unknown_hold_seconds

    async def _record_failure_attempt(self, msg_id: str) -> int:
        in_memory = self._attempts.get(msg_id, 0) + 1
        times_delivered = 0
        try:
            pending = await self.redis.xpending_range(
                self.stream,
                self.group,
                min=msg_id,
                max=msg_id,
                count=1,
            )
            if pending:
                times_delivered = int(pending[0].get("times_delivered", 0))
        except RedisError:
            times_delivered = 0
        # XPENDING times_delivered already counts the delivery that placed this entry in PEL;
        # avoid adding +1 on restart recovery so 4 deliveries is not inflated to 5.
        effective = max(in_memory, times_delivered)
        self._attempts[msg_id] = effective
        return effective

    async def _move_to_dead(
        self,
        msg_id: str,
        raw_fields: Mapping[Any, Any],
        cause: BaseException,
    ) -> None:
        error = _error_summary(cause)
        dead_fields = _sanitize_dead_fields(raw_fields)
        dead_fields["originalId"] = msg_id
        dead_fields["error"] = error
        await self.redis.xadd(
            self.dead_stream,
            dead_fields,
            maxlen=self.dead_max_len,
            approximate=True,
        )
        log.error(
            "EVT-006 moved to dead stream: deadStream=%s streamId=%s eventType=%s eventId=%s error=%s",
            self.dead_stream,
            msg_id,
            dead_fields.get("eventType"),
            dead_fields.get("eventId"),
            error,
        )

    async def _ack(self, msg_id: str) -> None:
        await self.redis.xack(self.stream, self.group, msg_id)
        self._clear_tracking(msg_id)

    def _clear_tracking(self, msg_id: str) -> None:
        self._attempts.pop(msg_id, None)
        self._held_since.pop(msg_id, None)

    @staticmethod
    def _extract_entries(response: Any) -> list[tuple[str, Mapping[Any, Any]]]:
        if not response:
            return []
        entries: list[tuple[str, Mapping[Any, Any]]] = []
        for _stream_name, messages in response:
            for raw_msg_id, fields in messages:
                entries.append((_decode_id(raw_msg_id), fields))
        return entries


async def consume_catalog_events(settings: Settings) -> None:
    """Background lifespan task consuming EVT-006 ProductChanged from Redis Streams."""
    socket_timeout = max(2.0, settings.event_consumer_block_ms / 1000.0 + 1.0)
    # Use raw bytes mode so malformed non-UTF-8 stream entries are isolated per message
    # rather than aborting RESP decoding for the entire batch or crashing the worker loop.
    redis = Redis.from_url(
        settings.resolved_redis_url,
        decode_responses=False,
        socket_connect_timeout=1.0,
        socket_timeout=socket_timeout,
    )
    engine = create_db_engine(settings)
    session_local = sessionmaker(
        autocommit=False,
        autoflush=False,
        bind=engine,
    )
    handler = ProductChangedHandler(
        session_local,
        expected_event_type=settings.event_catalog_event_type,
    )
    consumer = ProductChangedStreamConsumer(
        redis,
        handler,
        stream=settings.event_catalog_stream,
        event_type=settings.event_catalog_event_type,
        group=settings.event_consumer_group,
        dead_max_len=settings.event_dead_max_len,
        max_attempts=settings.event_max_attempts,
        claim_idle_ms=settings.event_claim_idle_ms,
        unknown_hold_seconds=settings.event_unknown_hold_seconds,
        block_ms=settings.event_consumer_block_ms,
        batch_size=settings.event_consumer_batch_size,
        ignored_types=settings.event_ignored_type_set,
    )
    group_ready = False
    pending_recovered = False
    warned = False
    try:
        while True:
            try:
                if not group_ready:
                    await consumer.ensure_group()
                    group_ready = True
                    warned = False
                if not pending_recovered:
                    await consumer.recover_pending()
                    pending_recovered = True
                await consumer.poll_once()
                warned = False
            except asyncio.CancelledError:
                raise
            except Exception as error:  # noqa: BLE001 - matches EventWorker.java loop resilience
                group_ready = False
                pending_recovered = False
                if _is_outage(error):
                    if not warned:
                        log.warning(
                            "EVT-006 consumer deferred on outage (%s); retrying every %.1fs",
                            _error_summary(error),
                            settings.event_retry_delay_seconds,
                        )
                        warned = True
                else:
                    log.error(
                        "EVT-006 consumer loop error (%s); retrying in %.1fs",
                        _error_summary(error),
                        settings.event_retry_delay_seconds,
                    )
                await asyncio.sleep(settings.event_retry_delay_seconds)
    finally:
        try:
            await redis.aclose()
        finally:
            await run_in_threadpool(engine.dispose)
