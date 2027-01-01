"""Expired utterances are removed; what a combination still needs is kept."""

import ast
import asyncio
import logging
from pathlib import Path
from time import time
from types import SimpleNamespace
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import func, select
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import sessionmaker

from app.core.config import Settings
from app.main import create_app
from app.models.combination import Combination
from app.models.generation_job import GenerationJob
from app.models.shopping import Command, CommandClaim, Shopping
from app.services import utterance_cleanup
from app.services.edit_catalog import snapshot
from app.services.event_runtime import CardRun
from app.services.utterance_cleanup import GRACE_SECONDS, clean_expired, run_utterance_cleanup

SAID = "우유 알레르기 있고 고기 빼고 집들이 4명"
CONDITIONS = {"situation": "집들이", "allergens": ["우유"], "excludes": ["고기"]}


def add_request(db, *, expired_for=GRACE_SECONDS + 60, owner="user-1"):
    """One request with every copy of its utterance."""
    rid = str(uuid4())
    payload = {"utterance": SAID, "status": "CONFIRMED", "conditions": CONDITIONS}
    db.add(Shopping(id=rid, owner=owner, payload=payload, expires=time() - expired_for))
    db.flush()
    db.add(Command(owner=owner, key=str(uuid4()), request_id=rid, body={}, response=payload))
    db.add(CommandClaim(owner=owner, key=str(uuid4()), request_id=rid, body={}, fingerprint={}))
    db.add(CardRun(
        id=str(uuid4()), request_id=rid, owner=owner, snapshot={"utterance": SAID},
        status="SUCCEEDED", deadline=0, cards=[],
    ))
    return rid


def add_combination(db, rid, owner="user-1"):
    cid = str(uuid4())
    db.add(Combination(
        id=cid, owner=owner, version=1, calculation={"requestId": rid}, context={},
        product_reviews=[],
    ))
    return cid


def add_job(db, rid, status, owner="user-1"):
    db.add(GenerationJob(
        id=str(uuid4()), owner_id=owner, kind="COMBINATION", command_key=str(uuid4()), body={},
        request_id=rid, event_card_id="card", condition_revision=1, snapshot={}, status=status,
        created_at=0,
    ))


def copies(db, rid):
    return [
        db.scalar(select(func.count()).select_from(model).where(model.request_id == rid))
        for model in (Command, CommandClaim, CardRun)
    ]


@pytest.fixture
def sessions(engine):
    return sessionmaker(engine)


async def test_request_without_a_combination_is_deleted(sessions):
    with sessions.begin() as db:
        rid, failed = add_request(db), add_request(db)
        add_job(db, failed, "FAILED")
    assert await clean_expired(sessions) == {"deleted": 2, "cleared": 0, "skipped": 0}
    with sessions() as db:
        assert db.get(Shopping, rid) is None and db.get(Shopping, failed) is None
        assert copies(db, rid) == copies(db, failed) == [0, 0, 0]


async def test_combination_keeps_its_allergens_but_not_the_utterance(sessions):
    with sessions.begin() as db:
        rid = add_request(db)
        cid = add_combination(db, rid)
    with sessions() as db:
        before = snapshot(db, cid, "user-1")[1]
    assert await clean_expired(sessions) == {"deleted": 0, "cleared": 1, "skipped": 0}
    with sessions() as db:
        row = db.get(Shopping, rid)
        assert row.payload == {"utterance": "", "status": "CONFIRMED", "conditions": CONDITIONS}
        assert copies(db, rid) == [0, 0, 0]
        assert snapshot(db, cid, "user-1")[1] == before == ({"우유"}, {"고기"})
    # Nothing is left to do for it.
    assert await clean_expired(sessions) == {"deleted": 0, "cleared": 0, "skipped": 0}


async def test_running_job_keeps_the_conditions_until_it_ends(sessions):
    with sessions.begin() as db:
        rid = add_request(db)
        add_job(db, rid, "RUNNING")
    assert (await clean_expired(sessions))["cleared"] == 1
    with sessions.begin() as db:
        assert db.get(Shopping, rid).payload["conditions"] == CONDITIONS
        db.scalar(select(GenerationJob)).status = "FAILED"
    assert (await clean_expired(sessions))["deleted"] == 1


async def test_combination_of_another_user_does_not_keep_the_request(sessions):
    with sessions.begin() as db:
        rid = add_request(db)
        add_combination(db, rid, owner="user-2")
    assert (await clean_expired(sessions))["deleted"] == 1


@pytest.mark.parametrize("expired_for", [-60, 60, GRACE_SECONDS - 60])
async def test_request_in_use_or_just_expired_is_untouched(sessions, expired_for):
    with sessions.begin() as db:
        rid = add_request(db, expired_for=expired_for)
    assert not any((await clean_expired(sessions)).values())
    with sessions() as db:
        assert db.get(Shopping, rid).payload["utterance"] == SAID
        assert copies(db, rid) == [1, 1, 1]


async def test_every_batch_is_cleaned_and_one_failure_does_not_stop_the_rest(
    sessions, monkeypatch
):
    monkeypatch.setattr(utterance_cleanup, "BATCH_SIZE", 2)
    with sessions.begin() as db:
        ids = [add_request(db) for _ in range(5)]
    bad, real = ids[0], utterance_cleanup.clean_request

    def clean(sessions, rid, *args):
        if rid == bad:
            raise OperationalError("SELECT", {}, Exception("lock timeout"))
        return real(sessions, rid, *args)

    monkeypatch.setattr(utterance_cleanup, "clean_request", clean)
    assert await clean_expired(sessions) == {"deleted": 4, "cleared": 0, "skipped": 1}
    with sessions() as db:
        assert db.scalars(select(Shopping.id)).all() == [bad]


async def test_cleanup_goes_on_after_a_database_error(engine, monkeypatch, caplog):
    runs = []

    async def clean(_):
        runs.append(1)
        if len(runs) == 1:
            raise OperationalError("SELECT secret", {"said": SAID}, Exception("down"))
        raise asyncio.CancelledError

    monkeypatch.setattr(utterance_cleanup, "clean_expired", clean)
    monkeypatch.setattr(utterance_cleanup, "create_db_engine", lambda *_, **__: engine)
    with caplog.at_level(logging.INFO), pytest.raises(asyncio.CancelledError):
        await run_utterance_cleanup(SimpleNamespace(utterance_cleanup_interval_seconds=0.01))
    assert len(runs) == 2
    assert "OperationalError" in caplog.text and SAID not in caplog.text


def test_service_starts_and_stops_the_cleanup(monkeypatch):
    events = []

    async def cleanup(_settings):
        events.append("started")
        try:
            await asyncio.sleep(60)
        finally:
            events.append("stopped")

    monkeypatch.setattr("app.main.run_utterance_cleanup", cleanup)
    with TestClient(create_app(Settings(_env_file=None, db_password="pw"))) as client:
        assert client.get("/health").status_code == 200
        assert events == ["started"]
    assert events == ["started", "stopped"]


def test_every_openai_text_call_turns_storage_off():
    app = Path(utterance_cleanup.__file__).parents[1]
    calls = {}
    for path in app.rglob("*.py"):
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
            if (
                isinstance(node, ast.Call)
                and isinstance(node.func, ast.Attribute)
                and node.func.attr in ("create", "parse", "stream")
                and isinstance(node.func.value, ast.Attribute)
                and node.func.value.attr in ("completions", "responses")
            ):
                calls[f"{path.name}:{node.lineno}"] = any(
                    k.arg == "store" and isinstance(k.value, ast.Constant) and k.value.value is False
                    for k in node.keywords
                )
    assert len(calls) >= 6
    assert [place for place, off in calls.items() if not off] == []
