from concurrent.futures import ThreadPoolExecutor
from threading import Event
from uuid import UUID

import pytest

from app.api.event_cards import selected_card
from app.services import event_runtime
from app.services.card_jobs import TYPES
from app.services.event_runtime import CardRun
from tests.test_confirmation import create
from tests.test_event_cards import key


@pytest.fixture
def confirmed(shopping):
    c, sessions = shopping
    path = create(c, "집들이 4명")
    response = c.patch(
        path + "/conditions",
        json={
            "confirm": True,
            "date": "2027-08-09",
            "dishes": ["파스타"],
            "cookingTime": "WITHIN_30M",
        },
    )
    assert response.status_code == 200
    return c, sessions, path + "/event-cards"


def test_default_runtime(confirmed):
    c, sessions, path = confirmed
    c.app.state.engine = sessions.kw["bind"]
    h = key()
    result = c.post(path, headers=h)
    assert result.status_code == 202
    assert result.json()["data"]["status"] == "RUNNING"
    job_id = result.json()["data"]["jobId"]
    status_path = f"/api/v1/ai-shopping/jobs/{job_id}"
    status = c.get(status_path)
    assert status.status_code == 200
    assert status.json()["data"] == {
        "jobId": job_id,
        "type": "EVENT_CARDS",
        "status": "SUCCEEDED",
        "stage": "SETTING_CARDS",
        "requestId": path.split("/")[-2],
        "eventCardId": None,
        "resultId": None,
        "errorCode": None,
    }
    foreign = c.get(status_path, headers={"X-User-Id": "other"})
    missing = c.get("/api/v1/ai-shopping/jobs/missing")
    assert foreign.status_code == missing.status_code == 404
    assert foreign.json() == missing.json()
    assert c.post(path, headers=h).json() == result.json()
    data = c.get(path).json()["data"]
    assert [card["type"] for card in data["cards"]] == list(TYPES)
    assert "여름" in data["cards"][1]["title"]
    assert "파스타" in data["cards"][2]["title"]
    assert "30분" in data["cards"][2]["description"]
    assert len({card["eventCardId"] for card in data["cards"]}) == 4
    assert c.get(path, headers={"X-User-Id": "other"}).status_code == 403
    with sessions() as db:
        run = db.get(CardRun, result.json()["data"]["jobId"])
        assert run.status == "SUCCEEDED"
        assert run.cards == data["cards"]
        card, revision, conditions = selected_card(
            db,
            c.app.state.shopping_jobs,
            "user-a",
            UUID(run.request_id),
            run.cards[0]["eventCardId"],
        )
        assert revision == run.snapshot["revision"] and conditions["headcount"] == 4
        assert card.type == TYPES[0]


def test_failure_retry(confirmed, monkeypatch):
    c, sessions, path = confirmed
    c.app.state.engine = sessions.kw["bind"]

    def fail(snapshot):
        raise ValueError("generation")

    with monkeypatch.context() as patch:
        patch.setattr(event_runtime, "generate_cards", fail)
        job_id = c.post(path, headers=key()).json()["data"]["jobId"]
    with sessions() as db:
        assert db.get(CardRun, job_id).status == "FAILED"
    response = c.get(f"/api/v1/ai-shopping/jobs/{job_id}")
    assert response.status_code == 200
    assert response.json()["data"]["status"] == "FAILED"
    assert response.json()["data"]["errorCode"] == "EVENT_CARD_GENERATION_FAILED"
    assert c.get(path).status_code == 404
    assert c.post(path, headers=key()).status_code == 202
    assert c.get(path).status_code == 200


@pytest.fixture
def running(confirmed, monkeypatch):
    c, sessions, path = confirmed
    entered, release = Event(), Event()
    original = event_runtime.generate_cards

    def pause(snapshot):
        entered.set()
        assert release.wait(10)
        return original(snapshot)

    monkeypatch.setattr(event_runtime, "generate_cards", pause)
    with ThreadPoolExecutor(max_workers=1) as pool:
        request = pool.submit(c.post, path, headers=key())
        try:
            assert entered.wait(5)
            with sessions() as db:
                job_id = db.query(CardRun).one().id
            yield c, sessions, path, job_id, release, request
        finally:
            release.set()


def test_reconfirmed_while_running(running):
    c, sessions, path, job_id, release, request = running
    c.app.state.engine = sessions.kw["bind"]
    status = c.get(f"/api/v1/ai-shopping/jobs/{job_id}")
    assert status.status_code == 200
    assert status.json()["data"]["status"] == "RUNNING"
    assert c.post(path, headers=key()).json()["error"]["code"] == "JOB_ALREADY_RUNNING"
    assert (
        c.patch(
            path.rsplit("/", 1)[0] + "/conditions",
            headers=key(),
            json={"confirm": True, "headcount": 3},
        ).status_code
        == 200
    )
    release.set()
    assert request.result().status_code == 202
    assert c.get(path).status_code == 404
    with sessions() as db:
        run = db.get(CardRun, job_id)
        assert run.status == "FAILED" and not run.cards
