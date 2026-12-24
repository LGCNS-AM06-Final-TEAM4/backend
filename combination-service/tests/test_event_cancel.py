from app.services.event_runtime import CardRun
from tests.test_event_runtime import confirmed, running  # noqa: F401

URL = "/api/v1/ai-shopping/jobs/"


def test_cancel_active_default_runtime(running):  # noqa: F811
    c, sessions, path, job_id, release, request = running
    url = URL + job_id
    assert c.delete(url, headers={"X-User-Id": "other"}).status_code == 403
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
