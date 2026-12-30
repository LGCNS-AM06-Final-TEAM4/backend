"""Two-stage EVT-001 (UserWithdrawn) handler, tombstone blocking, cleanup, and EVT-007 outbox."""

from __future__ import annotations

import json
import logging
import unicodedata
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import Any
from uuid import uuid4

from redis.exceptions import RedisError
from sqlalchemy import delete, desc, or_, select
from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.dialects.sqlite import insert as sqlite_insert
from sqlalchemy.exc import (
    DBAPIError,
    DisconnectionError,
    IntegrityError,
    InterfaceError,
    OperationalError,
)
from sqlalchemy.exc import TimeoutError as SQLAlchemyTimeoutError
from sqlalchemy.orm import Session, sessionmaker

from app.models.combination import (
    Combination,
    CombinationGenerationCommand,
    CombinationOutbox,
    CombinationSaveCommand,
)
from app.models.generation_job import CalculatedCombination, GenerationJob
from app.models.inbox_event import InboxEvent
from app.models.shopping import Command, CommandClaim, Shopping
from app.models.withdrawn_user import WithdrawnUser
from app.services.event_runtime import CardRun
from app.services.withdrawal_guard import user_withdrawal_lock

EVENT_TYPE = "UserWithdrawn"
SOURCE_SERVICE = "identity-service"
CONSUMER_NAME = "combination-service.EVT-001"
SUPPORTED_SCHEMA_VERSION = "1"

RESULT_EVENT_TYPE = "WithdrawalProcessed"
RESULT_AGGREGATE_TYPE = "withdrawal_request"
RESULT_SCHEMA_VERSION = "evt-007.v1"
RESULT_SERVICE_NAME = "combination-service"
RESULT_FAILED_REVISION = 1
RESULT_DONE_REVISION = 2
RESULT_STATUS_DONE = "DONE"
RESULT_STATUS_FAILED = "FAILED"

ERR_DATA_INTEGRITY = "DATA_INTEGRITY_ERROR"
ERR_WITHDRAWAL_FAILED = "WITHDRAWAL_PROCESS_FAILED"

_OUTAGE_SQLSTATE_PREFIXES = ("08", "40", "53", "57", "58")
_OUTAGE_SQLSTATES = frozenset({"55P03"})

_ENVELOPE_MAX_LENGTHS: dict[str, int] = {
    "eventId": 64,
    "eventType": 100,
    "aggregateType": 60,
    "aggregateId": 64,
    "schemaVersion": 30,
}

log = logging.getLogger(__name__)


class InvalidEventError(ValueError):
    """Permanent envelope/payload contract error (dead-letter immediately, PII-safe message)."""


@dataclass(frozen=True)
class EventEnvelope:
    """Common 8-field Redis Streams envelope defined in common-event/README.md §2."""

    event_id: str
    event_type: str
    aggregate_type: str
    aggregate_id: str
    aggregate_revision: int
    schema_version: str
    occurred_at: datetime
    payload: str


@dataclass(frozen=True)
class UserWithdrawnPayload:
    """Validated EVT-001 payload emitted by identity-service WithdrawalService."""

    request_id: str
    user_id: str
    withdrawn_at: datetime
    lifecycle_key: str


@dataclass(frozen=True)
class WithdrawalCleanupResult:
    """Outcome of handling one EVT-001 event."""

    duplicate: bool
    event_id: str
    request_id: str
    user_id: str
    deleted_counts: dict[str, int] = field(default_factory=dict)
    result_event_id: str | None = None
    status: str = RESULT_STATUS_DONE
    error_code: str | None = None
    requeued_result: bool = False


def extract_sqlstate(exc: BaseException) -> str | None:
    """Extract PostgreSQL SQLSTATE from a SQLAlchemy / DBAPI exception."""
    orig = getattr(exc, "orig", None)
    if orig is None:
        return None
    for attr in ("sqlstate", "pgcode"):
        code = getattr(orig, attr, None)
        if isinstance(code, str) and code:
            return code
    return None


def is_outage_error(exc: BaseException) -> bool:
    """True for DB/Redis/network outages that must be retried indefinitely without FAILED."""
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
        sqlstate = extract_sqlstate(exc)
        if sqlstate is not None and (
            sqlstate.startswith(_OUTAGE_SQLSTATE_PREFIXES) or sqlstate in _OUTAGE_SQLSTATES
        ):
            return True
    return False


def _reject_duplicate_json_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    obj: dict[str, Any] = {}
    for key, value in pairs:
        if key in obj:
            raise InvalidEventError("payload JSON에 중복 키가 있음")
        obj[key] = value
    return obj


def _parse_iso_timestamp(raw: Any, field_name: str) -> datetime:
    if not isinstance(raw, str) or not raw.strip():
        raise InvalidEventError(f"{field_name} 형식 오류")
    normalized = raw.strip()
    if normalized.endswith(("Z", "z")):
        normalized = normalized[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(normalized)
    except ValueError:
        raise InvalidEventError(f"{field_name} 형식 오류") from None
    if parsed.tzinfo is None:
        raise InvalidEventError(f"{field_name} 타임존 누락")
    return parsed.astimezone(UTC)


def _require_envelope_text(fields: Mapping[str, str], name: str, max_length: int) -> str:
    raw = fields.get(name)
    if not isinstance(raw, str):
        raise InvalidEventError(f"봉투 필드 {name} 누락")
    value = raw.strip()
    if not value or len(value) > max_length:
        raise InvalidEventError(f"봉투 필드 {name} 길이/형식 오류")
    return value


def _validate_identifier(raw: Any, field_name: str, *, max_length: int = 64) -> str:
    if not isinstance(raw, str):
        raise InvalidEventError(f"{field_name} 없음 또는 문자열 아님")
    if not raw or not raw.strip() or len(raw) > max_length or "," in raw:
        raise InvalidEventError(f"{field_name} 형식 오류")
    if any(ch.isspace() or unicodedata.category(ch) == "Cc" for ch in raw):
        raise InvalidEventError(f"{field_name} 형식 오류")
    return raw


def parse_event_envelope(
    fields: Mapping[str, str],
    *,
    expected_event_type: str = EVENT_TYPE,
) -> EventEnvelope:
    """Validate and parse the 8 required fields of a common-event Redis Streams entry."""
    event_id = _require_envelope_text(fields, "eventId", _ENVELOPE_MAX_LENGTHS["eventId"])
    event_type = _require_envelope_text(fields, "eventType", _ENVELOPE_MAX_LENGTHS["eventType"])
    if event_type != expected_event_type:
        raise InvalidEventError("예상하지 않은 eventType")
    aggregate_type = _require_envelope_text(
        fields, "aggregateType", _ENVELOPE_MAX_LENGTHS["aggregateType"]
    )
    aggregate_id = _require_envelope_text(
        fields, "aggregateId", _ENVELOPE_MAX_LENGTHS["aggregateId"]
    )
    schema_version = _require_envelope_text(
        fields, "schemaVersion", _ENVELOPE_MAX_LENGTHS["schemaVersion"]
    )

    raw_revision = fields.get("aggregateRevision")
    if not isinstance(raw_revision, str) or not raw_revision.strip():
        raise InvalidEventError("봉투 필드 aggregateRevision 누락")
    try:
        aggregate_revision = int(raw_revision.strip())
    except ValueError:
        raise InvalidEventError("봉투 필드 aggregateRevision 정수 오류") from None
    if aggregate_revision < 0:
        raise InvalidEventError("봉투 필드 aggregateRevision 음수 오류")

    occurred_at = _parse_iso_timestamp(fields.get("occurredAt"), "occurredAt")

    raw_payload = fields.get("payload")
    if not isinstance(raw_payload, str) or not raw_payload.strip():
        raise InvalidEventError("봉투 필드 payload 누락")

    return EventEnvelope(
        event_id=event_id,
        event_type=event_type,
        aggregate_type=aggregate_type,
        aggregate_id=aggregate_id,
        aggregate_revision=aggregate_revision,
        schema_version=schema_version,
        occurred_at=occurred_at,
        payload=raw_payload,
    )


def parse_user_withdrawn_payload(envelope: EventEnvelope) -> UserWithdrawnPayload:
    """Validate EVT-001 payload fields against identity-service contract."""
    if envelope.schema_version != SUPPORTED_SCHEMA_VERSION:
        raise InvalidEventError("지원하지 않는 schemaVersion")

    try:
        parsed = json.loads(envelope.payload, object_pairs_hook=_reject_duplicate_json_keys)
    except InvalidEventError:
        raise
    except (ValueError, TypeError):
        raise InvalidEventError("payload JSON 파싱 오류") from None

    if not isinstance(parsed, dict):
        raise InvalidEventError("payload는 JSON 객체여야 함")

    request_id = _validate_identifier(parsed.get("requestId"), "requestId", max_length=64)
    user_id = _validate_identifier(parsed.get("userId"), "userId", max_length=64)
    lifecycle_key = _validate_identifier(
        parsed.get("lifecycleKey"), "lifecycleKey", max_length=255
    )
    if user_id != envelope.aggregate_id:
        raise InvalidEventError("userId와 aggregateId 불일치")
    if lifecycle_key != user_id:
        raise InvalidEventError("userId와 lifecycleKey 불일치")

    withdrawn_at = _parse_iso_timestamp(parsed.get("withdrawnAt"), "withdrawnAt")
    return UserWithdrawnPayload(
        request_id=request_id,
        user_id=user_id,
        withdrawn_at=withdrawn_at,
        lifecycle_key=lifecycle_key,
    )


def requeue_latest_outbox(db: Session, event_type: str, aggregate_id: str) -> bool:
    """Requeue the latest published outbox row for ``(event_type, aggregate_id)``.

    Mirrors common-event ``EventOutbox.requeueLatest``: keeps the exact same
    ``event_id`` and avoids creating duplicate outbox rows when an already-DONE
    withdrawal event is redelivered. Returns True if an already-published row
    was reset to pending, False if none existed or it was already pending.
    """
    latest = db.scalar(
        select(CombinationOutbox)
        .where(
            CombinationOutbox.event_type == event_type,
            CombinationOutbox.aggregate_id == aggregate_id,
        )
        .order_by(
            desc(CombinationOutbox.aggregate_revision),
            desc(CombinationOutbox.occurred_at),
            desc(CombinationOutbox.event_id),
        )
        .limit(1)
    )
    if latest is None or latest.published_at is None:
        return False
    latest.published_at = None
    latest.attempt_count = 0
    db.flush()
    return True


def _delete_user_owned_rows(db: Session, user_id: str) -> dict[str, int]:
    """Delete all user-owned combination-service records in FK-safe child-to-parent order.

    Tables deleted (10):
      1. ai_event_card_run (FK -> ai_shopping_request)
      2. ai_shopping_command_claim (FK -> ai_shopping_request)
      3. ai_shopping_command (FK -> ai_shopping_request)
      4. ai_shopping_request
      5. calculated_combination (FK -> ai_generation_job, NO CASCADE)
      6. ai_generation_job
      7. combination_save_command
      8. combination_generation_command
      9. combination_detail
     10. outbox_event (unpublished non-WithdrawalProcessed events belonging to user)

    Tables intentionally preserved (system/shared telemetry, no user PII/ownership):
      - ai_call_log (operational LLM latency/cost metrics; request_id becomes unlinked UUID)
      - ai_card_image, ai_card_image_claim, ai_image_usage (shared recipe card image cache/locks)
      - published outbox_event rows (retained for replay per common-event/README.md §4)
      - inbox_event (deduplication ledger)
      - withdrawn_user (durable tombstone blocking concurrent & subsequent writes)
    """
    shopping_request_ids = list(
        db.scalars(select(Shopping.id).where(Shopping.owner == user_id)).all()
    )
    generation_job_ids = list(
        db.scalars(select(GenerationJob.id).where(GenerationJob.owner_id == user_id)).all()
    )
    combination_ids = sorted(
        {
            *db.scalars(select(Combination.id).where(Combination.owner == user_id)).all(),
            *db.scalars(
                select(CalculatedCombination.id).where(CalculatedCombination.owner_id == user_id)
            ).all(),
            *db.scalars(
                select(GenerationJob.result_id).where(
                    GenerationJob.owner_id == user_id,
                    GenerationJob.result_id.is_not(None),
                )
            ).all(),
        }
    )

    counts: dict[str, int] = {}

    # 1~4: Shopping request children first, then parent request.
    card_run_cond = (
        or_(CardRun.owner == user_id, CardRun.request_id.in_(shopping_request_ids))
        if shopping_request_ids
        else (CardRun.owner == user_id)
    )
    counts["ai_event_card_run"] = db.execute(
        delete(CardRun).where(card_run_cond).execution_options(synchronize_session=False)
    ).rowcount

    claim_cond = (
        or_(CommandClaim.owner == user_id, CommandClaim.request_id.in_(shopping_request_ids))
        if shopping_request_ids
        else (CommandClaim.owner == user_id)
    )
    counts["ai_shopping_command_claim"] = db.execute(
        delete(CommandClaim).where(claim_cond).execution_options(synchronize_session=False)
    ).rowcount

    cmd_cond = (
        or_(Command.owner == user_id, Command.request_id.in_(shopping_request_ids))
        if shopping_request_ids
        else (Command.owner == user_id)
    )
    counts["ai_shopping_command"] = db.execute(
        delete(Command).where(cmd_cond).execution_options(synchronize_session=False)
    ).rowcount

    counts["ai_shopping_request"] = db.execute(
        delete(Shopping)
        .where(Shopping.owner == user_id)
        .execution_options(synchronize_session=False)
    ).rowcount

    # 5~6: calculated_combination MUST precede ai_generation_job (FK without ON DELETE CASCADE).
    calc_cond = (
        or_(
            CalculatedCombination.owner_id == user_id,
            CalculatedCombination.job_id.in_(generation_job_ids),
        )
        if generation_job_ids
        else (CalculatedCombination.owner_id == user_id)
    )
    counts["calculated_combination"] = db.execute(
        delete(CalculatedCombination)
        .where(calc_cond)
        .execution_options(synchronize_session=False)
    ).rowcount

    counts["ai_generation_job"] = db.execute(
        delete(GenerationJob)
        .where(GenerationJob.owner_id == user_id)
        .execution_options(synchronize_session=False)
    ).rowcount

    # 7~9: Combination commands and combination detail.
    save_cmd_cond = (
        or_(
            CombinationSaveCommand.owner == user_id,
            CombinationSaveCommand.combination_id.in_(combination_ids),
        )
        if combination_ids
        else (CombinationSaveCommand.owner == user_id)
    )
    counts["combination_save_command"] = db.execute(
        delete(CombinationSaveCommand)
        .where(save_cmd_cond)
        .execution_options(synchronize_session=False)
    ).rowcount

    gen_cmd_owner_match = CombinationGenerationCommand.payload["owner"].as_string() == user_id
    gen_cmd_cond = (
        or_(gen_cmd_owner_match, CombinationGenerationCommand.id.in_(combination_ids))
        if combination_ids
        else gen_cmd_owner_match
    )
    counts["combination_generation_command"] = db.execute(
        delete(CombinationGenerationCommand)
        .where(gen_cmd_cond)
        .execution_options(synchronize_session=False)
    ).rowcount

    counts["combination_detail"] = db.execute(
        delete(Combination)
        .where(Combination.owner == user_id)
        .execution_options(synchronize_session=False)
    ).rowcount

    # 10: Unpublished outbox rows for this user (exclude WithdrawalProcessed results).
    outbox_user_match = CombinationOutbox.payload["userId"].as_string() == user_id
    outbox_owner_cond = (
        or_(outbox_user_match, CombinationOutbox.aggregate_id.in_(combination_ids))
        if combination_ids
        else outbox_user_match
    )
    counts["outbox_event"] = db.execute(
        delete(CombinationOutbox)
        .where(
            CombinationOutbox.published_at.is_(None),
            CombinationOutbox.event_type != RESULT_EVENT_TYPE,
            outbox_owner_cond,
        )
        .execution_options(synchronize_session=False)
    ).rowcount

    return counts


class UserWithdrawnHandler:
    """Processes EVT-001 in two serialized stages (BLOCKED -> DONE/FAILED) and emits EVT-007.

    Matches preference-service (PR #363) and order-service withdrawal contracts:
      - Tx-1: Under per-user advisory lock, validate binding (requestId, userId, lifecycleKey)
        and commit ``withdrawn_user(status='BLOCKED')``. Already-DONE requests requeue the
        existing EVT-007(DONE) outbox row with the same ``event_id`` without re-deleting.
      - Tx-2: Under per-user advisory lock, claim ``inbox_event``, delete all 10 user-owned
        tables in FK-safe order, mark ``withdrawn_user(status='DONE')``, and append
        ``EVT-007(DONE, revision=2)`` to ``outbox_event`` atomically.
      - Tx-2 outage: rollback Tx-2, keep ``BLOCKED``, propagate so the consumer retries
        indefinitely without emitting ``FAILED`` or counting attempts.
      - Tx-2 non-outage failure: rollback Tx-2 (no ``inbox_event``), keep ``BLOCKED``,
        and in Tx-3 mark ``FAILED`` + append ``EVT-007(FAILED, revision=1, errorCode)``
        so ``identity-service`` can retry with the same ``eventId``.
    """

    def __init__(
        self,
        session_local: sessionmaker[Session],
        *,
        consumer_name: str = CONSUMER_NAME,
        source_service: str = SOURCE_SERVICE,
        expected_event_type: str = EVENT_TYPE,
        emit_result_event: bool = True,
        clock: Callable[[], datetime] | None = None,
    ):
        self.session_local = session_local
        self.consumer_name = consumer_name
        self.source_service = source_service
        self.expected_event_type = expected_event_type
        self.emit_result_event = emit_result_event
        self._clock = clock or (lambda: datetime.now(UTC))

    def handle_envelope(self, envelope: EventEnvelope) -> WithdrawalCleanupResult:
        """Execute Tx-1 (block) -> Tx-2 (delete + DONE + EVT-007) -> Tx-3 (FAILED on error)."""
        if envelope.event_type != self.expected_event_type:
            raise InvalidEventError("예상하지 않은 eventType")
        payload = parse_user_withdrawn_payload(envelope)
        now = self._clock().astimezone(UTC)

        # Tx-1: Persist BLOCKED tombstone immediately (or handle already-DONE redelivery).
        already_done, requeued = self._block_user(envelope, payload, now)
        if already_done:
            return WithdrawalCleanupResult(
                duplicate=True,
                event_id=envelope.event_id,
                request_id=payload.request_id,
                user_id=payload.user_id,
                deleted_counts={},
                result_event_id=None,
                status=RESULT_STATUS_DONE,
                requeued_result=requeued,
            )

        # Tx-2: Atomic cleanup + DONE + inbox + EVT-007(DONE).
        try:
            return self._cleanup_and_complete(envelope, payload, now)
        except Exception as exc:
            if is_outage_error(exc):
                raise
            error_code = (
                ERR_DATA_INTEGRITY
                if isinstance(exc, IntegrityError)
                else ERR_WITHDRAWAL_FAILED
            )
            log.error(
                "EVT-001 cleanup failed (keeping BLOCKED, recording FAILED): "
                "requestId=%s errorCode=%s cause=%s",
                payload.request_id,
                error_code,
                type(exc).__name__,
            )
            failed_event_id = self._record_failure(payload, error_code)
            return WithdrawalCleanupResult(
                duplicate=False,
                event_id=envelope.event_id,
                request_id=payload.request_id,
                user_id=payload.user_id,
                deleted_counts={},
                result_event_id=failed_event_id,
                status=RESULT_STATUS_FAILED,
                error_code=error_code,
            )

    def _block_user(
        self,
        envelope: EventEnvelope,
        payload: UserWithdrawnPayload,
        now: datetime,
    ) -> tuple[bool, bool]:
        """Tx-1: Validate binding and persist BLOCKED. Returns (already_done, requeued_result)."""
        with self.session_local() as db:
            try:
                with user_withdrawal_lock(db, payload.user_id, exclusive=True):
                    stmt = select(WithdrawnUser).where(
                        or_(
                            WithdrawnUser.user_id == payload.user_id,
                            WithdrawnUser.request_id == payload.request_id,
                        )
                    )
                    if db.get_bind().dialect.name == "postgresql":
                        stmt = stmt.with_for_update()
                    related = list(db.scalars(stmt).all())

                    for row in related:
                        if (
                            row.user_id != payload.user_id
                            or row.request_id != payload.request_id
                            or row.lifecycle_key != payload.lifecycle_key
                        ):
                            raise InvalidEventError(
                                "기존 탈퇴 기록과 requestId·userId·lifecycleKey 불일치"
                            )

                    if related:
                        existing = related[0]
                        if existing.status == RESULT_STATUS_DONE:
                            self._claim_inbox(db, envelope, now)
                            requeued = (
                                requeue_latest_outbox(db, RESULT_EVENT_TYPE, payload.request_id)
                                if self.emit_result_event
                                else False
                            )
                            db.commit()
                            return True, requeued
                        existing.updated_at = now
                        db.commit()
                        return False, False

                    db.add(
                        WithdrawnUser(
                            user_id=payload.user_id,
                            request_id=payload.request_id,
                            lifecycle_key=payload.lifecycle_key,
                            status="BLOCKED",
                            error_code=None,
                            withdrawn_at=payload.withdrawn_at,
                            completed_at=None,
                            created_at=now,
                            updated_at=now,
                        )
                    )
                    db.commit()
                    return False, False
            except Exception:
                db.rollback()
                raise

    def _cleanup_and_complete(
        self,
        envelope: EventEnvelope,
        payload: UserWithdrawnPayload,
        now: datetime,
    ) -> WithdrawalCleanupResult:
        """Tx-2: Claim inbox, delete all 10 tables, mark DONE, and emit EVT-007(DONE)."""
        processed_at = now.astimezone(UTC).replace(microsecond=0)
        with self.session_local() as db:
            try:
                with user_withdrawal_lock(db, payload.user_id, exclusive=True):
                    stmt = select(WithdrawnUser).where(
                        WithdrawnUser.request_id == payload.request_id
                    )
                    if db.get_bind().dialect.name == "postgresql":
                        stmt = stmt.with_for_update()
                    state = db.scalar(stmt)
                    if state is not None and state.status == RESULT_STATUS_DONE:
                        self._claim_inbox(db, envelope, processed_at)
                        db.commit()
                        return WithdrawalCleanupResult(
                            duplicate=True,
                            event_id=envelope.event_id,
                            request_id=payload.request_id,
                            user_id=payload.user_id,
                            deleted_counts={},
                            result_event_id=None,
                            status=RESULT_STATUS_DONE,
                        )

                    claimed = self._claim_inbox(db, envelope, processed_at)
                    if not claimed:
                        db.rollback()
                        return WithdrawalCleanupResult(
                            duplicate=True,
                            event_id=envelope.event_id,
                            request_id=payload.request_id,
                            user_id=payload.user_id,
                            deleted_counts={},
                            result_event_id=None,
                            status=RESULT_STATUS_DONE,
                        )

                    deleted_counts = _delete_user_owned_rows(db, payload.user_id)
                    if state is not None:
                        state.status = RESULT_STATUS_DONE
                        state.error_code = None
                        state.completed_at = processed_at
                        state.updated_at = processed_at
                        db.flush()

                    result_event_id = (
                        self._append_withdrawal_processed_outbox(
                            db,
                            payload.request_id,
                            revision=RESULT_DONE_REVISION,
                            status=RESULT_STATUS_DONE,
                            error_code=None,
                            processed_at=processed_at,
                        )
                        if self.emit_result_event
                        else None
                    )
                    db.commit()
            except Exception:
                db.rollback()
                raise

        log.info(
            "EVT-001 processed: eventId=%s requestId=%s deletedTotal=%d resultEventId=%s",
            envelope.event_id,
            payload.request_id,
            sum(deleted_counts.values()),
            result_event_id,
        )
        return WithdrawalCleanupResult(
            duplicate=False,
            event_id=envelope.event_id,
            request_id=payload.request_id,
            user_id=payload.user_id,
            deleted_counts=deleted_counts,
            result_event_id=result_event_id,
            status=RESULT_STATUS_DONE,
        )

    def _record_failure(self, payload: UserWithdrawnPayload, error_code: str) -> str | None:
        """Tx-3: Keep BLOCKED, record FAILED + EVT-007(FAILED, revision=1), skip inbox_event."""
        processed_at = self._clock().astimezone(UTC).replace(microsecond=0)
        with self.session_local() as db:
            try:
                with user_withdrawal_lock(db, payload.user_id, exclusive=True):
                    stmt = select(WithdrawnUser).where(
                        WithdrawnUser.request_id == payload.request_id
                    )
                    if db.get_bind().dialect.name == "postgresql":
                        stmt = stmt.with_for_update()
                    state = db.scalar(stmt)
                    if state is None or state.status == RESULT_STATUS_DONE:
                        db.rollback()
                        return None
                    state.status = RESULT_STATUS_FAILED
                    state.error_code = error_code
                    state.updated_at = processed_at
                    db.flush()
                    result_event_id = (
                        self._append_withdrawal_processed_outbox(
                            db,
                            payload.request_id,
                            revision=RESULT_FAILED_REVISION,
                            status=RESULT_STATUS_FAILED,
                            error_code=error_code,
                            processed_at=processed_at,
                        )
                        if self.emit_result_event
                        else None
                    )
                    db.commit()
                    return result_event_id
            except Exception:
                db.rollback()
                raise

    def _claim_inbox(self, db: Session, envelope: EventEnvelope, now: datetime) -> bool:
        insert_fn = pg_insert if db.get_bind().dialect.name == "postgresql" else sqlite_insert
        stmt = (
            insert_fn(InboxEvent)
            .values(
                consumer_name=self.consumer_name,
                event_id=envelope.event_id,
                source_service=self.source_service,
                aggregate_id=envelope.aggregate_id,
                aggregate_revision=envelope.aggregate_revision,
                processed_at=now,
            )
            .on_conflict_do_nothing(
                index_elements=[InboxEvent.consumer_name, InboxEvent.event_id]
            )
            .returning(InboxEvent.event_id)
        )
        return db.execute(stmt).scalar_one_or_none() is not None

    @staticmethod
    def _append_withdrawal_processed_outbox(
        db: Session,
        request_id: str,
        *,
        revision: int,
        status: str,
        error_code: str | None,
        processed_at: datetime,
    ) -> str:
        processed_at_utc = processed_at.astimezone(UTC).replace(microsecond=0)
        processed_at_iso = processed_at_utc.isoformat().replace("+00:00", "Z")
        result_event_id = str(uuid4())
        db.add(
            CombinationOutbox(
                event_id=result_event_id,
                event_type=RESULT_EVENT_TYPE,
                aggregate_type=RESULT_AGGREGATE_TYPE,
                aggregate_id=request_id,
                aggregate_revision=revision,
                schema_version=RESULT_SCHEMA_VERSION,
                payload={
                    "requestId": request_id,
                    "serviceName": RESULT_SERVICE_NAME,
                    "status": status,
                    "errorCode": error_code,
                    "processedAt": processed_at_iso,
                },
                occurred_at=processed_at_utc,
                published_at=None,
                attempt_count=0,
            )
        )
        db.flush()
        return result_event_id
