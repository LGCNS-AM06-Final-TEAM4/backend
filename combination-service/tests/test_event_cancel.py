from uuid import UUID

from app.api.event_cards import selected_card
from app.services.event_runtime import CardRun
from tests.test_event_cards import key
from tests.test_event_runtime import confirmed, running  # noqa: F401

URL = "/api/v1/ai-shopping/jobs/"


def test_cancel_active_default_runtime(running):  # noqa: F811
    c, sessions, path, job_id, release, request = running
    url = URL + job_id
    assert c.delete(url, headers={"X-User-Id": "other"}).status_code == 404
    response = c.delete(url)
    assert response.status_code == 204 and response.content == b""
    release.set()
    response = request.result()
    assert response.status_code == 202
    assert response.json()["data"]["jobId"] == job_id
    assert c.delete(url).status_code == 409
    assert c.get(path).status_code == 404
    with sessions() as db:
        run = db.get(CardRun, job_id)
        assert run.status == "CANCELED" and run.cards == []


def test_cancel_after_publication(running):  # noqa: F811
    c, _, path, job_id, release, request = running
    release.set()
    assert request.result().status_code == 202
    assert c.delete(URL + job_id).json()["error"]["code"] == "JOB_ALREADY_FINISHED"
    assert len(c.get(path).json()["data"]["cards"]) == 4


def test_cancel_regeneration_preserves_only_same_revision(confirmed, monkeypatch):  # noqa: F811
    client, sessions, path = confirmed
    assert client.post(path, headers=key()).status_code == 202
    original = client.get(path).json()["data"]["cards"]
    backend = client.app.state.shopping_jobs
    # Hold new runs until after DELETE so the late worker also exercises the real completion path.
    execute = backend.execute
    pending = []
    monkeypatch.setattr(backend, "execute", lambda *args: pending.append(args))

    def regenerate_and_cancel():
        accepted = client.post(path, headers=key())
        assert accepted.status_code == 202
        assert client.get(path).status_code == 404
        job_id = accepted.json()["data"]["jobId"]
        assert client.delete(URL + job_id).status_code == 204
        execute(*pending.pop())
        with sessions() as db:
            run = db.get(CardRun, job_id)
            assert run.status == "CANCELED" and not run.cards

    for _ in range(2):
        regenerate_and_cancel()
        assert client.get(path).json()["data"]["cards"] == original
    with sessions() as db:
        card_id = original[0]["eventCardId"]
        card, _, _ = selected_card(db, backend, "user-a", UUID(path.split("/")[-2]), card_id)
        assert card.eventCardId == card_id

    conditions = path.rsplit("/", 1)[0] + "/conditions"
    assert (
        client.patch(conditions, headers=key(), json={"confirm": True, "headcount": 3}).status_code
        == 200
    )
    regenerate_and_cancel()
    assert client.get(path).status_code == 404
