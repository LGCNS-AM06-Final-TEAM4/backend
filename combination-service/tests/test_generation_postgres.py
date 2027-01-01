"""Real PostgreSQL tests: isolated schema per test, production DDL, concurrent sessions."""

import asyncio
import base64
import os
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from pathlib import Path
from threading import Barrier, Event
from time import monotonic, sleep, time
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, event, func, select, text, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import sessionmaker

from app.api.common import Problem
from app.core.config import Settings
from app.core.database import get_db
from app.main import create_app
from app.models.combination import (
    Combination,
    CombinationOutbox,
    CombinationSaveCommand,
)
from app.models.generation_job import GenerationJob
from app.models.shopping import AiCallLog, Command, CommandClaim, Shopping
from app.schemas.combination_detail import CombinationUpdate, DetailContext
from app.services.card_images import KST, CardImage, CardImages, ImageClaim, ImageUsage
from app.services.card_jobs import Snapshot
from app.services.combination_editor import (
    CombinationError,
    edit_combination,
    format_utc_seconds,
    owned_combination_snapshot,
    save_combination,
    save_edit,
    select_level,
    store_completed_combination,
)
from app.services.combination_generation import generate_completed_combination
from app.services.event_runtime import EventRuntime
from app.services.generation_input import CardSnapshots
from app.services.generation_samples import create_candidates, sample_data
from app.services.item_edit import change_items, commit_items
from app.services.job_contracts import JobError
from app.services.job_repository import JobRepository
from app.services.job_worker import draft_payload, run_one
from app.services.utterance_cleanup import clean_expired
from tests.test_card_images import SOUP, Storage, Writer
from tests.test_card_images import settings as image_settings
from tests.test_combination_generation import generation_request  # noqa: F401
from tests.test_confirmation import create
from tests.test_generation_jobs import accept_sample, counts, provider
from tests.test_utterance_cleanup import CONDITIONS, add_combination, add_job, add_request, copies


@pytest.fixture
def pg_repo():
    url = os.environ.get("GENERATION_TEST_DATABASE_URL")
    if not url:
        if os.environ.get("GENERATION_REQUIRE_POSTGRES") == "1":
            pytest.fail("GENERATION_TEST_DATABASE_URL is required in the PostgreSQL CI job")
        pytest.skip("isolated PostgreSQL integration DB not configured")
    schema = "generation_test_" + uuid4().hex
    admin = create_engine(url)
    if admin.dialect.name != "postgresql":
        pytest.fail("PostgreSQL required; SQLite cannot validate locking")
    with admin.begin() as db:
        db.execute(text(f"CREATE SCHEMA {schema}"))
    engine = create_engine(url, connect_args={"options": f"-csearch_path={schema}"})
    migration_names = [
        "001_shopping.sql",
        "002_command.sql",
        "003_ai_call_log.sql",
        "004_combination_detail.sql",
        "005_combination_generation_command.sql",
        "006_combination_outbox.sql",
        "007_event_cards.sql",
        "008_generation_jobs.sql",
        "009_combination_save_command.sql",
        "010_combination_last_save_occurred_at.sql",
        "011_shopping_command_claim.sql",
        "012_card_image.sql",
        "013_product_snapshot_inbox.sql",
        "014_withdrawal_inbox.sql",
    ]
    migration_dir = Path(__file__).parents[1] / "migrations"
    try:
        with engine.begin() as db:
            for name in migration_names:
                ddl = (migration_dir / name).read_text(encoding="utf-8")
                db.exec_driver_sql(ddl.replace("combination.", f"{schema}."))
        yield JobRepository(sessionmaker(bind=engine, expire_on_commit=False), clock=lambda: 1000)
    finally:
        engine.dispose()
        with admin.begin() as db:
            db.execute(text(f"DROP SCHEMA {schema} CASCADE"))
        admin.dispose()


def test_concurrent_accept_creates_one_job(pg_repo):
    key = str(uuid4())
    barrier = Barrier(8)

    def accept(_):
        barrier.wait()
        return accept_sample(pg_repo, key)["jobId"]

    with ThreadPoolExecutor(max_workers=8) as pool:
        job_ids = list(pool.map(accept, range(8)))
    assert len(set(job_ids)) == 1
    assert counts(pg_repo) == (1, 0, 0)


def test_postgres_utterance_cleanup_by_two_instances(pg_repo):
    with pg_repo.sessions.begin() as db:
        unused = [add_request(db, owner=f"user-{i % 3}") for i in range(12)]
        edited, running, active = add_request(db), add_request(db), add_request(db, expired_for=-60)
        add_combination(db, edited)
        add_job(db, running, "RUNNING")

    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda _: asyncio.run(clean_expired(pg_repo.sessions)), range(2)))

    assert sum(r["deleted"] for r in results) == len(unused)
    with pg_repo.sessions() as db:
        assert set(db.scalars(select(Shopping.id))) == {edited, running, active}
        for rid in (edited, running):
            payload = db.get(Shopping, rid).payload
            assert payload["utterance"] == "" and payload["conditions"] == CONDITIONS
            assert copies(db, rid) == [0, 0, 0]
        assert copies(db, active) == [1, 1, 1]


def test_postgres_utterance_cleanup_skips_a_locked_request(pg_repo):
    with pg_repo.sessions.begin() as db:
        locked, free = add_request(db), add_request(db)
    with pg_repo.sessions.begin() as holder:
        holder.get(Shopping, locked, with_for_update=True)
        assert asyncio.run(clean_expired(pg_repo.sessions)) == {
            "deleted": 1, "cleared": 0, "skipped": 1,
        }
    assert asyncio.run(clean_expired(pg_repo.sessions))["deleted"] == 1
    with pg_repo.sessions() as db:
        assert db.get(Shopping, locked) is None and db.get(Shopping, free) is None


def test_postgres_save_receipt_and_save_outbox(pg_repo, completed):
    with pg_repo.sessions() as db:
        store_completed_combination(db, "test-user", *completed)
        db.commit()

    key = str(uuid4())
    barrier = Barrier(8)

    def save(_):
        barrier.wait()
        with pg_repo.sessions() as db:
            return save_combination(
                db,
                completed[1].combinationId,
                "test-user",
                key,
                1,
                True,
            )

    with ThreadPoolExecutor(max_workers=8) as pool:
        responses = list(pool.map(save, range(8)))

    assert len({response["eventId"] for response in responses}) == 1
    with pg_repo.sessions() as db:
        row = db.get(Combination, completed[1].combinationId)
        save_rows = db.query(CombinationOutbox).filter(
            CombinationOutbox.payload["action"].as_string() == "SAVE"
        ).all()
        assert len(save_rows) == 1
        assert save_rows[0].event_id == responses[0]["eventId"]
        assert "lastSaveOccurredAt" not in row.context
        assert format_utc_seconds(row.last_save_occurred_at) == save_rows[0].payload["occurredAt"]
        assert row.last_save_occurred_at == save_rows[0].occurred_at


def test_postgres_save_outbox_insert_failure_rolls_back_all(pg_repo, completed):
    cid = completed[1].combinationId
    with pg_repo.sessions() as db:
        store_completed_combination(db, "test-user", *completed)
        db.commit()
        db.execute(text(
            "ALTER TABLE outbox_event "
            "ADD CONSTRAINT test_save_outbox_insert_failure "
            "CHECK (false) NOT VALID"
        ))
        db.commit()

    with pg_repo.sessions() as db, pytest.raises(IntegrityError) as exc_info:
        save_combination(
            db,
            cid,
            "test-user",
            str(uuid4()),
            1,
            True,
        )
    orig = exc_info.value.orig
    sqlstate = getattr(orig, "sqlstate", None) or getattr(orig, "pgcode", None)
    assert sqlstate == "23514"
    assert getattr(getattr(orig, "diag", None), "constraint_name", None) == (
        "test_save_outbox_insert_failure"
    )

    with pg_repo.sessions() as db:
        row = db.get(Combination, cid)
        assert row.version == 1
        assert row.context["saved"] is False
        assert row.last_save_occurred_at is None
        assert db.query(CombinationSaveCommand).count() == 0
        outbox = db.query(CombinationOutbox).all()
        assert len(outbox) == 1
        assert outbox[0].payload["action"] == "DRAFT"


@pytest.mark.parametrize("edit_kind", ["patch", "item_edit"])
def test_postgres_concurrent_edit_after_save_preserves_saved(pg_repo, completed, edit_kind):
    cid = completed[1].combinationId
    with pg_repo.sessions() as db:
        store_completed_combination(db, "test-user", *completed)
        db.commit()

    edit_loaded = Event()
    save_locked = Event()
    release_save = Event()

    def hold_save(session, _context):
        if session.info.get("hold_save") and not save_locked.is_set():
            save_locked.set()
            assert release_save.wait(10)

    def run_save():
        assert edit_loaded.wait(10)
        with pg_repo.sessions() as save_db:
            save_db.info["hold_save"] = True
            return save_combination(save_db, cid, "test-user", str(uuid4()), 1, True)

    def run_edit():
        with pg_repo.sessions() as edit_db:
            # Keep stale saved=False row in this session's identity map to exercise
            # FOR UPDATE + populate_existing=True under READ COMMITTED concurrency.
            stale_row = edit_db.get(Combination, cid)
            assert stale_row.context["saved"] is False
            stale_context = select_level(DetailContext.model_validate(stale_row.context), 0)
            edit_loaded.set()
            assert save_locked.wait(10)
            if edit_kind == "patch":
                return edit_combination(
                    edit_db,
                    stale_row,
                    CombinationUpdate(title="동시 PATCH"),
                    completed[2],
                    1,
                )
            return save_edit(
                edit_db,
                stale_row,
                stale_context,
                completed[2],
                stale_row.calculation,
            )

    event.listen(pg_repo.sessions, "after_flush", hold_save)
    try:
        with ThreadPoolExecutor(max_workers=2) as pool:
            edit_future = pool.submit(run_edit)
            save_future = pool.submit(run_save)
            assert save_locked.wait(10)
            with pytest.raises(TimeoutError):
                edit_future.result(timeout=0.3)
            release_save.set()
            save_result = save_future.result(10)
            edit_result = edit_future.result(10)
    finally:
        edit_loaded.set()
        save_locked.set()
        release_save.set()
        event.remove(pg_repo.sessions, "after_flush", hold_save)

    assert save_result["saved"] is True
    assert save_result["version"] == 1
    assert edit_result.version == 2
    assert edit_result.saved is True

    with pg_repo.sessions() as db:
        row = db.get(Combination, cid)
        save_outbox = next(
            r for r in db.query(CombinationOutbox).all() if r.payload["action"] == "SAVE"
        )
        assert row.version == 2
        assert row.context["saved"] is True
        assert "lastSaveOccurredAt" not in row.context
        assert row.last_save_occurred_at == save_outbox.occurred_at
        assert format_utc_seconds(row.last_save_occurred_at) == save_outbox.payload["occurredAt"]
        if edit_kind == "patch":
            assert row.context["title"] == "동시 PATCH"
        else:
            side = next(item for item in row.context["items"] if item["itemId"] == "item-side")
            assert side["excluded"] is True
        outbox_rows = db.query(CombinationOutbox).all()
        assert sum(r.payload["action"] == "SAVE" for r in outbox_rows) == 1
        assert sum(r.payload["action"] == "DRAFT" for r in outbox_rows) == 2


def test_concurrent_workers_save_one_result_and_event(pg_repo):
    job = accept_sample(pg_repo)
    barrier = Barrier(6)

    def execute(_):
        barrier.wait()
        return asyncio.run(run_one(pg_repo, provider()))

    with ThreadPoolExecutor(max_workers=6) as pool:
        results = list(pool.map(execute, range(6)))
    assert sum(results) == 1
    assert pg_repo.status("test-user", job["jobId"])["status"] == "SUCCEEDED"
    with pg_repo.sessions() as db:
        assert db.get(Combination, pg_repo.status("test-user", job["jobId"])["resultId"]) is not None
    assert counts(pg_repo) == (1, 1, 1)


def test_stale_worker_cannot_commit_after_reclaim(pg_repo):
    accept_sample(pg_repo)
    first = pg_repo.claim()
    pg_repo.clock = lambda: 1061
    second = pg_repo.claim()
    from app.services.combination_calculator import calculate_combination
    from app.services.combination_models import parse_calculation_input

    calculation = parse_calculation_input(second.snapshot["calculationInput"])
    result = asyncio.run(calculate_combination(calculation, provider()))
    assert not pg_repo.complete(first, result, draft_payload(first, result))
    assert pg_repo.complete(second, result, draft_payload(second, result))
    assert not pg_repo.complete(second, result, draft_payload(second, result))
    assert counts(pg_repo) == (1, 1, 1)


class StalledCandidates:
    async def candidates(self, semantic_id, ingredient_name):
        await asyncio.sleep(3600)


def test_killed_worker_process_is_replaced_after_its_lease(pg_repo):
    job_id = accept_sample(pg_repo)["jobId"]
    bind = pg_repo.sessions.kw["bind"]
    with bind.connect() as db:
        schema = db.scalar(text("SELECT current_schema()"))
    worker = subprocess.Popen(
        [sys.executable, "-m", "app.workers.generation",
         "--candidate-factory", "tests.test_generation_postgres:StalledCandidates"],
        cwd=Path(__file__).parents[1],
        env={
            **os.environ, "DB_HOST": bind.url.host, "DB_PORT": str(bind.url.port or 5432),
            "DB_NAME": bind.url.database, "DB_USERNAME": bind.url.username,
            "DB_PASSWORD": bind.url.password, "DB_SCHEMA": schema,
        },
    )

    def job():
        with pg_repo.sessions() as db:
            return db.get(GenerationJob, job_id)

    try:
        deadline = monotonic() + 30
        while job().token is None:
            assert worker.poll() is None and monotonic() < deadline
            sleep(0.1)
    finally:
        worker.kill()
        worker.wait(10)

    assert (job().status, job().attempts) == ("RUNNING", 1)
    pg_repo.clock = time
    assert pg_repo.claim() is None  # the dead worker still holds its lease
    pg_repo.clock = lambda: time() + pg_repo.lease_seconds
    assert asyncio.run(run_one(pg_repo, provider()))
    assert (job().status, job().attempts) == ("SUCCEEDED", 2)
    assert counts(pg_repo) == (1, 1, 1)


def calculated(claim):
    from app.services.combination_calculator import calculate_combination
    from app.services.combination_models import parse_calculation_input

    calculation = parse_calculation_input(claim.snapshot["calculationInput"])
    result = asyncio.run(calculate_combination(calculation, provider()))
    return result, draft_payload(claim, result)


def try_cancel(repo, job_id):
    try:
        return repo.cancel("test-user", job_id)
    except JobError as error:
        return error.code


@pytest.mark.parametrize("first", ["cancel", "complete"])
def test_first_commit_decides_between_cancel_and_complete(pg_repo, first):
    job_id = accept_sample(pg_repo)["jobId"]
    claim = pg_repo.claim()
    result, payload = calculated(claim)
    actions = {
        "cancel": lambda: try_cancel(pg_repo, job_id),
        "complete": lambda: pg_repo.complete(claim, result, payload),
    }
    locked, release = Event(), Event()

    def hold(session, _context):
        # Pause the first writer after its UPDATE, while it still owns the row lock.
        if not locked.is_set():
            locked.set()
            assert release.wait(10)

    second = "complete" if first == "cancel" else "cancel"
    event.listen(pg_repo.sessions, "after_flush", hold)
    try:
        with ThreadPoolExecutor(max_workers=2) as pool:
            winner = pool.submit(actions[first])
            assert locked.wait(10)
            loser = pool.submit(actions[second])
            with pytest.raises(TimeoutError):
                loser.result(timeout=0.5)
            release.set()
            assert winner.result(10) is True
            assert loser.result(10) == (False if second == "complete" else "JOB_ALREADY_FINISHED")
    finally:
        release.set()
        event.remove(pg_repo.sessions, "after_flush", hold)
    status = pg_repo.status("test-user", job_id)["status"]
    assert status == ("CANCELED" if first == "cancel" else "SUCCEEDED")
    assert counts(pg_repo) == ((1, 0, 0) if first == "cancel" else (1, 1, 1))


def test_concurrent_cancel_and_complete_leave_one_outcome(pg_repo):
    for _ in range(10):
        before = counts(pg_repo)
        job_id = accept_sample(pg_repo)["jobId"]
        claim = pg_repo.claim()
        result, payload = calculated(claim)
        barrier = Barrier(3)

        def run(action, *args, barrier=barrier):
            barrier.wait()
            return action(*args)

        with ThreadPoolExecutor(max_workers=3) as pool:
            completed = pool.submit(run, pg_repo.complete, claim, result, payload)
            cancels = [pool.submit(run, try_cancel, pg_repo, job_id) for _ in range(2)]
            outcomes = [completed.result(10), *(c.result(10) for c in cancels)]
        assert outcomes.count(True) == 1, outcomes
        saved = int(outcomes[0] is True)
        assert pg_repo.status("test-user", job_id)["status"] == (
            "SUCCEEDED" if saved else "CANCELED"
        )
        assert counts(pg_repo) == (before[0] + 1, before[1] + saved, before[2] + saved)


def test_canceled_waiting_job_is_never_claimed(pg_repo):
    job_id = accept_sample(pg_repo)["jobId"]
    assert pg_repo.cancel("test-user", job_id)
    assert pg_repo.claim() is None
    assert not asyncio.run(run_one(pg_repo, provider()))
    assert counts(pg_repo) == (1, 0, 0)


def test_outbox_insert_failure_is_atomic_on_postgres(pg_repo):
    job = accept_sample(pg_repo)

    def fail(*args):
        raise RuntimeError("outbox storage failure")

    event.listen(CombinationOutbox, "before_insert", fail)
    try:
        asyncio.run(run_one(pg_repo, provider()))
    finally:
        event.remove(CombinationOutbox, "before_insert", fail)
    assert pg_repo.status("test-user", job["jobId"])["status"] == "FAILED"
    assert counts(pg_repo) == (1, 0, 0)


def test_conditions_cannot_change_between_card_check_and_accept(pg_repo):
    request_id, runtime = str(uuid4()), EventRuntime()
    conditions = {
        "situation": "집들이", "headcount": 2, "date": None, "dishes": [], "excludes": [],
        "allergens": [], "cookingTime": "ANY", "budget": {"type": "ANY", "amountKrw": None},
    }
    payload = {"status": "CONFIRMED", "cookMode": "COOK", "conditions": conditions}
    card_input = Snapshot("test-user", request_id, 1, conditions, "", "COOK")
    with pg_repo.sessions.begin() as db:
        db.add(Shopping(
            id=request_id, owner="test-user", payload=payload, revision=1, expires=time() + 600
        ))
        db.flush()
        card_job = runtime.start_cards(db, card_input, "")
        db.get(Shopping, request_id).payload = {**payload, "_cardJob": str(card_job)}
    runtime.execute(pg_repo.sessions.kw["bind"], card_job, card_input)
    with pg_repo.sessions() as db:
        card_id = runtime.read(db, card_job).cards[0].eventCardId

    checked, release = Event(), Event()
    source = CardSnapshots(runtime, sample_data())

    def resolve(db):
        snapshot = source.resolve(db, "test-user", request_id, card_id)
        checked.set()
        assert release.wait(10)
        return snapshot

    def edit():
        with pg_repo.sessions.begin() as db:
            row = db.get(Shopping, request_id, with_for_update=True)
            row.revision += 1
            return db.query(GenerationJob).count()

    body = {"requestId": request_id, "eventCardId": card_id}
    with ThreadPoolExecutor(max_workers=2) as pool:
        accepted = pool.submit(pg_repo.accept_from, "test-user", str(uuid4()), body, resolve)
        assert checked.wait(10)
        edited = pool.submit(edit)
        with pytest.raises(TimeoutError):
            edited.result(timeout=0.5)
        release.set()
        assert accepted.result(10)["status"] == "RUNNING"
        assert edited.result(10) == 1  # the edit only proceeds once the job is committed


def test_concurrent_item_edits_keep_only_one(pg_repo, completed):
    calculation, context, products = completed
    barrier = Barrier(2, timeout=10)
    with pg_repo.sessions.begin() as db:
        store_completed_combination(db, "me", calculation, context, products)

    def edit(index):
        with pg_repo.sessions() as db:
            row = owned_combination_snapshot(db, context.combinationId, "me")
            current = DetailContext.model_validate(row.context)
            target = current.items[index].model_copy(update={"excluded": True})
            barrier.wait()
            try:
                change = (change_items(current, target), products, calculation, target.itemId)
                commit_items(db, row, change)
                return 200
            except CombinationError as error:
                assert not db.in_transaction()
                return error.status

    with ThreadPoolExecutor(2) as pool:
        assert sorted(pool.map(edit, [0, 1])) == [200, 409]
    with pg_repo.sessions() as db:
        assert db.get(Combination, context.combinationId).version == 2
        assert len(db.scalars(select(CombinationOutbox)).all()) == 2


def test_concurrent_internal_generation_returns_one_result(pg_repo, generation_request):  # noqa: F811
    settings = Settings(_env_file=None, db_password="test", llm_mode="mock")
    barrier = Barrier(4, timeout=10)

    def generate(_):
        barrier.wait()
        with pg_repo.sessions() as db:
            row = asyncio.run(generate_completed_combination(db, generation_request, settings))
            result = row.id
            db.commit()
            return result

    with ThreadPoolExecutor(4) as pool:
        assert len(set(pool.map(generate, range(4)))) == 1
    with pg_repo.sessions() as db:
        assert len(db.scalars(select(Combination)).all()) == 1
        assert len(db.scalars(select(CombinationOutbox)).all()) == 1


def test_repeated_http_requests_are_handled_once(pg_repo, monkeypatch):
    """The same command sent eight times at once, for every step from conditions to saving."""
    settings = Settings(
        _env_file=None, db_password="test", trust_gateway=True, llm_mode="mock",
        generation_sample_data=True,
    )
    app = create_app(settings)
    app.state.generation_repository = pg_repo
    defaults = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))
    monkeypatch.setattr(
        "app.services.household.update_default",
        lambda cfg, user, key, count, version: defaults.append(count) or version + 1,
    )

    def sessions():
        with pg_repo.sessions() as db:
            yield db

    app.dependency_overrides[get_db] = sessions
    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:

        def at_once(method, url, status, **kwargs):
            barrier = Barrier(8, timeout=10)
            headers = {"Idempotency-Key": str(uuid4()), **kwargs.pop("headers", {})}

            def send(_):
                barrier.wait()
                return client.request(method, url, headers=headers, **kwargs)

            with ThreadPoolExecutor(8) as pool:
                responses = list(pool.map(send, range(8)))
            assert {response.status_code for response in responses} == {status}, responses[0].text
            bodies = [response.json()["data"] for response in responses]
            assert all(body == bodies[0] for body in bodies)
            return bodies[0]

        path = create(client, "집들이 4명")
        at_once("PATCH", path + "/conditions", 200, json={
            "confirm": True, "saveHeadcountAsDefault": True,
        })
        assert defaults == [4]
        at_once("POST", path + "/event-cards", 202)
        card = client.get(path + "/event-cards").json()["data"]["cards"][0]["eventCardId"]
        job = at_once("POST", "/api/v1/combinations", 202, json={
            "requestId": path.rsplit("/", 1)[1], "eventCardId": card,
        })["jobId"]
        assert counts(pg_repo) == (1, 0, 0)
        assert asyncio.run(run_one(pg_repo, create_candidates(settings)))
        result = client.get("/api/v1/ai-shopping/jobs/" + job).json()["data"]["resultId"]
        saved = at_once(
            "PUT", f"/api/v1/combinations/{result}/saved", 200,
            json={"saved": True}, headers={"If-Match": "1"},
        )
    with pg_repo.sessions() as db:
        events = db.scalars(select(CombinationOutbox)).all()
        assert sorted(row.payload["action"] for row in events) == ["DRAFT", "SAVE"]
        assert saved["eventId"] in {row.event_id for row in events}


def _pg_shopping_app(pg_repo):
    settings = Settings(
        _env_file=None,
        db_password="test",
        trust_gateway=True,
        llm_mode="mock",
    )
    app = create_app(settings)
    app.state.generation_repository = pg_repo

    def sessions():
        with pg_repo.sessions() as db:
            yield db

    app.dependency_overrides[get_db] = sessions
    return app


def test_postgres_confirm_race_local_edit_first_blocks_preference_save(pg_repo, monkeypatch):
    """Issue #221 (forward): local edit on reqA commits first -> reqB must NOT mutate Preference."""
    app = _pg_shopping_app(pg_repo)
    pref_calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))
    monkeypatch.setattr(
        "app.services.household.update_default",
        lambda cfg, user, key, count, version: pref_calls.append((key, count, version))
        or version + 1,
    )

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path_a = create(client, "집들이 2명")
        path_b = create(client, "생일 3명")
        req_a = path_a.rsplit("/", 1)[1]
        req_b = path_b.rsplit("/", 1)[1]
        key = str(uuid4())

        a_flushed, release_a = Event(), Event()

        def hold_a(session, _context):
            if any(isinstance(obj, Command) and obj.request_id == req_a for obj in session.new):
                a_flushed.set()
                assert release_a.wait(10)

        event.listen(pg_repo.sessions, "after_flush", hold_a)
        try:
            with ThreadPoolExecutor(max_workers=2) as pool:
                fut_a = pool.submit(
                    client.patch,
                    path_a + "/conditions",
                    json={"dishes": ["파스타"]},
                    headers={"Idempotency-Key": key},
                )
                assert a_flushed.wait(10)
                fut_b = pool.submit(
                    client.patch,
                    path_b + "/conditions",
                    json={"confirm": True, "saveHeadcountAsDefault": True},
                    headers={"Idempotency-Key": key},
                )
                with pytest.raises(TimeoutError):
                    fut_b.result(timeout=0.3)
                assert pref_calls == []
                release_a.set()
                res_a = fut_a.result(10)
                res_b = fut_b.result(10)
        finally:
            a_flushed.set()
            release_a.set()
            event.remove(pg_repo.sessions, "after_flush", hold_a)

    assert res_a.status_code == 200
    assert res_a.json()["data"]["conditions"]["dishes"] == ["파스타"]
    assert res_b.status_code == 422
    assert res_b.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"
    assert pref_calls == []
    with pg_repo.sessions() as db:
        row_b = db.get(Shopping, req_b)
        assert row_b.payload["status"] == "EXTRACTED"
        assert row_b.payload["defaultHeadcount"] == 4
        assert row_b.revision == 1
        cmd = db.get(Command, ("test-user", key))
        assert cmd is not None and cmd.request_id == req_a


def test_postgres_confirm_race_preference_save_first_blocks_local_edit(pg_repo, monkeypatch):
    """Issue #221 (reverse): Preference save on reqB commits first -> reqA is rejected cleanly."""
    app = _pg_shopping_app(pg_repo)
    pref_calls = []
    b_in_pref, release_b = Event(), Event()
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))

    def slow_update(cfg, user, key, count, version):
        pref_calls.append((key, count, version))
        b_in_pref.set()
        assert release_b.wait(10)
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", slow_update)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path_a = create(client, "집들이 2명")
        path_b = create(client, "생일 3명")
        req_a = path_a.rsplit("/", 1)[1]
        req_b = path_b.rsplit("/", 1)[1]
        key = str(uuid4())

        try:
            with ThreadPoolExecutor(max_workers=2) as pool:
                fut_b = pool.submit(
                    client.patch,
                    path_b + "/conditions",
                    json={"confirm": True, "saveHeadcountAsDefault": True},
                    headers={"Idempotency-Key": key},
                )
                assert b_in_pref.wait(10)
                fut_a = pool.submit(
                    client.patch,
                    path_a + "/conditions",
                    json={"dishes": ["파스타"]},
                    headers={"Idempotency-Key": key},
                )
                with pytest.raises(TimeoutError):
                    fut_a.result(timeout=0.3)
                release_b.set()
                res_b = fut_b.result(10)
                res_a = fut_a.result(10)
        finally:
            b_in_pref.set()
            release_b.set()

    assert res_b.status_code == 200
    assert res_b.json()["data"]["status"] == "CONFIRMED"
    assert res_b.json()["data"]["defaultHeadcount"] == 3
    assert res_a.status_code == 422
    assert res_a.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"
    assert pref_calls == [(key, 3, 1)]
    with pg_repo.sessions() as db:
        row_a = db.get(Shopping, req_a)
        assert row_a.payload["conditions"]["dishes"] == []
        assert row_a.payload["status"] == "EXTRACTED"
        assert row_a.revision == 1
        cmd = db.get(Command, ("test-user", key))
        assert cmd is not None and cmd.request_id == req_b


def test_postgres_confirm_concurrent_same_request_calls_preference_once(pg_repo, monkeypatch):
    """Issue #221: concurrent identical confirm requests call Preference exactly once."""
    app = _pg_shopping_app(pg_repo)
    pref_calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))

    def slow_once(cfg, user, key, count, version):
        pref_calls.append((key, count, version))
        sleep(0.05)
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", slow_once)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 5명")
        key = str(uuid4())
        barrier = Barrier(6, timeout=10)

        def send(_):
            barrier.wait()
            return client.patch(
                path + "/conditions",
                json={"confirm": True, "saveHeadcountAsDefault": True},
                headers={"Idempotency-Key": key},
            )

        with ThreadPoolExecutor(max_workers=6) as pool:
            responses = list(pool.map(send, range(6)))

    assert {r.status_code for r in responses} == {200}
    bodies = [r.json()["data"] for r in responses]
    assert all(body == bodies[0] for body in bodies)
    assert bodies[0]["status"] == "CONFIRMED"
    assert bodies[0]["defaultHeadcount"] == 5
    assert pref_calls == [(key, 5, 1)]


def test_postgres_confirm_preference_failure_rolls_back_and_retries(pg_repo, monkeypatch):
    """Preference 503 response loss keeps claim to block hijacking and allows identical retry."""
    app = _pg_shopping_app(pg_repo)
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", flaky_update)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 2명")
        other_path = create(client, "생일 3명")
        req_id = path.rsplit("/", 1)[1]
        key = str(uuid4())
        body = {"headcount": 6, "confirm": True, "saveHeadcountAsDefault": True}

        first = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
        assert first.status_code == 503
        assert first.json()["error"]["code"] == "SAVE_RESULT_UNKNOWN"
        with pg_repo.sessions() as db:
            assert db.get(Command, ("test-user", key)) is None
            claim = db.get(CommandClaim, ("test-user", key))
            assert claim is not None
            assert claim.request_id == req_id
            assert claim.body == body
            assert claim.fingerprint["headcount"] == 6
            assert claim.fingerprint["version"] == 1
            assert claim.fingerprint["save_default"] is True
            assert claim.fingerprint["base_state_hash"]
            row = db.get(Shopping, req_id)
            assert row.payload["status"] == "EXTRACTED"
            assert row.payload["conditions"]["headcount"] == 2
            assert row.dirty_count is False

        # Different requestId or different payload with same key must be rejected (0 Preference calls).
        hijack_req = client.patch(
            other_path + "/conditions",
            json={"confirm": True, "saveHeadcountAsDefault": True},
            headers={"Idempotency-Key": key},
        )
        assert hijack_req.status_code == 422
        assert hijack_req.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"

        hijack_body = client.patch(
            path + "/conditions",
            json={"headcount": 7, "confirm": True, "saveHeadcountAsDefault": True},
            headers={"Idempotency-Key": key},
        )
        assert hijack_body.status_code == 422
        assert hijack_body.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"
        assert attempts == [(key, 6, 1)]

        second = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
        assert second.status_code == 200
        assert second.json()["data"]["status"] == "CONFIRMED"
        assert second.json()["data"]["conditions"]["headcount"] == 6
        assert second.json()["data"]["defaultHeadcount"] == 6
        with pg_repo.sessions() as db:
            assert db.get(CommandClaim, ("test-user", key)) is None
            assert db.get(Command, ("test-user", key)) is not None

        replay_res = client.patch(
            path + "/conditions", json=body, headers={"Idempotency-Key": key}
        )
        assert replay_res.status_code == 200
        assert replay_res.json() == second.json()
    assert attempts == [(key, 6, 1), (key, 6, 1)]


def test_postgres_confirm_412_conflict_preserves_dirty_count_and_blocks_hijack(
    pg_repo, monkeypatch
):
    """Preference 412->409 refresh must not dirty_count=True and must keep claim against hijack."""
    import httpx

    from app.services import household

    app = _pg_shopping_app(pg_repo)
    app.state.settings.internal_key = "test-internal"
    app.state.settings.household_read_url = "https://pref/{userId}"
    app.state.settings.household_write_url = "https://pref/{userId}/household-size"

    get_calls = []
    patch_calls = []

    def fake_get(url, headers, timeout):
        get_calls.append(url)
        if len(get_calls) <= 3:
            return httpx.Response(
                200,
                json={"onboarding": {"answers": {"householdSize": "THREE_FOUR"}}},
                headers={"Preference-Profile-Version": "v1"},
                request=httpx.Request("GET", url),
            )
        return httpx.Response(
            200,
            json={"onboarding": {"answers": {"householdSize": "TWO"}}},
            headers={"Preference-Profile-Version": "v2"},
            request=httpx.Request("GET", url),
        )

    def fake_patch(url, headers, json, timeout):
        patch_calls.append(
            (headers["Idempotency-Key"], headers["If-Preference-Profile-Version"], json)
        )
        if headers["If-Preference-Profile-Version"] == "v1":
            return httpx.Response(412, request=httpx.Request("PATCH", url))
        return httpx.Response(
            204,
            headers={"Preference-Profile-Version": "v3"},
            request=httpx.Request("PATCH", url),
        )

    monkeypatch.setattr(household.httpx, "get", fake_get)
    monkeypatch.setattr(household.httpx, "patch", fake_patch)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path_a = create(client, "집들이 3명")
        path_b = create(client, "생일 4명")
        path_c = create(client, "캠핑 3명")
        req_a = path_a.rsplit("/", 1)[1]
        req_c = path_c.rsplit("/", 1)[1]
        key = str(uuid4())
        body = {"headcount": 5, "confirm": True, "saveHeadcountAsDefault": True}

        conflict = client.patch(path_a + "/conditions", json=body, headers={"Idempotency-Key": key})
        assert conflict.status_code == 409
        assert conflict.json()["error"]["code"] == "VERSION_CONFLICT"

        with pg_repo.sessions() as db:
            row_a = db.get(Shopping, req_a)
            assert row_a.payload["status"] == "EXTRACTED"
            assert row_a.payload["conditions"]["headcount"] == 3
            assert row_a.payload["defaultHeadcount"] == 2
            assert row_a.payload["_version"] == "v2"
            assert row_a.dirty_count is False
            assert db.get(Command, ("test-user", key)) is None
            claim = db.get(CommandClaim, ("test-user", key))
            assert claim is not None
            assert claim.request_id == req_a
            assert claim.fingerprint["headcount"] == 5
            assert claim.fingerprint["version"] == "v1"
            assert claim.fingerprint["conflicted"] is True
            assert claim.fingerprint["save_default"] is True
            assert claim.fingerprint["base_state_hash"]

        hijack = client.patch(
            path_b + "/conditions",
            json={"confirm": True, "saveHeadcountAsDefault": True},
            headers={"Idempotency-Key": key},
        )
        assert hijack.status_code == 422
        assert hijack.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"
        assert len(patch_calls) == 1

        retried_same_key = client.patch(
            path_a + "/conditions", json=body, headers={"Idempotency-Key": key}
        )
        assert retried_same_key.status_code == 409
        assert retried_same_key.json()["error"]["code"] == "VERSION_CONFLICT"
        assert len(patch_calls) == 1
        with pg_repo.sessions() as db:
            assert db.get(Command, ("test-user", key)) is None
            claim = db.get(CommandClaim, ("test-user", key))
            assert claim is not None
            assert claim.fingerprint["version"] == "v1"
            assert claim.fingerprint["conflicted"] is True

        new_key = str(uuid4())
        reconfirmed = client.patch(
            path_a + "/conditions", json=body, headers={"Idempotency-Key": new_key}
        )
        assert reconfirmed.status_code == 200
        assert reconfirmed.json()["data"]["status"] == "CONFIRMED"
        assert reconfirmed.json()["data"]["defaultHeadcount"] == 5
        assert patch_calls == [
            (key, "v1", {"headcount": 5}),
            (new_key, "v2", {"headcount": 5}),
        ]
        with pg_repo.sessions() as db:
            assert db.get(CommandClaim, ("test-user", new_key)) is None
            assert db.get(Command, ("test-user", new_key)) is not None

        replayed = client.patch(
            path_a + "/conditions", json=body, headers={"Idempotency-Key": new_key}
        )
        assert replayed.status_code == 200
        assert replayed.json() == reconfirmed.json()
        assert len(patch_calls) == 2

        conflict_c = client.patch(
            path_c + "/conditions",
            json=body,
            headers={"Idempotency-Key": str(uuid4())},
        )
        assert conflict_c.status_code == 409
        with pg_repo.sessions() as db:
            assert db.get(Shopping, req_c).dirty_count is False
        plain_confirm = client.patch(path_c + "/conditions", json={"confirm": True})
        assert plain_confirm.status_code == 200
        assert plain_confirm.json()["data"]["status"] == "CONFIRMED"
        assert plain_confirm.json()["data"]["conditions"]["headcount"] == 3


@pytest.mark.parametrize("timeout_setting", ["statement_timeout", "lock_timeout"])
def test_postgres_confirm_lock_wait_timeout_returns_503(pg_repo, monkeypatch, timeout_setting):
    """Advisory lock wait exceeding statement_timeout/lock_timeout returns 503, not 500."""
    bind = pg_repo.sessions.kw["bind"]
    with bind.connect() as conn:
        schema = conn.scalar(text("SELECT current_schema()"))

    timeout_engine = create_engine(
        bind.url,
        connect_args={"options": f"-csearch_path={schema} -c{timeout_setting}=150ms"},
    )
    timeout_sessions = sessionmaker(bind=timeout_engine, expire_on_commit=False)

    holder_app = _pg_shopping_app(pg_repo)
    waiter_app = create_app(
        Settings(_env_file=None, db_password="test", trust_gateway=True, llm_mode="mock")
    )
    waiter_app.state.generation_repository = pg_repo

    def waiter_db():
        with timeout_sessions() as db:
            yield db

    waiter_app.dependency_overrides[get_db] = waiter_db

    entered, release = Event(), Event()
    pref_calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))

    def paused_update(cfg, user, key, count, version):
        pref_calls.append((key, count, version))
        entered.set()
        assert release.wait(10)
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", paused_update)

    try:
        with (
            TestClient(holder_app, headers={"X-User-Id": "test-user"}) as holder_client,
            TestClient(waiter_app, headers={"X-User-Id": "test-user"}) as waiter_client,
        ):
            path_a = create(holder_client, "집들이 2명")
            path_b = create(holder_client, "생일 3명")
            key = str(uuid4())

            with ThreadPoolExecutor(max_workers=2) as pool:
                fut_holder = pool.submit(
                    holder_client.patch,
                    path_a + "/conditions",
                    json={"confirm": True, "saveHeadcountAsDefault": True},
                    headers={"Idempotency-Key": key},
                )
                assert entered.wait(10)
                waiter_res = waiter_client.patch(
                    path_b + "/conditions",
                    json={"confirm": True, "saveHeadcountAsDefault": True},
                    headers={"Idempotency-Key": key},
                )
                assert waiter_res.status_code == 503
                assert waiter_res.json()["error"]["code"] == "SERVICE_UNAVAILABLE"
                assert pref_calls == [(key, 2, 1)]
                release.set()
                holder_res = fut_holder.result(10)
                assert holder_res.status_code == 200
    finally:
        entered.set()
        release.set()
        timeout_engine.dispose()

    with pg_repo.sessions() as db:
        assert db.get(CommandClaim, ("test-user", key)) is None
        assert db.get(Command, ("test-user", key)) is not None


def test_postgres_confirm_different_keys_or_owners_do_not_block(pg_repo, monkeypatch):
    """Advisory lock is scoped to (owner, idempotency_key); other keys/owners stay parallel."""
    app = _pg_shopping_app(pg_repo)
    entered, release = Event(), Event()
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))

    def paused_update(cfg, user, key, count, version):
        entered.set()
        assert release.wait(10)
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", paused_update)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path_a = create(client, "집들이 2명")
        path_b = create(client, "생일 3명")
        path_other = (
            "/api/v1/ai-shopping/requests/"
            + client.post(
                "/api/v1/ai-shopping/requests",
                json={"inputType": "TEXT", "utterance": "캠핑 4명"},
                headers={"X-User-Id": "other-user"},
            ).json()["data"]["requestId"]
        )
        key_1, key_2 = str(uuid4()), str(uuid4())

        try:
            with ThreadPoolExecutor(max_workers=3) as pool:
                fut_1 = pool.submit(
                    client.patch,
                    path_a + "/conditions",
                    json={"confirm": True, "saveHeadcountAsDefault": True},
                    headers={"Idempotency-Key": key_1},
                )
                assert entered.wait(10)
                fut_2 = pool.submit(
                    client.patch,
                    path_b + "/conditions",
                    json={"dishes": ["피자"]},
                    headers={"Idempotency-Key": key_2},
                )
                fut_3 = pool.submit(
                    client.patch,
                    path_other + "/conditions",
                    json={"dishes": ["바베큐"]},
                    headers={"X-User-Id": "other-user", "Idempotency-Key": key_1},
                )
                assert fut_2.result(3).status_code == 200
                assert fut_3.result(3).status_code == 200
                release.set()
                assert fut_1.result(10).status_code == 200
        finally:
            entered.set()
            release.set()


def test_postgres_confirm_retry_preserves_original_headcount_after_local_edit(
    pg_repo, monkeypatch
):
    """P1-1 on PostgreSQL: local headcount edit after 503 must not break retry or change count."""
    app = _pg_shopping_app(pg_repo)
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "v1"))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return "v2"

    monkeypatch.setattr("app.services.household.update_default", flaky_update)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 2명")
        req_id = path.rsplit("/", 1)[1]
        key = str(uuid4())
        body = {"confirm": True, "saveHeadcountAsDefault": True}

        first = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
        assert first.status_code == 503

        edited = client.patch(path + "/conditions", json={"headcount": 5})
        assert edited.status_code == 200
        assert edited.json()["data"]["conditions"]["headcount"] == 5

        retried = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
        assert retried.status_code == 200
        assert retried.json()["data"]["status"] == "EXTRACTED"
        assert retried.json()["data"]["conditions"]["headcount"] == 5
        assert retried.json()["data"]["defaultHeadcount"] == 2
        assert attempts == [(key, 2, "v1"), (key, 2, "v1")]

        replayed = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
        assert replayed.status_code == 200
        assert replayed.json() == retried.json()
        assert len(attempts) == 2

    with pg_repo.sessions() as db:
        assert db.get(CommandClaim, ("test-user", key)) is None
        cmd = db.get(Command, ("test-user", key))
        assert cmd is not None and cmd.request_id == req_id
        assert db.get(Shopping, req_id).dirty_count is True


def test_postgres_confirm_retry_preserves_original_version_after_503(pg_repo, monkeypatch):
    """P1-2 on PostgreSQL: payload _version bump after 503 must not override preserved v1."""
    app = _pg_shopping_app(pg_repo)
    attempts = []
    defaults_state = {"value": (4, "v1")}
    monkeypatch.setattr("app.services.household.defaults", lambda *args: defaults_state["value"])

    def update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        if len(attempts) == 2:
            defaults_state["value"] = (3, "v2")
            raise Problem(409, "VERSION_CONFLICT")
        return "v3"

    monkeypatch.setattr("app.services.household.update_default", update)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 2명")
        req_id = path.rsplit("/", 1)[1]
        key = str(uuid4())
        body = {"confirm": True, "saveHeadcountAsDefault": True}

        assert (
            client.patch(
                path + "/conditions", json=body, headers={"Idempotency-Key": key}
            ).status_code
            == 503
        )
        assert (
            client.patch(
                path + "/conditions", json=body, headers={"Idempotency-Key": str(uuid4())}
            ).status_code
            == 409
        )
        with pg_repo.sessions() as db:
            assert db.get(Shopping, req_id).payload["_version"] == "v2"

        retried = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
        assert retried.status_code == 200
        assert attempts[0] == (key, 2, "v1")
        assert attempts[2] == (key, 2, "v1")

    with pg_repo.sessions() as db:
        assert db.get(CommandClaim, ("test-user", key)) is None
        assert db.get(Command, ("test-user", key)) is not None


def test_postgres_confirm_single_connection_pool_never_starves(pg_repo, monkeypatch):
    """Single-session 2-phase claim prevents pool starvation on pool_size=1 and concurrent pool_size=2."""
    bind = pg_repo.sessions.kw["bind"]
    with bind.connect() as conn:
        schema = conn.scalar(text("SELECT current_schema()"))

    calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "v1"))
    monkeypatch.setattr(
        "app.services.household.update_default",
        lambda cfg, user, key, count, version: calls.append((key, count, version)) or "v2",
    )

    def make_app(pool_size: int, pool_timeout: int):
        eng = create_engine(
            bind.url,
            connect_args={"options": f"-csearch_path={schema}"},
            pool_size=pool_size,
            max_overflow=0,
            pool_timeout=pool_timeout,
        )
        sess = sessionmaker(bind=eng, expire_on_commit=False)
        app = create_app(
            Settings(_env_file=None, db_password="test", trust_gateway=True, llm_mode="mock")
        )
        app.state.generation_repository = pg_repo

        def get_limited_db():
            with sess() as db:
                yield db

        app.dependency_overrides[get_db] = get_limited_db
        return app, eng

    # 1) pool_size=1, max_overflow=0: strictly 1 DB connection per request must succeed.
    app1, eng1 = make_app(pool_size=1, pool_timeout=2)
    try:
        with TestClient(app1, headers={"X-User-Id": "test-user"}) as client:
            path = create(client, "집들이 3명")
            key1 = str(uuid4())
            res = client.patch(
                path + "/conditions",
                json={"confirm": True, "saveHeadcountAsDefault": True},
                headers={"Idempotency-Key": key1},
            )
            assert res.status_code == 200
            assert res.json()["data"]["defaultHeadcount"] == 3
            assert calls == [(key1, 3, "v1")]
    finally:
        eng1.dispose()

    # 2) pool_size=2, max_overflow=0 with 2 concurrent same-key requests: zero pool deadlock.
    app2, eng2 = make_app(pool_size=2, pool_timeout=5)
    try:
        with TestClient(app2, headers={"X-User-Id": "test-user"}) as client:
            path2 = create(client, "생일 4명")
            key2 = str(uuid4())
            barrier = Barrier(2, timeout=10)

            def send(_):
                barrier.wait()
                return client.patch(
                    path2 + "/conditions",
                    json={"confirm": True, "saveHeadcountAsDefault": True},
                    headers={"Idempotency-Key": key2},
                )

            with ThreadPoolExecutor(max_workers=2) as pool:
                responses = list(pool.map(send, range(2)))
            assert {r.status_code for r in responses} == {200}
            assert responses[0].json()["data"] == responses[1].json()["data"]
            assert [c for c in calls if c[0] == key2] == [(key2, 4, "v1")]
    finally:
        eng2.dispose()


def test_postgres_confirm_prefetches_version_when_initial_version_is_none(pg_repo, monkeypatch):
    """P1-1 on PostgreSQL: resolve and persist v1 before PATCH when initial _version is None."""
    import httpx

    from app.services import household

    app = _pg_shopping_app(pg_repo)
    app.state.settings.internal_key = "test-internal"
    app.state.settings.household_read_url = "https://pref/{userId}"
    app.state.settings.household_write_url = "https://pref/{userId}/household-size"

    state = {"version": "v1", "get_calls": 0}
    patch_calls = []

    def fake_get(url, headers, timeout):
        state["get_calls"] += 1
        if state["get_calls"] == 1:
            raise httpx.ReadTimeout("outage at create")
        return httpx.Response(
            200,
            json={"onboarding": {"answers": {"householdSize": "TWO"}}},
            headers={"Preference-Profile-Version": state["version"]},
            request=httpx.Request("GET", url),
        )

    def fake_patch(url, headers, json, timeout):
        patch_calls.append(
            (headers["Idempotency-Key"], headers["If-Preference-Profile-Version"], json)
        )
        if len(patch_calls) == 1:
            state["version"] = "v2"
            raise httpx.ReadTimeout("response lost after write")
        return httpx.Response(
            204,
            headers={"Preference-Profile-Version": "v2"},
            request=httpx.Request("PATCH", url),
        )

    monkeypatch.setattr(household.httpx, "get", fake_get)
    monkeypatch.setattr(household.httpx, "patch", fake_patch)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 2명")
        req_id = path.rsplit("/", 1)[1]
        with pg_repo.sessions() as db:
            assert db.get(Shopping, req_id).payload["_version"] is None

        key = str(uuid4())
        body = {"confirm": True, "saveHeadcountAsDefault": True}
        first = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
        assert first.status_code == 503
        assert first.json()["error"]["code"] == "SAVE_RESULT_UNKNOWN"
        with pg_repo.sessions() as db:
            claim = db.get(CommandClaim, ("test-user", key))
            assert claim is not None
            assert claim.fingerprint["version"] == "v1"

        retried = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
        assert retried.status_code == 200
        assert retried.json()["data"]["status"] == "CONFIRMED"
        assert retried.json()["data"]["defaultHeadcount"] == 2
        assert state["get_calls"] == 2
        assert patch_calls == [
            (key, "v1", {"headcount": 2}),
            (key, "v1", {"headcount": 2}),
        ]

    with pg_repo.sessions() as db:
        assert db.get(CommandClaim, ("test-user", key)) is None
        assert db.get(Command, ("test-user", key)) is not None


def test_postgres_confirm_retry_does_not_overwrite_newer_confirmed_headcount(
    pg_repo, monkeypatch
):
    """P1-2 on PostgreSQL: stale retry after 503 preserves newer confirmed headcount=5."""
    app = _pg_shopping_app(pg_repo)
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "v1"))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return "v2"

    monkeypatch.setattr("app.services.household.update_default", flaky_update)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 3명")
        req_id = path.rsplit("/", 1)[1]
        key1 = str(uuid4())
        body1 = {"headcount": 2, "confirm": True, "saveHeadcountAsDefault": True}

        first = client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1})
        assert first.status_code == 503

        newer = client.patch(
            path + "/conditions",
            json={"headcount": 5, "confirm": True},
            headers={"Idempotency-Key": str(uuid4())},
        )
        assert newer.status_code == 200
        assert newer.json()["data"]["conditions"]["headcount"] == 5
        assert newer.json()["data"]["status"] == "CONFIRMED"

        retried = client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1})
        assert retried.status_code == 200
        assert attempts == [(key1, 2, "v1"), (key1, 2, "v1")]

        current = client.get(path).json()["data"]
        assert current["conditions"]["headcount"] == 5
        assert current["status"] == "CONFIRMED"

    with pg_repo.sessions() as db:
        row = db.get(Shopping, req_id)
        assert row.payload["conditions"]["headcount"] == 5
        assert row.payload["status"] == "CONFIRMED"
        assert row.dirty_count is False
        assert db.get(CommandClaim, ("test-user", key1)) is None
        assert db.get(Command, ("test-user", key1)) is not None


def test_postgres_confirm_409_refresh_failure_persists_version_before_next_patch(
    pg_repo, monkeypatch
):
    """On PostgreSQL: after 409 refresh fails, same key stays 409 and new key persists v2 before PATCH."""
    import httpx

    from app.services import household

    app = _pg_shopping_app(pg_repo)
    app.state.settings.internal_key = "test-internal"
    app.state.settings.household_read_url = "https://pref/{userId}"
    app.state.settings.household_write_url = "https://pref/{userId}/household-size"

    state = {"version": "v1", "get_calls": 0}
    patch_calls = []

    def fake_get(url, headers, timeout):
        state["get_calls"] += 1
        if state["get_calls"] == 1:
            return httpx.Response(
                200,
                json={"onboarding": {"answers": {"householdSize": "TWO"}}},
                headers={"Preference-Profile-Version": "v1"},
                request=httpx.Request("GET", url),
            )
        if state["get_calls"] == 2:
            raise httpx.ReadTimeout("refresh failed during 409")
        return httpx.Response(
            200,
            json={"onboarding": {"answers": {"householdSize": "TWO"}}},
            headers={"Preference-Profile-Version": state["version"]},
            request=httpx.Request("GET", url),
        )

    def fake_patch(url, headers, json, timeout):
        patch_calls.append(
            (headers["Idempotency-Key"], headers["If-Preference-Profile-Version"], json)
        )
        if len(patch_calls) == 1:
            state["version"] = "v2"
            return httpx.Response(412, request=httpx.Request("PATCH", url))
        if len(patch_calls) == 2:
            state["version"] = "v3"
            raise httpx.ReadTimeout("response lost after v2 write")
        return httpx.Response(
            204,
            headers={"Preference-Profile-Version": "v3"},
            request=httpx.Request("PATCH", url),
        )

    monkeypatch.setattr(household.httpx, "get", fake_get)
    monkeypatch.setattr(household.httpx, "patch", fake_patch)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 2명")
        req_id = path.rsplit("/", 1)[1]
        key1 = str(uuid4())
        key2 = str(uuid4())
        body = {"confirm": True, "saveHeadcountAsDefault": True}

        r1 = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key1})
        assert r1.status_code == 409
        with pg_repo.sessions() as db:
            assert db.get(Shopping, req_id).payload["_version"] is None
            claim1 = db.get(CommandClaim, ("test-user", key1))
            assert claim1 is not None
            assert claim1.fingerprint["version"] == "v1"
            assert claim1.fingerprint["conflicted"] is True

        r1_retry = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key1})
        assert r1_retry.status_code == 409
        assert r1_retry.json()["error"]["code"] == "VERSION_CONFLICT"
        assert state["get_calls"] == 2
        assert len(patch_calls) == 1

        r2 = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key2})
        assert r2.status_code == 503
        with pg_repo.sessions() as db:
            claim2 = db.get(CommandClaim, ("test-user", key2))
            assert claim2 is not None and claim2.fingerprint["version"] == "v2"

        r3 = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key2})
        assert r3.status_code == 200
        assert state["get_calls"] == 3
        assert patch_calls == [
            (key1, "v1", {"headcount": 2}),
            (key2, "v2", {"headcount": 2}),
            (key2, "v2", {"headcount": 2}),
        ]

    with pg_repo.sessions() as db:
        assert db.get(CommandClaim, ("test-user", key2)) is None
        assert db.get(Command, ("test-user", key2)) is not None


def test_postgres_confirm_retry_blocks_aba_overwrite_via_base_revision(pg_repo, monkeypatch):
    """P1-2 ABA on PostgreSQL: 3(rev 1) -> 5(rev 2) -> 3 confirmed(rev 3) stays preserved."""
    app = _pg_shopping_app(pg_repo)
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "v1"))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return "v2"

    monkeypatch.setattr("app.services.household.update_default", flaky_update)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 3명")
        req_id = path.rsplit("/", 1)[1]
        key1 = str(uuid4())
        body1 = {"headcount": 2, "confirm": True, "saveHeadcountAsDefault": True}

        assert (
            client.patch(
                path + "/conditions", json=body1, headers={"Idempotency-Key": key1}
            ).status_code
            == 503
        )
        assert client.patch(path + "/conditions", json={"headcount": 5}).status_code == 200
        assert (
            client.patch(
                path + "/conditions",
                json={"headcount": 3, "confirm": True},
                headers={"Idempotency-Key": str(uuid4())},
            ).status_code
            == 200
        )
        with pg_repo.sessions() as db:
            assert db.get(Shopping, req_id).revision == 3

        retried = client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1})
        assert retried.status_code == 200
        assert attempts == [(key1, 2, "v1"), (key1, 2, "v1")]

        current = client.get(path).json()["data"]
        assert current["conditions"]["headcount"] == 3
        assert current["status"] == "CONFIRMED"

    with pg_repo.sessions() as db:
        row = db.get(Shopping, req_id)
        assert row.revision == 3
        assert row.payload["conditions"]["headcount"] == 3
        assert row.payload["status"] == "CONFIRMED"
        assert db.get(CommandClaim, ("test-user", key1)) is None
        assert db.get(Command, ("test-user", key1)) is not None


def test_postgres_confirm_opaque_version_token_updates_when_sent_version_matches(
    pg_repo, monkeypatch
):
    """P2 on PostgreSQL: opaque version token z-old -> a-new updates _version & defaultHeadcount."""
    app = _pg_shopping_app(pg_repo)
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "z-old"))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return "a-new"

    monkeypatch.setattr("app.services.household.update_default", flaky_update)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 3명")
        req_id = path.rsplit("/", 1)[1]
        key1 = str(uuid4())
        body1 = {"headcount": 2, "confirm": True, "saveHeadcountAsDefault": True}

        assert (
            client.patch(
                path + "/conditions", json=body1, headers={"Idempotency-Key": key1}
            ).status_code
            == 503
        )
        assert client.patch(path + "/conditions", json={"dishes": ["파스타"]}).status_code == 200

        retried = client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1})
        assert retried.status_code == 200
        assert retried.json()["data"]["defaultHeadcount"] == 2
        assert retried.json()["data"]["conditions"]["dishes"] == ["파스타"]
        assert retried.json()["data"]["conditions"]["headcount"] == 3

    with pg_repo.sessions() as db:
        row = db.get(Shopping, req_id)
        assert row.payload["_version"] == "a-new"
        assert row.payload["defaultHeadcount"] == 2


def test_postgres_confirm_conflicted_claim_retry_cannot_overwrite_newer_preference_headcount(
    pg_repo, monkeypatch
):
    """PR #311 review on PostgreSQL: A(503, 2, v1) -> B(200, 5, v2) -> A retries stay 409."""
    import httpx

    from app.services import household

    app = _pg_shopping_app(pg_repo)
    app.state.settings.internal_key = "test-internal"
    app.state.settings.household_read_url = "https://pref/{userId}"
    app.state.settings.household_write_url = "https://pref/{userId}/household-size"

    pref_state = {"headcount": 3, "version": "v1"}
    size_map = {1: "ONE", 2: "TWO", 3: "THREE_FOUR", 5: "FIVE_PLUS"}
    patch_calls = []

    def fake_get(url, headers, timeout):
        return httpx.Response(
            200,
            json={"onboarding": {"answers": {"householdSize": size_map[pref_state["headcount"]]}}},
            headers={"Preference-Profile-Version": pref_state["version"]},
            request=httpx.Request("GET", url),
        )

    def fake_patch(url, headers, json, timeout):
        key = headers["Idempotency-Key"]
        if_ver = headers["If-Preference-Profile-Version"]
        patch_calls.append((key, if_ver, json))
        if len(patch_calls) == 1:
            raise httpx.ReadTimeout("request A timed out before Preference mutation")
        if if_ver != pref_state["version"]:
            return httpx.Response(412, request=httpx.Request("PATCH", url))
        pref_state["headcount"] = json["headcount"]
        pref_state["version"] = f"v{int(pref_state['version'][1:]) + 1}"
        return httpx.Response(
            204,
            headers={"Preference-Profile-Version": pref_state["version"]},
            request=httpx.Request("PATCH", url),
        )

    monkeypatch.setattr(household.httpx, "get", fake_get)
    monkeypatch.setattr(household.httpx, "patch", fake_patch)

    with TestClient(app, headers={"X-User-Id": "test-user"}) as client:
        path = create(client, "집들이 3명")
        req_id = path.rsplit("/", 1)[1]
        key_a = str(uuid4())
        key_b = str(uuid4())
        key_c = str(uuid4())
        body_a = {"headcount": 2, "confirm": True, "saveHeadcountAsDefault": True}
        body_b = {"headcount": 5, "confirm": True, "saveHeadcountAsDefault": True}

        # 1) Request A (2, v1) times out before Preference updates.
        res_a1 = client.patch(path + "/conditions", json=body_a, headers={"Idempotency-Key": key_a})
        assert res_a1.status_code == 503
        assert pref_state == {"headcount": 3, "version": "v1"}

        # 2) Request B (5, v1) succeeds -> local 5, Preference 5 (v2).
        res_b = client.patch(path + "/conditions", json=body_b, headers={"Idempotency-Key": key_b})
        assert res_b.status_code == 200
        assert res_b.json()["data"]["conditions"]["headcount"] == 5
        assert res_b.json()["data"]["defaultHeadcount"] == 5
        assert pref_state == {"headcount": 5, "version": "v2"}

        # 3) Request A 1st retry sends v1 -> 412 -> 409 VERSION_CONFLICT.
        res_a2 = client.patch(path + "/conditions", json=body_a, headers={"Idempotency-Key": key_a})
        assert res_a2.status_code == 409
        assert res_a2.json()["error"]["code"] == "VERSION_CONFLICT"
        assert pref_state == {"headcount": 5, "version": "v2"}
        with pg_repo.sessions() as db:
            claim_a = db.get(CommandClaim, ("test-user", key_a))
            assert claim_a is not None
            assert claim_a.fingerprint["version"] == "v1"
            assert claim_a.fingerprint["conflicted"] is True
            row = db.get(Shopping, req_id)
            assert row.payload["conditions"]["headcount"] == 5
            assert row.payload["defaultHeadcount"] == 5
            assert row.payload["_version"] == "v2"

        # 4) Request A 2nd retry immediately returns 409 with zero extra Preference calls.
        res_a3 = client.patch(path + "/conditions", json=body_a, headers={"Idempotency-Key": key_a})
        assert res_a3.status_code == 409
        assert res_a3.json()["error"]["code"] == "VERSION_CONFLICT"
        assert len(patch_calls) == 3
        assert pref_state == {"headcount": 5, "version": "v2"}
        current = client.get(path).json()["data"]
        assert current["status"] == "CONFIRMED"
        assert current["conditions"]["headcount"] == 5
        assert current["defaultHeadcount"] == 5

        hijack = client.patch(path + "/conditions", json=body_b, headers={"Idempotency-Key": key_a})
        assert hijack.status_code == 422
        assert hijack.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"
        assert len(patch_calls) == 3

        # 5) User confirms with a fresh key_c against latest v2 -> v3.
        res_c = client.patch(path + "/conditions", json=body_a, headers={"Idempotency-Key": key_c})
        assert res_c.status_code == 200
        assert res_c.json()["data"]["status"] == "CONFIRMED"
        assert res_c.json()["data"]["conditions"]["headcount"] == 2
        assert res_c.json()["data"]["defaultHeadcount"] == 2
        assert pref_state == {"headcount": 2, "version": "v3"}
        assert patch_calls == [
            (key_a, "v1", {"headcount": 2}),
            (key_b, "v1", {"headcount": 5}),
            (key_a, "v1", {"headcount": 2}),
            (key_c, "v2", {"headcount": 2}),
        ]


def test_postgres_command_lock_scopes_57014_to_lock_acquisition_only(pg_repo):
    """57014 inside command_lock body propagates as OperationalError, while lock waits map to 503."""
    from sqlalchemy.exc import OperationalError

    from app.api.shopping import command_lock, owned

    bind = pg_repo.sessions.kw["bind"]
    with bind.connect() as conn:
        schema = conn.scalar(text("SELECT current_schema()"))

    timeout_engine = create_engine(
        bind.url,
        connect_args={"options": f"-csearch_path={schema} -cstatement_timeout=100ms"},
    )
    timeout_sessions = sessionmaker(bind=timeout_engine, expire_on_commit=False)

    req_id = str(uuid4())
    with pg_repo.sessions.begin() as db:
        db.add(
            Shopping(
                id=req_id,
                owner="test-user",
                payload={"status": "EXTRACTED", "conditions": {"situation": "집들이", "headcount": 2}},
                expires=time() + 600,
            )
        )

    try:
        # 1) Slow query inside command_lock body must NOT be converted to 503.
        with (
            timeout_sessions() as db,
            pytest.raises(OperationalError) as exc_info,
            command_lock(db, "test-user", str(uuid4())),
        ):
            db.execute(text("SELECT pg_sleep(0.3)"))
        cause = getattr(exc_info.value, "orig", None)
        sqlstate = getattr(cause, "sqlstate", None) or getattr(cause, "pgcode", None)
        assert sqlstate == "57014"

        # 2) Row-lock wait in owned(..., lock=True) DOES map 57014 to 503 SERVICE_UNAVAILABLE.
        locked, release = Event(), Event()

        def hold_row():
            with pg_repo.sessions.begin() as holder_db:
                holder_db.get(Shopping, req_id, with_for_update=True)
                locked.set()
                assert release.wait(10)

        with ThreadPoolExecutor(max_workers=1) as pool:
            holder = pool.submit(hold_row)
            assert locked.wait(10)
            try:
                with timeout_sessions() as waiter_db, pytest.raises(Problem) as problem_info:
                    owned(waiter_db, req_id, "test-user", lock=True)
                assert problem_info.value.status == 503
                assert problem_info.value.code == "SERVICE_UNAVAILABLE"
            finally:
                release.set()
                holder.result(10)
    finally:
        timeout_engine.dispose()


def test_postgres_title_rename_syncs_detail_snapshot_outbox_and_ord_i03_http(pg_repo, completed):
    from tests.test_combination_items import product
    from tests.test_ord_i03_title_sync import _start_loopback_server

    calculation, context, products = completed
    with pg_repo.sessions() as db:
        store_completed_combination(db, "test-user", calculation, context, products)
        db.commit()

    rows = {
        p.productId: product(
            p.productId,
            category="snack" if p.productId == "0003001" else "rice",
            discount_price=p.discountPrice,
            price=p.price,
        )
        for p in products
    }
    rows.update(
        {
            "pg-alt-1": product("pg-alt-1", category="rice", discount_price=900, price=1100),
            "pg-alt-2": product("pg-alt-2", category="rice", discount_price=1200, price=1400),
        }
    )

    server, thread, base_url, recorded = _start_loopback_server(
        rows, bought_ids={"pg-alt-1"}, internal_key="pg-internal-key"
    )
    try:
        settings = Settings(
            _env_file=None,
            db_password="test-only",
            trust_gateway=True,
            internal_key="pg-internal-key",
            catalog_service_url=base_url,
            order_service_url=base_url,
        )
        app = create_app(settings)

        def sessions():
            with pg_repo.sessions() as db:
                yield db

        app.dependency_overrides[get_db] = sessions
        cid = context.combinationId
        path = f"/api/v1/combinations/{cid}"
        snapshot_path = f"/internal/v1/combinations/{cid}/snapshot"

        with TestClient(app) as client:
            # 1. CMB-013 ORD-I03 loopback over real PostgreSQL
            alt = client.get(
                f"{path}/items/item-rice/alternatives?sort=POPULAR",
                headers={"X-User-Id": "test-user"},
            )
            assert alt.status_code == 200, alt.text
            candidates = alt.json()["data"]["candidates"]
            assert [c["productId"] for c in candidates] == ["pg-alt-1", "pg-alt-2"]
            assert [c["purchasedBefore"] for c in candidates] == [True, False]

            # 2. Concurrent CMB-012 title renames at v1 -> exactly one 200 and one 409
            barrier = Barrier(2, timeout=10)

            def concurrent_rename(title: str):
                barrier.wait()
                return client.patch(
                    path,
                    headers={"X-User-Id": "test-user", "If-Match": "1"},
                    json={"title": title},
                )

            with ThreadPoolExecutor(max_workers=2) as pool:
                responses = list(pool.map(concurrent_rename, ["동시 이름 A", "동시 이름 B"]))
            assert sorted(r.status_code for r in responses) == [200, 409]
            winning_title = next(r.json()["data"]["title"] for r in responses if r.status_code == 200)
            conflict = next(r for r in responses if r.status_code == 409)
            assert conflict.json()["error"]["code"] == "VERSION_CONFLICT"

            # 3. CMB-011 detail & CMB-I01 snapshot immediately match winning title at v2
            detail_v2 = client.get(path, headers={"X-User-Id": "test-user"})
            assert detail_v2.status_code == 200, detail_v2.text
            assert detail_v2.json()["data"]["title"] == winning_title
            assert detail_v2.json()["data"]["version"] == 2

            snap_v2 = client.get(
                snapshot_path,
                params={"userId": "test-user"},
                headers={"X-Internal-Key": "pg-internal-key"},
            )
            assert snap_v2.status_code == 200, snap_v2.text
            assert snap_v2.json()["data"]["title"] == winning_title
            assert snap_v2.json()["data"]["version"] == 2

            # 4. CMB-018 save + idempotent replay, then post-save CMB-012 rename (v2 -> v3)
            save_key = str(uuid4())
            save_headers = {
                "X-User-Id": "test-user",
                "If-Match": "2",
                "Idempotency-Key": save_key,
            }
            saved = client.put(path + "/saved", headers=save_headers, json={"saved": True})
            replay = client.put(path + "/saved", headers=save_headers, json={"saved": True})
            assert saved.status_code == 200 and replay.json() == saved.json()

            post_save = client.patch(
                path,
                headers={"X-User-Id": "test-user", "If-Match": "2"},
                json={"title": "저장 후 PG 최종 이름"},
            )
            assert post_save.status_code == 200, post_save.text
            assert post_save.json()["data"]["version"] == 3

            snap_v3 = client.get(
                snapshot_path,
                params={"userId": "test-user"},
                headers={"X-Internal-Key": "pg-internal-key"},
            )
            assert snap_v3.status_code == 200
            assert snap_v3.json()["data"]["title"] == "저장 후 PG 최종 이름"
            assert snap_v3.json()["data"]["version"] == 3

        with pg_repo.sessions() as db:
            row = db.get(Combination, cid)
            assert row.version == 3
            assert row.context["title"] == "저장 후 PG 최종 이름"
            assert row.context["saved"] is True
            assert row.last_save_occurred_at is not None

            events = sorted(
                db.scalars(select(CombinationOutbox)).all(),
                key=lambda e: (e.aggregate_revision, 0 if e.payload["action"] == "DRAFT" else 1),
            )
            assert [
                (e.payload["action"], e.aggregate_revision, e.payload["title"]) for e in events
            ] == [
                ("DRAFT", 1, context.title),
                ("DRAFT", 2, winning_title),
                ("SAVE", 2, winning_title),
                ("DRAFT", 3, "저장 후 PG 최종 이름"),
            ]
        order_calls = [c for c in recorded if c["path"].endswith("/purchased-products/check")]
        assert len(order_calls) == 1
        assert order_calls[0]["body"] == {"productIds": ["pg-alt-1", "pg-alt-2"]}
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


def card_image_requests(pg_repo, subjects, limit_used):
    """One request for each subject, at the same time, with Cloudflare down. Returns the calls."""
    engine, calls, start = pg_repo.sessions.kw["bind"], [], Barrier(len(subjects))
    with pg_repo.sessions.begin() as db:
        db.add(ImageUsage(server="gpu", day=datetime.now(KST).date().isoformat(), used=limit_used))

    def answer(request):
        gpu = request.url.host == "gpu.test"
        calls.append("gpu" if gpu else "cloudflare")
        sleep(0.2)
        image = base64.b64encode(b"\x89PNG\r\n\x1a\n").decode()
        return httpx.Response(200 if gpu else 429, json={"data": [{"b64_json": image}]})

    images = CardImages(
        image_settings(), http=httpx.Client(transport=httpx.MockTransport(answer)),
        storage=Storage(), openai=Writer(),
    )

    def request(n):
        start.wait(10)
        EventRuntime.make_images(engine, images, f"job-{n}", {f"card-{n}": subjects[n]})

    with ThreadPoolExecutor(len(subjects)) as pool:
        list(pool.map(request, range(len(subjects))))
    return calls


def test_two_requests_at_49_of_50_take_one_gpu_image(pg_repo):
    calls = card_image_requests(pg_repo, [SOUP, SOUP._replace(recipe_id="R2")], 49)
    assert sorted(calls) == ["cloudflare", "cloudflare", "gpu"]
    with pg_repo.sessions() as db:
        assert db.scalar(select(ImageUsage.used).where(ImageUsage.server == "gpu")) == 50
        assert db.scalar(select(func.count()).select_from(CardImage)) == 1
        assert db.scalar(select(func.count()).select_from(ImageClaim)) == 0


def test_requests_for_the_same_image_make_it_once(pg_repo):
    calls = card_image_requests(pg_repo, [SOUP] * 4, 0)
    assert sorted(calls) == ["cloudflare", "gpu"]
    with pg_repo.sessions() as db:
        assert db.scalar(select(func.count()).select_from(CardImage)) == 1
        assert db.scalar(select(func.count()).select_from(ImageClaim)) == 0


def test_a_late_image_is_not_saved_after_another_request_took_over(pg_repo, monkeypatch):
    """The first request is still uploading when its claim runs out and a second one takes it."""
    engine, uploading, second_done = pg_repo.sessions.kw["bind"], Event(), Event()
    monkeypatch.setattr("app.services.event_runtime.IMAGE_POLL_SECONDS", 0.05)
    answer = {"result": {"image": base64.b64encode(b"\x89PNG\r\n\x1a\n").decode()}}

    class SlowStorage(Storage):
        def put_object(self, **file):
            uploading.set()
            assert second_done.wait(20)
            super().put_object(**file)

    def images(storage):
        http = httpx.Client(transport=httpx.MockTransport(lambda _: httpx.Response(200, json=answer)))
        return CardImages(image_settings(), http=http, storage=storage, openai=Writer())

    slow, fast = SlowStorage(), Storage()
    with ThreadPoolExecutor(1) as pool:
        first = pool.submit(EventRuntime.make_images, engine, images(slow), "first", {"a": SOUP})
        assert uploading.wait(20)
        with pg_repo.sessions.begin() as db:
            db.execute(update(ImageClaim).values(expires_at=0))
        try:
            EventRuntime.make_images(engine, images(fast), "second", {"b": SOUP})
        finally:
            second_done.set()
        first.result(20)
    assert len(slow.files) == len(fast.files) == 1
    with pg_repo.sessions() as db:
        assert db.scalars(select(CardImage.s3_key)).all() == [fast.files[0]["Key"]]
        assert db.scalar(select(func.count()).select_from(ImageClaim)) == 0


def test_the_card_image_migration_completes_an_older_version(pg_repo):
    ddl = (Path(__file__).parents[1] / "migrations/012_card_image.sql").read_text(encoding="utf-8")
    with pg_repo.sessions.begin() as db:
        schema = db.scalar(text("SELECT current_schema()"))
        db.add(CardImage(
            id="kept", recipe_id="R1", scene="S", theme="T", s3_key="k", status="APPROVED",
            provider="gpu", prompt="p", created_at=1.0,
        ))
        db.flush()
        db.execute(text("DROP TABLE ai_card_image_claim, ai_image_usage"))
    with pg_repo.sessions.kw["bind"].begin() as db:
        db.exec_driver_sql(ddl.replace("combination.", f"{schema}."))
    with pg_repo.sessions() as db:
        assert db.scalars(select(CardImage.id)).all() == ["kept"]
        assert db.scalar(select(func.count()).select_from(ImageClaim)) == 0
        assert db.scalar(select(func.count()).select_from(ImageUsage)) == 0


def test_postgres_voice_transcription_openai_and_local_to_shopping_request(pg_repo, monkeypatch):
    """Real PG18 check: /transcriptions persists nothing; its output persists cleanly via CMB-001."""
    import json
    from types import SimpleNamespace

    from app.services import stt_postprocess, stt_service
    from app.services.stt_service import WhisperSTTService
    from tests.test_voice_api import _make_fake_openai_pair, wav

    settings = Settings(
        _env_file=None,
        db_password="test",
        trust_gateway=True,
        llm_mode="mock",
        stt_enabled=True,
        stt_backend="openai",
        openai_api_key="sk-test-pg-mock-key",
        stt_postprocess_enabled=True,
    )
    app = create_app(settings)
    app.state.generation_repository = pg_repo

    def sessions():
        with pg_repo.sessions() as db:
            yield db

    app.dependency_overrides[get_db] = sessions

    post_json = json.dumps(
        {
            "corrected_text": "집들이 4명 5만원이고 땅콩 알레르기 있어",
            "changes": [
                {"source": "알레르지", "target": "알레르기", "reason": "STT 발음 오인식"}
            ],
            "needs_retry": False,
        },
        ensure_ascii=False,
    )
    fake_stt, fake_chat, stt_calls, chat_calls = _make_fake_openai_pair(
        "집들이 네 명 오만 원이고 땅콩 알레르지 있어", post_json
    )
    monkeypatch.setattr(stt_service, "AsyncOpenAI", fake_stt)
    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", fake_chat)

    with TestClient(app, headers={"X-User-Id": "voice-pg-user"}) as client:
        # 0. LLM_MODE=mock blocks external OpenAI STT even when OPENAI_API_KEY is populated.
        mock_blocked = client.post(
            "/api/v1/ai-shopping/transcriptions",
            files={"file": ("speech.wav", wav(), "audio/wav")},
        )
        assert mock_blocked.status_code == 503
        assert mock_blocked.json()["error"]["code"] == "SERVICE_UNAVAILABLE"
        assert len(stt_calls) == 0 and len(chat_calls) == 0

        # 1. OpenAI production default path (LLM_MODE=live): gpt-4o-mini-transcribe + gpt-5.4-mini postprocess
        app.state.settings.llm_mode = "live"
        voice_res = client.post(
            "/api/v1/ai-shopping/transcriptions",
            files={"file": ("speech.wav", wav(), "audio/wav")},
        )
        assert voice_res.status_code == 200, voice_res.text
        voice_data = voice_res.json()["data"]
        assert voice_data == {
            "inputType": "VOICE",
            "utterance": "집들이 4명 5만원이고 땅콩 알레르기 있어",
        }
        assert len(stt_calls) == 1 and stt_calls[0]["model"] == "gpt-4o-mini-transcribe"
        assert len(chat_calls) == 1 and chat_calls[0]["model"] == "gpt-5.4-mini"

        # Privacy contract: /transcriptions must not persist any DB rows.
        with pg_repo.sessions() as db:
            assert db.query(Shopping).count() == 0
            assert db.query(AiCallLog).count() == 0

        # 2. Downstream CMB-001 request persists postprocessed utterance & extracted conditions in PG18.
        app.state.settings.llm_mode = "mock"
        req_res = client.post(
            "/api/v1/ai-shopping/requests",
            json={**voice_data, "cookMode": "COOK"},
        )
        assert req_res.status_code == 201, req_res.text
        req_data = req_res.json()["data"]
        assert req_data["utterance"] == "집들이 4명 5만원이고 땅콩 알레르기 있어"
        assert req_data["conditions"]["situation"] == "집들이"
        assert req_data["conditions"]["headcount"] == 4
        assert req_data["conditions"]["budget"]["amountKrw"] == 50000
        assert req_data["conditions"]["allergens"] == ["땅콩"]
        assert req_data["missingFields"] == []

        fetched = client.get(f"/api/v1/ai-shopping/requests/{req_data['requestId']}")
        assert fetched.status_code == 200
        assert fetched.json()["data"]["utterance"] == voice_data["utterance"]

        # 3. Explicit local Whisper baseline path (origin/develop identical signature)
        app.state.settings.stt_backend = "local"
        app.state.settings.stt_postprocess_enabled = False

        def local_transcribe(samples, language, vad_filter):
            assert language == "ko" and vad_filter is True
            return [SimpleNamespace(text="캠핑 3명 3만원")], None

        monkeypatch.setattr(
            WhisperSTTService,
            "_load_model",
            lambda self: SimpleNamespace(transcribe=local_transcribe),
        )
        local_voice = client.post(
            "/api/v1/ai-shopping/transcriptions",
            files={"file": ("baseline.wav", wav(), "audio/wav")},
        )
        assert local_voice.status_code == 200, local_voice.text
        local_data = local_voice.json()["data"]
        assert local_data == {"inputType": "VOICE", "utterance": "캠핑 3명 3만원"}

        local_req = client.post("/api/v1/ai-shopping/requests", json=local_data)
        assert local_req.status_code == 201, local_req.text
        assert local_req.json()["data"]["conditions"]["headcount"] == 3

    with pg_repo.sessions() as db:
        rows = db.scalars(select(Shopping)).all()
        assert len(rows) == 2
        assert {row.payload["utterance"] for row in rows} == {
            "집들이 4명 5만원이고 땅콩 알레르기 있어",
            "캠핑 3명 3만원",
        }
