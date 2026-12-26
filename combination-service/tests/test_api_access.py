"""Who may call each API. Routes come from the app, so a new one fails until it is listed here."""

import asyncio
import re
from uuid import uuid4

import pytest
from fastapi.routing import iter_route_contexts
from fastapi.testclient import TestClient
from sqlalchemy import func, select

from app.core.config import Settings
from app.main import create_app
from app.models.combination import Combination, CombinationOutbox
from app.models.generation_job import GenerationJob
from app.models.shopping import Shopping
from app.services.generation_samples import create_candidates
from app.services.job_worker import run_one
from tests.test_generation_input import accept, cards_for, flow  # noqa: F401

REQUEST = "/api/v1/ai-shopping/requests/{requestId}"
JOB = "/api/v1/ai-shopping/jobs/"
COMBINATION = "/api/v1/combinations/"
ITEMS = "/api/v1/combinations/{combinationId}"

PUBLIC = {("GET", "/health"), ("GET", "/actuator/health"), ("GET", COMBINATION + "health")}
# Left out of the API document, but still open without a login.
UNLISTED = {
    ("GET", path)
    for path in (
        "/actuator/health/readiness", "/metrics",
        "/docs", "/docs/oauth2-redirect", "/openapi.json", "/redoc",
    )
}
INTERNAL = {
    ("POST", "/internal/v1/combinations"),
    ("GET", "/internal/v1/combinations/{combinationId}/snapshot"),
}
# Creates something new for the caller, so there is no other owner to protect.
OWN_ONLY = {
    ("POST", "/api/v1/ai-shopping/requests"),
    ("POST", "/api/v1/ai-shopping/transcriptions"),
}
FORBIDDEN = (403, "FORBIDDEN")
# (method, path) -> (valid body, answer to another user).
# Jobs and the card used for generation do not reveal that they exist (docs/generation-jobs.md).
OWNED = {
    ("GET", REQUEST): (None, FORBIDDEN),
    ("PATCH", REQUEST + "/conditions"): ({"headcount": 2}, FORBIDDEN),
    ("POST", REQUEST + "/event-cards"): (None, FORBIDDEN),
    ("GET", REQUEST + "/event-cards"): (None, FORBIDDEN),
    ("POST", "/api/v1/combinations"): (
        {"requestId": "{requestId}", "eventCardId": "{cardId}"},
        (404, "EVENT_CARD_NOT_FOUND"),
    ),
    ("GET", JOB + "{job_id}"): (None, (404, "JOB_NOT_FOUND")),
    ("DELETE", JOB + "{jobId}"): (None, (404, "JOB_NOT_FOUND")),
    ("GET", COMBINATION + "{combination_id}"): (None, FORBIDDEN),
    ("PATCH", COMBINATION + "{combination_id}"): ({"title": "변경"}, FORBIDDEN),
    ("GET", ITEMS + "/items/{itemId}/alternatives"): (None, FORBIDDEN),
    ("GET", ITEMS + "/addable-products"): (None, FORBIDDEN),
    ("PUT", ITEMS + "/items/{itemId}/product"): ({"productId": "other"}, FORBIDDEN),
    ("POST", ITEMS + "/items"): ({"productId": "other", "section": "SIDE"}, FORBIDDEN),
    ("PATCH", ITEMS + "/items/{itemId}"): ({"excluded": True}, FORBIDDEN),
    ("PUT", ITEMS + "/saved"): ({"saved": True}, FORBIDDEN),
}


def app_for(**changes):
    return create_app(Settings(
        _env_file=None, db_password="test",
        **{"trust_gateway": True, "internal_key": "internal-test", **changes},
    ))


def filled(value, ids):
    if isinstance(value, dict):
        return {key: filled(item, ids) for key, item in value.items()}
    if not isinstance(value, str):
        return value
    return re.sub(r"\{(\w+)\}", lambda match: ids.get(match[1], str(uuid4())), value)


def test_every_api_is_classified():
    # Read the routes, not the API document: a route can be hidden from the document.
    found = {
        (method, route.path)
        for route in iter_route_contexts(app_for().routes)
        for method in route.methods - {"HEAD"}
    }
    assert found == PUBLIC | UNLISTED | INTERNAL | OWN_ONLY | set(OWNED)


@pytest.mark.parametrize("method,path", sorted(OWN_ONLY | set(OWNED)))
def test_login_is_checked_before_anything_else(method, path):
    # No database is configured: reaching it would answer 503 instead of 401.
    for changes, headers in [
        ({}, {}),
        ({}, {"X-User-Id": "bad,user"}),
        ({}, [("X-User-Id", "user-a"), ("X-User-Id", "user-b")]),
        ({"trust_gateway": False}, {"X-User-Id": "user-a"}),
    ]:
        with TestClient(app_for(**changes)) as client:
            response = client.request(method, filled(path, {}), headers=headers)
        assert response.status_code == 401, (changes, headers, response.text)
        assert response.json()["error"]["code"] == "UNAUTHORIZED"


@pytest.mark.parametrize("method,path", sorted(INTERNAL))
def test_internal_api_needs_the_shared_key(method, path):
    user = {"X-User-Id": "user-a"}
    for configured, headers in [
        ("internal-test", user),
        ("internal-test", {**user, "X-Internal-Key": "wrong"}),
        ("", {**user, "X-Internal-Key": ""}),
        ("replace-with-key", {**user, "X-Internal-Key": "replace-with-key"}),
    ]:
        with TestClient(app_for(internal_key=configured)) as client:
            response = client.request(method, filled(path, {}), headers=headers)
        assert response.status_code == 401, (configured, response.text)


def test_other_users_cannot_read_or_change_anything(flow):  # noqa: F811
    client, sessions, repo = flow
    client.app.state.settings.internal_key = "internal-test"
    path, cards = cards_for(client, "집들이 4명")
    accepted = accept(client, path, cards["DEFAULT"])
    job_id = accepted.json()["data"]["jobId"]
    assert asyncio.run(run_one(repo, create_candidates(client.app.state.settings)))
    combination_id = client.get(JOB + job_id).json()["data"]["resultId"]
    detail = client.get(COMBINATION + combination_id).json()
    ids = {
        "requestId": path.rsplit("/", 1)[1], "cardId": cards["DEFAULT"],
        "job_id": job_id, "jobId": job_id,
        "combination_id": combination_id, "combinationId": combination_id,
        "itemId": detail["data"]["mainItems"][0]["itemId"],
    }

    def stored():
        with sessions() as db:
            return [
                client.get(url).json() for url in (path, JOB + job_id, COMBINATION + combination_id)
            ] + [
                db.scalar(select(func.count()).select_from(table))
                for table in (Shopping, GenerationJob, Combination, CombinationOutbox)
            ]

    before = stored()
    for (method, template), (body, expected) in OWNED.items():
        url = filled(template, ids) + ("?keyword=우유" if template.endswith("addable-products") else "")
        response = client.request(method, url, json=filled(body, ids), headers={
            "X-User-Id": "user-b", "If-Match": "1", "Idempotency-Key": str(uuid4()),
        })
        answer = (response.status_code, response.json()["error"]["code"])
        assert answer == expected, (method, template)
        assert combination_id not in response.text
    snapshot = client.get(
        f"/internal/v1/combinations/{combination_id}/snapshot", params={"userId": "user-b"},
        headers={"X-Internal-Key": "internal-test"},
    )
    assert snapshot.status_code == 403
    assert stored() == before
