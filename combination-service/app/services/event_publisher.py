import asyncio
import json
import logging
from datetime import UTC, datetime

from redis.asyncio import Redis
from redis.exceptions import RedisError
from sqlalchemy import select
from sqlalchemy.exc import SQLAlchemyError

from app.core.config import Settings
from app.core.database import get_session_local
from app.models.combination import CombinationOutbox


async def publish_combination_outbox(settings: Settings) -> None:
    redis = Redis.from_url(settings.resolved_redis_url, decode_responses=True)
    log = logging.getLogger(__name__)
    try:
        while True:
            try:
                with get_session_local()() as db:
                    rows = db.scalars(
                        select(CombinationOutbox)
                        .where(CombinationOutbox.published_at.is_(None))
                        .order_by(CombinationOutbox.occurred_at, CombinationOutbox.event_id)
                        .limit(50)
                    ).all()
                    for row in rows:
                        envelope = {
                            "eventId": row.event_id,
                            "eventType": row.event_type,
                            "aggregateType": row.aggregate_type,
                            "aggregateId": row.aggregate_id,
                            "aggregateRevision": str(row.aggregate_revision),
                            "schemaVersion": row.schema_version,
                            "occurredAt": row.occurred_at.astimezone(UTC).isoformat().replace("+00:00", "Z"),
                            "payload": json.dumps(row.payload, ensure_ascii=False),
                        }
                        await redis.xadd(
                            settings.event_outbox_stream, envelope,
                            maxlen=10000, approximate=True,
                        )
                        row.published_at = datetime.now(UTC)
                        row.attempt_count += 1
                    db.commit()
            except asyncio.CancelledError:
                raise
            except (SQLAlchemyError, RedisError, OSError) as error:
                log.warning("Combination outbox publish deferred: %s", type(error).__name__)
            await asyncio.sleep(settings.event_outbox_poll_seconds)
    finally:
        await redis.aclose()
