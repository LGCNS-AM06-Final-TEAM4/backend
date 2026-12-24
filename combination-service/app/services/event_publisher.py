import asyncio
import json
import logging
from datetime import UTC, datetime

from redis.asyncio import Redis
from redis.exceptions import RedisError
from sqlalchemy import select
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import sessionmaker
from starlette.concurrency import run_in_threadpool

from app.core.config import Settings
from app.core.database import create_db_engine
from app.models.combination import CombinationOutbox


def load_unpublished(session_local) -> list[CombinationOutbox]:
    with session_local() as db:
        return db.scalars(
            select(CombinationOutbox)
            .where(CombinationOutbox.published_at.is_(None))
            .order_by(CombinationOutbox.occurred_at, CombinationOutbox.event_id)
            .limit(50)
        ).all()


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
                rows = await run_in_threadpool(load_unpublished, session_local)
                published_ids = []
                for row in rows:
                    envelope = {
                        "eventId": row.event_id,
                        "eventType": row.event_type,
                        "aggregateType": row.aggregate_type,
                        "aggregateId": row.aggregate_id,
                        "aggregateRevision": str(row.aggregate_revision),
                        "schemaVersion": row.schema_version,
                        "occurredAt": row.occurred_at.astimezone(UTC).replace(microsecond=0).isoformat().replace("+00:00", "Z"),
                        "payload": json.dumps(row.payload, ensure_ascii=False),
                    }
                    try:
                        await redis.xadd(
                            settings.event_outbox_stream, envelope,
                            maxlen=10000, approximate=True,
                        )
                    except RedisError as error:
                        log.warning("Combination outbox publish deferred: %s", type(error).__name__)
                        break
                    published_ids.append(row.event_id)
                await run_in_threadpool(mark_published, session_local, published_ids)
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
