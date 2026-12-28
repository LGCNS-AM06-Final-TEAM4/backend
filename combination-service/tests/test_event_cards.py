from dataclasses import replace
from uuid import UUID, uuid4

import pytest

from app.api.common import Problem
from app.api.event_cards import chips, selected_card
from app.services.card_jobs import TYPES, Card, Job
from tests.test_confirmation import create


class Store:
    def __init__(self):
        self.rows = {}

    def start_cards(self, db, snapshot, key):
        job_id = uuid4()
        self.rows[job_id] = Job(job_id, snapshot, "RUNNING")
        return job_id

    def read(self, db, job_id):
        return self.rows.get(job_id)


def key():
    return {"Idempotency-Key": str(uuid4())}


@pytest.fixture
def cards_api(shopping):
    client, sessions = shopping
    store = client.app.state.shopping_jobs = Store()
    path = create(client, "집들이 4명")
    assert client.patch(path + "/conditions", json={"confirm": True}).status_code == 200
    return client, sessions, store, path + "/event-cards"


def test_accept(cards_api):
    c, _, store, path = cards_api
    h = key()
    assert c.post(path).status_code == 400
    assert c.post(path, headers={"Idempotency-Key": "bad"}).status_code == 400
    other = {"X-User-Id": "other"}
    assert c.post(path, headers={**h, **other}).status_code == 403
    assert c.get(path, headers=other).status_code == 403
    assert c.get(path).json()["error"]["code"] == "EVENT_CARDS_NOT_READY"
    response = c.post(path, headers=h)
    assert response.status_code == 202
    data = response.json()["data"]
    job = store.rows[UUID(data["jobId"])]
    assert job.status == data["status"] == "RUNNING"
    assert job.kind == "EVENT_CARDS"
    assert job.snapshot.owner == "user-a" and job.snapshot.revision == 2
    assert c.post(path, headers=h).json() == response.json()
    assert c.post(path, headers=key()).json()["error"]["code"] == "JOB_ALREADY_RUNNING"
    assert len(store.rows) == 1 and c.get(path).status_code == 404
    store.rows[job.job_id] = replace(job, status="FAILED")
    assert c.post(path, headers=key()).status_code == 202


def test_no_provider(cards_api):
    c, _, _, path = cards_api
    del c.app.state.shopping_jobs
    assert c.post(path, headers=key()).status_code == 503


def test_selection(cards_api):
    c, sessions, store, path = cards_api
    h = key()
    jid = UUID(c.post(path, headers=h).json()["data"]["jobId"])
    job = store.rows[jid]
    rid = UUID(job.snapshot.request_id)
    cards = tuple(
        Card(
            eventCardId=str(uuid4()),
            type=t,
            title=t,
            description="설명",
            imageStatus=s,
            imageUrl="https://example.org/card.png" if s == "READY" else None,
        )
        for t, s in zip(TYPES, ("PENDING", "READY", "FAILED", "PENDING"))
    )
    store.rows[jid] = replace(job, status="SUCCEEDED", cards=(cards[0], cards[0]))
    assert c.get(path).status_code == 404
    # Conditions can leave fewer than four dishes.
    store.rows[jid] = replace(job, status="SUCCEEDED", cards=cards[1::-1])
    data = c.get(path).json()["data"]
    assert data["cards"] == [x.model_dump(mode="json") for x in cards[:2]]
    assert data["totalCount"] == 2
    # None fits: finished with nothing to choose, which is not the same as "not ready".
    store.rows[jid] = replace(job, status="SUCCEEDED", cards=())
    data = c.get(path).json()["data"]
    assert (data["totalCount"], data["cards"]) == (0, [])
    with sessions() as db, pytest.raises(Problem, match="EVENT_CARD_NOT_FOUND"):
        selected_card(db, store, "user-a", rid, cards[0].eventCardId)
    store.rows[jid] = replace(job, status="FAILED", cards=())
    assert c.get(path).status_code == 404
    store.rows[jid] = replace(job, status="SUCCEEDED", cards=cards[::-1])
    data = c.get(path).json()["data"]
    assert data["utterance"] == "집들이 4명"
    assert data["totalCount"] == 4
    assert data["conditionChips"] == [{"field": "headcount", "label": "4인분"}]
    assert data["cards"] == [card.model_dump(mode="json") for card in cards]
    assert chips({"date": "2026-12-05", "headcount": 4})[0]["label"] == "12/5 토"
    with sessions() as db:
        assert selected_card(db, store, "user-a", rid, cards[0].eventCardId) == (
            cards[0],
            2,
            job.snapshot.conditions,
        )
        with pytest.raises(Problem, match="FORBIDDEN"):
            selected_card(db, store, "other", rid, cards[0].eventCardId)
    edit = path.rsplit("/", 1)[0] + "/conditions"
    assert c.patch(edit, json={"headcount": 3}).status_code == 200
    assert c.post(path, headers=key()).json()["error"]["code"] == "CONDITIONS_NOT_CONFIRMED"
    assert c.patch(edit, json={"confirm": True}, headers=key()).status_code == 200
    assert c.get(path).status_code == 404
    assert c.post(path, headers=h).status_code == 422
    assert job.snapshot.conditions["headcount"] == 4
    with sessions() as db, pytest.raises(Problem, match="EVENT_CARD_NOT_FOUND"):
        selected_card(db, store, "user-a", rid, cards[0].eventCardId)
