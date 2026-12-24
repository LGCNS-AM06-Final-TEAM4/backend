"""Functional transaction tests. SQLite cases do NOT certify PostgreSQL race behavior."""

import asyncio
import json
import re
from copy import deepcopy
from pathlib import Path
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, event, func, select
from sqlalchemy.orm import sessionmaker
from sqlalchemy.pool import StaticPool

from app.api.common import command
from app.api.generation_jobs import authenticated_owner
from app.core.config import Settings
from app.core.database import Base
from app.main import create_app
from app.models.combination import Combination
from app.models.generation_job import CalculatedCombination, DraftOutbox, GenerationJob
from app.services.combination_catalog import SampleCandidateProvider
from app.services.job_contracts import JobError, validate_snapshot
from app.services.job_outbox import publish_one
from app.services.job_repository import JobRepository
from app.services.job_worker import run_one

FIXTURE = Path(__file__).parent / "fixtures/combination/sample.json"


def sample_snapshot():
    fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))
    calculation = fixture["calculationInput"]
    return {
        "ownerId": "test-user",
        "requestId": calculation["requestId"],
        "eventCardId": calculation["eventCardId"],
        "confirmed": True,
        "conditionRevision": 1,
        "cardConditionRevision": 1,
        "expiresAt": 4102444800,
        "calculationInput": calculation,
        "eventContext": {
            "title": "Synthetic recipe card",
            "situationKey": "HOME_MEAL",
            "mode": "COOK",
            "imageUrl": None,
            "lineRoles": {row["lineId"]: "MAIN" for row in calculation["recipe"]["ingredients"]},
        },
    }


@pytest.fixture
def repo():
    engine = create_engine(
        "sqlite://", connect_args={"check_same_thread": False}, poolclass=StaticPool
    )
    Base.metadata.create_all(engine)
    repository = JobRepository(
        sessionmaker(bind=engine, expire_on_commit=False), clock=lambda: 1000
    )
    yield repository
    engine.dispose()


def body_for(snapshot):
    return {key: snapshot[key] for key in ("requestId", "eventCardId")}


def accept_sample(repo, key=None, snapshot=None, owner="test-user"):
    snapshot = snapshot or sample_snapshot()
    return repo.accept(owner, key or str(uuid4()), body_for(snapshot), snapshot)


def provider():
    return SampleCandidateProvider(
        json.loads(FIXTURE.read_text(encoding="utf-8"))["catalogResponses"]
    )


def counts(repo):
    with repo.sessions() as db:
        return tuple(
            db.scalar(select(func.count()).select_from(model))
            for model in (GenerationJob, CalculatedCombination, DraftOutbox)
        )


def test_accept_calculate_save_and_status(repo):
    job = accept_sample(repo)
    assert job["status"] == "RUNNING"
    assert asyncio.run(run_one(repo, provider()))
    status = repo.status("test-user", job["jobId"])
    assert status["status"] == "SUCCEEDED" and status["resultId"] != job["jobId"]
    with repo.sessions() as db:
        result = db.get(CalculatedCombination, status["resultId"])
        assert result.calculation["totalAmount"] == 7500
        assert result.calculation["allergyAssessment"] == "NOT_PERFORMED"
        payload = db.scalar(select(DraftOutbox)).payload
        assert payload["combinationId"] == status["resultId"]
        assert re.fullmatch(
            r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z",
            payload["occurredAt"],
        )
        assert payload["action"] == "DRAFT" and payload["servings"] == 3
        assert payload["items"][0]["productId"] == "0001002"
        assert payload["items"][0]["skuId"] is None
        detail_row = db.get(Combination, status["resultId"])
        assert detail_row is not None
        assert detail_row.owner == "test-user"
        assert detail_row.version == 1
        assert detail_row.context["combinationId"] == status["resultId"]
        assert detail_row.context["sliderLevel"] == 0
    assert not asyncio.run(run_one(repo, provider()))
    assert counts(repo) == (1, 1, 1)


def test_replay_before_source_resolution_and_conflict(repo):
    key = str(uuid4())
    original = accept_sample(repo, key)
    snapshot = sample_snapshot()
    assert repo.existing("test-user", key, body_for(snapshot))["jobId"] == original["jobId"]
    changed = body_for(snapshot) | {"eventCardId": "other-card"}
    with pytest.raises(JobError) as error:
        repo.existing("test-user", key, changed)
    assert error.value.code == "COMMAND_PAYLOAD_MISMATCH"
    assert counts(repo) == (1, 0, 0)


def test_key_is_scoped_to_user_and_private_status(repo):
    key = str(uuid4())
    first = accept_sample(repo, key)
    other = accept_sample(repo, key, owner="other-user")
    assert first["jobId"] != other["jobId"]
    for job_id in (first["jobId"], "missing"):
        with pytest.raises(JobError, match="JOB_NOT_FOUND"):
            repo.status("stranger", job_id)


@pytest.mark.parametrize(
    "change,code",
    [
        ({"ownerId": "other"}, "EVENT_CARD_NOT_FOUND"),
        ({"confirmed": False}, "CONDITIONS_NOT_CONFIRMED"),
        ({"cardConditionRevision": 2}, "CONDITIONS_NOT_CONFIRMED"),
        ({"expiresAt": 0}, "EVENT_CARD_NOT_FOUND"),
    ],
)
def test_input_linkage(change, code):
    original = sample_snapshot()
    with pytest.raises(JobError, match=code):
        validate_snapshot(original | change, "test-user", body_for(original), 1000)


def test_snapshot_is_json_copy_and_execution_ignores_later_changes(repo):
    original = sample_snapshot()
    frozen = validate_snapshot(original, "test-user", body_for(original), 1000)
    job = accept_sample(repo, snapshot=frozen)
    original["conditionRevision"] = 99
    original["calculationInput"]["headcount"] = 20
    assert asyncio.run(run_one(repo, provider()))
    with repo.sessions() as db:
        row = db.get(GenerationJob, job["jobId"])
        assert row.condition_revision == 1
        assert row.snapshot["calculationInput"]["headcount"] == 3


@pytest.mark.parametrize(
    "mode,code",
    [
        ("empty", "COMBINATION_INCOMPLETE"),
        ("notready", "CATALOG_DATA_NOT_READY"),
        ("allpantry", "COMBINATION_EMPTY"),
    ],
)
def test_failed_calculations_do_not_save_results(repo, mode, code):
    snapshot = sample_snapshot()
    candidates = provider()
    if mode == "empty":
        for response in candidates.responses.values():
            response["body"]["data"]["items"] = []
    elif mode == "notready":
        candidates.responses.clear()
    else:
        lines = snapshot["calculationInput"]["recipe"]["ingredients"]
        for line in lines:
            line["pantryEligible"] = True
        snapshot["calculationInput"]["pantrySemanticIds"] = [line["semanticId"] for line in lines]
    job = accept_sample(repo, snapshot=snapshot)
    asyncio.run(run_one(repo, candidates))
    status = repo.status("test-user", job["jobId"])
    assert (
        status["status"] == "FAILED" and status["errorCode"] == code and status["resultId"] is None
    )
    assert counts(repo) == (1, 0, 0)


@pytest.mark.parametrize("model", [CalculatedCombination, DraftOutbox])
def test_storage_failure_rolls_back_success(repo, model):
    job = accept_sample(repo)

    def fail(*args):
        raise RuntimeError("injected insert failure")

    event.listen(model, "before_insert", fail)
    try:
        asyncio.run(run_one(repo, provider()))
    finally:
        event.remove(model, "before_insert", fail)
    assert repo.status("test-user", job["jobId"])["status"] == "FAILED"
    assert counts(repo) == (1, 0, 0)


def test_crash_recovery_and_fencing(repo):
    accept_sample(repo)
    first = repo.claim()
    assert repo.claim() is None
    repo.clock = lambda: 1061
    second = repo.claim()
    assert first.job_id == second.job_id and first.token != second.token
    assert not repo.fail(first, "STALE")
    assert repo.fail(second, "EXPECTED")


def test_retry_exhaustion(repo):
    job = accept_sample(repo)
    for now in (1000, 1061, 1122):
        repo.clock = lambda now=now: now
        assert repo.claim() is not None
    repo.clock = lambda: 1183
    assert repo.claim() is None
    assert repo.status("test-user", job["jobId"])["errorCode"] == "EXECUTION_RETRY_EXHAUSTED"


def test_shared_status_supports_event_card_job_without_combination_result(repo):
    with repo.sessions.begin() as db:
        db.add(
            GenerationJob(
                id="card-job",
                owner_id="test-user",
                kind="EVENT_CARDS",
                command_key=str(uuid4()),
                body={},
                request_id="request-id",
                event_card_id=None,
                condition_revision=1,
                snapshot={},
                status="SUCCEEDED",
                stage="SETTING_CARDS",
                result_id=None,
                attempts=1,
                created_at=1000,
            )
        )
    status = repo.status("test-user", "card-job")
    assert status["type"] == "EVENT_CARDS" and status["resultId"] is None
    assert repo.claim() is None  # combination workers must not claim event-card jobs


def test_outbox_replays_same_event_after_delivery_failure(repo):
    accept_sample(repo)
    asyncio.run(run_one(repo, provider()))
    sent = []

    class Streams:
        def xadd(self, stream, envelope):
            sent.append(deepcopy(envelope))
            if len(sent) == 1:
                raise ConnectionError("delivery ack lost")

    streams = Streams()
    with pytest.raises(ConnectionError):
        publish_one(repo.sessions, streams, "agreed-stream", "CombinationSaveRequested")
    assert publish_one(repo.sessions, streams, "agreed-stream", "CombinationSaveRequested")
    assert sent[0] == sent[1]
    assert not publish_one(repo.sessions, streams, "agreed-stream", "CombinationSaveRequested")
    assert counts(repo) == (1, 1, 1)


def test_api_202_replay_status_and_private_query(repo):
    app = create_app(Settings(_env_file=None, db_password="test-only"))
    app.state.generation_repository = repo

    class Source:
        calls = 0

        def resolve(self, owner, request, card):
            self.calls += 1
            return sample_snapshot()

    source = Source()
    app.state.generation_snapshots = source
    app.dependency_overrides[authenticated_owner] = lambda: "test-user"
    key = str(uuid4())
    app.dependency_overrides[command] = lambda: key
    with TestClient(app) as client:
        body = body_for(sample_snapshot())
        accepted = client.post("/api/v1/combinations", json=body)
        assert accepted.status_code == 202
        job_id = accepted.json()["data"]["jobId"]
        assert client.post("/api/v1/combinations", json=body).json()["data"]["jobId"] == job_id
        assert source.calls == 1
        asyncio.run(run_one(repo, provider()))
        status = client.get("/api/v1/ai-shopping/jobs/" + job_id)
        assert status.json()["data"]["status"] == "SUCCEEDED"
        assert (
            client.post("/api/v1/combinations", json=body | {"eventCardId": "other"}).status_code
            == 422
        )
        for invalid in ({}, body | {"userId": "spoofed"}, body | {"requestId": " padded "}):
            assert client.post("/api/v1/combinations", json=invalid).status_code == 400
        app.dependency_overrides[authenticated_owner] = lambda: "stranger"
        assert client.get("/api/v1/ai-shopping/jobs/" + job_id).status_code == 404


def test_failed_job_replay_returns_same_terminal_job(repo):
    key = str(uuid4())
    job = accept_sample(repo, key)
    asyncio.run(run_one(repo, SampleCandidateProvider({})))
    replay = repo.existing("test-user", key, body_for(sample_snapshot()))
    assert replay["jobId"] == job["jobId"] and replay["status"] == "FAILED"
    assert counts(repo) == (1, 0, 0)


def test_unavailable_card_provider_does_not_accept_job(repo):
    app = create_app(Settings(_env_file=None, db_password="test-only"))
    app.state.generation_repository = repo
    app.dependency_overrides[authenticated_owner] = lambda: "test-user"
    app.dependency_overrides[command] = lambda: str(uuid4())
    with TestClient(app) as client:
        response = client.post("/api/v1/combinations", json=body_for(sample_snapshot()))
        assert response.status_code == 503
        assert response.json()["error"]["code"] == "GENERATION_INPUT_NOT_READY"
    assert counts(repo) == (0, 0, 0)


def test_production_does_not_accept_untrusted_headers_without_common_api():
    import importlib.util

    if importlib.util.find_spec("app.api.common") is not None:
        pytest.skip("common authentication integrated; covered by common API tests")
    app = create_app(Settings(_env_file=None, db_password="test-only"))
    with TestClient(app) as client:
        response = client.post(
            "/api/v1/combinations",
            json=body_for(sample_snapshot()),
            headers={"X-User-Id": "test-user", "Idempotency-Key": str(uuid4())},
        )
        assert response.status_code == 503
        assert response.json()["error"]["code"] == "COMMON_API_NOT_READY"
