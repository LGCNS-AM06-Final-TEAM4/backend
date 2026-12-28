import asyncio
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

import pytest
from redis.exceptions import RedisError
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.models.combination import CombinationOutbox
from app.services import event_publisher
from app.services.combination_editor import append_draft_outbox


@pytest.mark.asyncio
async def test_partial_redis_failure_marks_success_and_disposes_engine(engine, completed, monkeypatch):
    calculation, context, _ = completed
    with Session(engine) as db:
        for _ in range(3):
            append_draft_outbox(db, "user-1", context, calculation)
        db.commit()
    cache = AsyncMock()
    cache.xadd.side_effect = ["1-0", RedisError("unavailable")]
    monkeypatch.setattr(event_publisher.Redis, "from_url", Mock(return_value=cache))
    monkeypatch.setattr(event_publisher, "create_db_engine", lambda _: engine)
    dispose = Mock(wraps=engine.dispose)
    monkeypatch.setattr(engine, "dispose", dispose)
    monkeypatch.setattr(event_publisher, "asyncio", SimpleNamespace(
        CancelledError=asyncio.CancelledError,
        sleep=AsyncMock(side_effect=asyncio.CancelledError),
    ))
    settings = SimpleNamespace(
        resolved_redis_url="redis://localhost",
        event_outbox_stream="combination-events",
        event_outbox_poll_seconds=1,
    )
    with pytest.raises(asyncio.CancelledError):
        await event_publisher.publish_combination_outbox(settings)
    with Session(engine) as db:
        published = db.scalars(select(CombinationOutbox).where(
            CombinationOutbox.published_at.is_not(None),
        )).all()
        assert [row.event_id for row in published] == [
            cache.xadd.await_args_list[0].args[1]["eventId"],
        ]
    assert cache.xadd.await_count == 2
    cache.aclose.assert_awaited_once()
    dispose.assert_called_once()
