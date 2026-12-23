"""EVT-005 at-least-once publication; reuse the persisted eventId after a crash."""

import json
import time

from sqlalchemy import select

from app.models.generation_job import DraftOutbox


def publish_one(sessions, streams, stream, event_type, *, clock=time.time):
    if not stream or not event_type:
        raise ValueError("stream and event_type must be explicitly configured")
    with sessions.begin() as db:
        row = db.scalar(
            select(DraftOutbox)
            .where(DraftOutbox.published_at.is_(None))
            .order_by(DraftOutbox.created_at, DraftOutbox.event_id)
            .with_for_update(skip_locked=True)
            .limit(1)
        )
        if row is None:
            return False
        payload = row.payload
        envelope = {
            "eventId": row.event_id,
            "eventType": event_type,
            "aggregateType": "Combination",
            "aggregateId": row.combination_id,
            "aggregateRevision": str(payload["version"]),
            "schemaVersion": "1",
            "occurredAt": payload["occurredAt"],
            "payload": json.dumps(payload, ensure_ascii=False, allow_nan=False),
        }
        # A crash after XADD but before commit causes replay with the SAME logical eventId.
        streams.xadd(stream, envelope)
        row.attempts += 1
        row.published_at = clock()
    return True
