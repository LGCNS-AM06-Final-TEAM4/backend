import asyncio
import json
import logging
from collections.abc import Collection
from datetime import UTC, datetime

from redis.asyncio import Redis
from redis.exceptions import RedisError
from sqlalchemy import select
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import sessionmaker
from starlette.concurrency import run_in_threadpool

from app.core.config import Settings
from app.core.database import create_db_engine
from app.models.combination import Combination, CombinationOutbox
from app.services.withdrawal_guard import is_user_withdrawn


def resolve_outbox_streams(settings: Settings) -> dict[str, str]:
    """Map publishable outbox event_type values to their target Redis Streams."""
    combination_type = getattr(settings, "event_outbox_event_type", "CombinationSaveRequested")
    withdrawal_type = getattr(
        settings, "event_withdrawal_result_event_type", "WithdrawalProcessed"
    )
    withdrawal_stream = getattr(
        settings, "event_withdrawal_result_stream", "withdrawal-results"
    )
    return {
        combination_type: settings.event_outbox_stream,
        withdrawal_type: withdrawal_stream,
    }


def _format_occurred_at(value: datetime) -> str:
    normalized = value.replace(tzinfo=UTC) if value.tzinfo is None else value.astimezone(UTC)
    return normalized.replace(microsecond=0).isoformat().replace("+00:00", "Z")


def load_unpublished(
    session_local,
    event_types: Collection[str] | None = None,
) -> list[CombinationOutbox]:
    with session_local() as db:
        stmt = (
            select(CombinationOutbox)
            .where(CombinationOutbox.published_at.is_(None))
            .order_by(CombinationOutbox.occurred_at, CombinationOutbox.event_id)
            .limit(50)
        )
        if event_types is not None:
            stmt = stmt.where(CombinationOutbox.event_type.in_(list(event_types)))
        return db.scalars(stmt).all()


def mark_published(session_local, event_ids: list[str]) -> None:
    if not event_ids:
        return
    with session_local() as db:
        rows = db.scalars(
            select(CombinationOutbox).where(CombinationOutbox.event_id.in_(event_ids))
        ).all()
        now = datetime.now(UTC).replace(microsecond=0)
        for row in rows:
            if row.published_at is None:
                row.published_at = now
                row.attempt_count += 1
        db.commit()


def _load_publishable_envelope(
    session_local,
    event_id: str,
    *,
    withdrawal_result_type: str,
) -> dict[str, str] | None:
    """Re-verify fresh DB state immediately before Redis XADD.

    Skips rows that were deleted or already published since the batch query, and
    skips non-EVT-007 events whose owner has entered withdrawn_user (BLOCKED/DONE/FAILED).
    WithdrawalProcessed (EVT-007) is always eligible to publish even for withdrawn users.
    """
    with session_local() as db:
        fresh = db.get(CombinationOutbox, event_id)
        if fresh is None or fresh.published_at is not None:
            return None
        if fresh.event_type != withdrawal_result_type:
            owner_id = (
                fresh.payload.get("userId")
                if isinstance(fresh.payload, dict)
                and isinstance(fresh.payload.get("userId"), str)
                and fresh.payload.get("userId")
                else None
            )
            if owner_id is None:
                owner_id = db.scalar(
                    select(Combination.owner).where(Combination.id == fresh.aggregate_id)
                )
            if owner_id is not None and is_user_withdrawn(db, owner_id):
                return None
        return {
            "eventId": fresh.event_id,
            "eventType": fresh.event_type,
            "aggregateType": fresh.aggregate_type,
            "aggregateId": fresh.aggregate_id,
            "aggregateRevision": str(fresh.aggregate_revision),
            "schemaVersion": fresh.schema_version,
            "occurredAt": _format_occurred_at(fresh.occurred_at),
            "payload": json.dumps(fresh.payload, ensure_ascii=False),
        }


async def publish_outbox_batch(redis: Redis, session_local, settings: Settings) -> list[str]:
    """Publish one batch of pending outbox events to their routed Redis Streams."""
    log = logging.getLogger(__name__)
    stream_map = resolve_outbox_streams(settings)
    withdrawal_result_type = getattr(
        settings, "event_withdrawal_result_event_type", "WithdrawalProcessed"
    )
    rows = await run_in_threadpool(load_unpublished, session_local, stream_map.keys())
    published_ids: list[str] = []
    for row in rows:
        target_stream = stream_map.get(row.event_type)
        if not target_stream:
            continue
        envelope = await run_in_threadpool(
            _load_publishable_envelope,
            session_local,
            row.event_id,
            withdrawal_result_type=withdrawal_result_type,
        )
        if envelope is None:
            continue
        try:
            await redis.xadd(
                target_stream,
                envelope,
                maxlen=10000,
                approximate=True,
            )
        except RedisError as error:
            log.warning("Combination outbox publish deferred: %s", type(error).__name__)
            break
        published_ids.append(row.event_id)
    await run_in_threadpool(mark_published, session_local, published_ids)
    return published_ids


async def publish_combination_outbox(settings: Settings) -> None:
    redis = Redis.from_url(settings.resolved_redis_url, decode_responses=True)
    engine = create_db_engine(settings)
    session_local = sessionmaker(
        autocommit=False,
        autoflush=False,
        bind=engine,
    )
    log = logging.getLogger(__name__)
    try:
        while True:
            try:
                await publish_outbox_batch(redis, session_local, settings)
            except asyncio.CancelledError:
                raise
            except (SQLAlchemyError, RedisError, OSError) as error:
                log.warning("Combination outbox publish deferred: %s", type(error).__name__)
            await asyncio.sleep(settings.event_outbox_poll_seconds)
    finally:
        try:
            await redis.aclose()
        finally:
            await run_in_threadpool(engine.dispose)
