from concurrent.futures import ThreadPoolExecutor
from threading import Barrier, Event
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, event, text
from sqlalchemy.orm import sessionmaker

from app.api.common import Problem
from app.api.shopping import _local_locks
from app.core.config import Settings
from app.core.database import Base, get_db
from app.main import create_app
from app.models.shopping import Command, CommandClaim, Shopping
from app.services import household

URL = "/api/v1/ai-shopping/requests"


def create(c, text):
    return (
        URL
        + "/"
        + c.post(URL, json={"inputType": "TEXT", "utterance": text}).json()["data"]["requestId"]
    )


def test_ownership(shopping):
    c, _ = shopping
    path = create(c, "캠핑")
    assert c.get(path).json()["data"]["utterance"] == "캠핑"
    assert c.get(path, headers={"X-User-Id": "other"}).status_code == 403
    assert c.get(URL + "/" + str(uuid4())).status_code == 404
    assert c.patch(path + "/conditions", json={"utterance": "생일"}).status_code == 400
    assert c.patch(create(c, "두 명") + "/conditions", json={"confirm": True}).status_code == 409


def test_edit(shopping):
    c, _ = shopping
    path = create(c, "캠핑") + "/conditions"
    for count in [0, 21]:
        assert (
            c.patch(path, json={"headcount": count}).json()["error"]["code"]
            == "HEADCOUNT_OUT_OF_RANGE"
        )
    assert c.patch(path, json={"headcount": 20}).status_code == 200
    assert c.patch(path, json={"confirm": True}).status_code == 400
    h = {"Idempotency-Key": str(uuid4())}
    result = c.patch(path, json={"confirm": True}, headers=h).json()
    assert result["data"]["status"] == "CONFIRMED"
    assert c.patch(path, json={"confirm": True}, headers=h).json() == result
    assert c.patch(path, json={"headcount": 3, "confirm": True}, headers=h).status_code == 422
    assert c.patch(path, json={"dishes": ["피자"]}).json()["data"]["status"] == "EXTRACTED"


def test_pref(shopping, monkeypatch):
    c, _ = shopping
    calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 2))

    def ack(cfg, user, key, count, version):
        calls.append((count, version))
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", ack)
    path = create(c, "집들이 2명") + "/conditions"
    assert c.patch(path, json={"confirm": True}).status_code == 200
    assert not calls
    for save in (True, False):
        h = {"Idempotency-Key": str(uuid4())}
        for _ in range(2):
            assert (
                c.patch(
                    path, json={"saveHeadcountAsDefault": save, "confirm": True}, headers=h
                ).status_code
                == 200
            )
    assert calls == [(2, 2), (None, 3)]


def test_unconfigured_save(shopping):
    c, _ = shopping
    path = create(c, "집들이 2명")
    r = c.patch(
        path + "/conditions",
        json={"saveHeadcountAsDefault": True, "confirm": True},
        headers={"Idempotency-Key": str(uuid4())},
    )
    assert r.status_code == 503 and c.get(path).json()["data"]["status"] == "EXTRACTED"


@pytest.fixture
def threaded_shopping(tmp_path):
    engine = create_engine(
        f"sqlite:///{tmp_path / 'confirm_race.sqlite'}",
        connect_args={"check_same_thread": False, "timeout": 10},
    )
    with engine.begin() as conn:
        conn.execute(text("PRAGMA journal_mode=WAL"))
    Base.metadata.create_all(engine)
    sessions = sessionmaker(bind=engine, expire_on_commit=False)

    def db():
        with sessions() as session:
            yield session

    app = create_app(
        Settings(
            _env_file=None,
            db_password="test",
            trust_gateway=True,
            llm_mode="mock",
        )
    )
    app.dependency_overrides[get_db] = db
    with TestClient(app, headers={"X-User-Id": "user-a"}) as client:
        yield client, sessions
    engine.dispose()


def test_sqlite_race_local_edit_first_skips_preference(threaded_shopping, monkeypatch):
    client, sessions = threaded_shopping
    calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))
    monkeypatch.setattr(
        "app.services.household.update_default",
        lambda cfg, user, key, count, version: calls.append((key, count, version)) or version + 1,
    )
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

    event.listen(sessions, "after_flush", hold_a)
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
                fut_b.result(timeout=0.2)
            assert calls == []
            release_a.set()
            res_a = fut_a.result(10)
            res_b = fut_b.result(10)
    finally:
        a_flushed.set()
        release_a.set()
        event.remove(sessions, "after_flush", hold_a)

    assert res_a.status_code == 200
    assert res_a.json()["data"]["conditions"]["dishes"] == ["파스타"]
    assert res_b.status_code == 422
    assert res_b.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"
    assert calls == []
    with sessions() as db:
        row_b = db.get(Shopping, req_b)
        assert row_b.payload["status"] == "EXTRACTED"
        assert row_b.revision == 1
    assert not _local_locks


def test_sqlite_race_preference_first_blocks_local_edit(threaded_shopping, monkeypatch):
    client, sessions = threaded_shopping
    calls = []
    b_in_pref, release_b = Event(), Event()
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))

    def slow_update(cfg, user, key, count, version):
        calls.append((key, count, version))
        b_in_pref.set()
        assert release_b.wait(10)
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", slow_update)
    path_a = create(client, "집들이 2명")
    path_b = create(client, "생일 3명")
    req_a = path_a.rsplit("/", 1)[1]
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
                fut_a.result(timeout=0.2)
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
    assert calls == [(key, 3, 1)]
    with sessions() as db:
        row_a = db.get(Shopping, req_a)
        assert row_a.payload["conditions"]["dishes"] == []
        assert row_a.revision == 1
    assert not _local_locks


def test_sqlite_concurrent_same_request_calls_preference_once(threaded_shopping, monkeypatch):
    client, _ = threaded_shopping
    calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))
    monkeypatch.setattr(
        "app.services.household.update_default",
        lambda cfg, user, key, count, version: calls.append(count) or version + 1,
    )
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
    assert calls == [5]
    assert not _local_locks


def test_sqlite_preference_failure_allows_retry_with_same_key(threaded_shopping, monkeypatch):
    client, sessions = threaded_shopping
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", flaky_update)
    path = create(client, "집들이 2명")
    other_path = create(client, "생일 3명")
    req_id = path.rsplit("/", 1)[1]
    key = str(uuid4())
    body = {"headcount": 5, "confirm": True, "saveHeadcountAsDefault": True}

    first = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
    assert first.status_code == 503
    assert first.json()["error"]["code"] == "SAVE_RESULT_UNKNOWN"
    with sessions() as db:
        assert db.get(Command, ("user-a", key)) is None
        claim = db.get(CommandClaim, ("user-a", key))
        assert claim is not None
        assert claim.request_id == req_id
        assert claim.body == body
        assert claim.fingerprint["headcount"] == 5
        assert claim.fingerprint["version"] == 1
        assert claim.fingerprint["save_default"] is True
        assert claim.fingerprint["base_state_hash"]
        row = db.get(Shopping, req_id)
        assert row.payload["status"] == "EXTRACTED"
        assert row.payload["conditions"]["headcount"] == 2
        assert row.dirty_count is False

    # After response loss, another requestId or payload must be rejected without calling Preference.
    hijack_other_req = client.patch(
        other_path + "/conditions",
        json={"confirm": True, "saveHeadcountAsDefault": True},
        headers={"Idempotency-Key": key},
    )
    assert hijack_other_req.status_code == 422
    assert hijack_other_req.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"

    hijack_other_body = client.patch(
        path + "/conditions",
        json={"headcount": 6, "confirm": True, "saveHeadcountAsDefault": True},
        headers={"Idempotency-Key": key},
    )
    assert hijack_other_body.status_code == 422
    assert hijack_other_body.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"
    assert attempts == [(key, 5, 1)]

    second = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
    assert second.status_code == 200
    assert second.json()["data"]["status"] == "CONFIRMED"
    assert second.json()["data"]["conditions"]["headcount"] == 5
    assert second.json()["data"]["defaultHeadcount"] == 5
    with sessions() as db:
        assert db.get(CommandClaim, ("user-a", key)) is None
        assert db.get(Command, ("user-a", key)) is not None

    third = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
    assert third.status_code == 200
    assert third.json() == second.json()
    assert attempts == [(key, 5, 1), (key, 5, 1)]
    assert not _local_locks


def test_sqlite_preference_412_preserves_dirty_count_and_claim(threaded_shopping, monkeypatch):
    client, sessions = threaded_shopping
    cfg = client.app.state.settings
    cfg.internal_key = "test-internal"
    cfg.household_read_url = "https://pref/{userId}"
    cfg.household_write_url = "https://pref/{userId}/household-size"

    get_calls = []
    patch_calls = []

    def fake_get(url, headers, timeout):
        get_calls.append(url)
        # First read during create -> v1 (THREE_FOUR=3); refresh after 412 -> v2 (TWO=2).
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
        patch_calls.append((headers["Idempotency-Key"], headers["If-Preference-Profile-Version"], json))
        if headers["If-Preference-Profile-Version"] == "v1":
            return httpx.Response(412, request=httpx.Request("PATCH", url))
        return httpx.Response(
            204,
            headers={"Preference-Profile-Version": "v3"},
            request=httpx.Request("PATCH", url),
        )

    monkeypatch.setattr(household.httpx, "get", fake_get)
    monkeypatch.setattr(household.httpx, "patch", fake_patch)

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

    with sessions() as db:
        row_a = db.get(Shopping, req_a)
        assert row_a.payload["status"] == "EXTRACTED"
        assert row_a.payload["conditions"]["headcount"] == 3
        assert row_a.payload["defaultHeadcount"] == 2
        assert row_a.payload["_version"] == "v2"
        assert row_a.dirty_count is False
        assert db.get(Command, ("user-a", key)) is None
        claim = db.get(CommandClaim, ("user-a", key))
        assert claim is not None
        assert claim.request_id == req_a
        assert claim.fingerprint["headcount"] == 5
        assert claim.fingerprint["version"] == "v1"
        assert claim.fingerprint["conflicted"] is True
        assert claim.fingerprint["save_default"] is True
        assert claim.fingerprint["base_state_hash"]

    # Another request cannot hijack the key after 412/409 conflict.
    hijack = client.patch(
        path_b + "/conditions",
        json={"confirm": True, "saveHeadcountAsDefault": True},
        headers={"Idempotency-Key": key},
    )
    assert hijack.status_code == 422
    assert hijack.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"
    assert len(patch_calls) == 1

    # Retrying the conflicted key must keep returning 409 without calling Preference again.
    retried_same_key = client.patch(
        path_a + "/conditions", json=body, headers={"Idempotency-Key": key}
    )
    assert retried_same_key.status_code == 409
    assert retried_same_key.json()["error"]["code"] == "VERSION_CONFLICT"
    assert len(patch_calls) == 1
    with sessions() as db:
        assert db.get(Command, ("user-a", key)) is None
        claim = db.get(CommandClaim, ("user-a", key))
        assert claim is not None
        assert claim.fingerprint["version"] == "v1"
        assert claim.fingerprint["conflicted"] is True

    # Confirming with a fresh Idempotency-Key succeeds with refreshed version v2.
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
    with sessions() as db:
        assert db.get(CommandClaim, ("user-a", new_key)) is None
        assert db.get(Command, ("user-a", new_key)) is not None

    # Replaying the new key after success returns cached response with no extra Preference call.
    replayed = client.patch(path_a + "/conditions", json=body, headers={"Idempotency-Key": new_key})
    assert replayed.status_code == 200
    assert replayed.json() == reconfirmed.json()
    assert len(patch_calls) == 2

    # On req_c, a failed 409 headcount confirm must not dirty_count=True blocking an unkeyed confirm.
    conflict_c = client.patch(
        path_c + "/conditions",
        json=body,
        headers={"Idempotency-Key": str(uuid4())},
    )
    assert conflict_c.status_code == 409
    with sessions() as db:
        assert db.get(Shopping, req_c).dirty_count is False
    plain_confirm = client.patch(path_c + "/conditions", json={"confirm": True})
    assert plain_confirm.status_code == 200
    assert plain_confirm.json()["data"]["status"] == "CONFIRMED"
    assert plain_confirm.json()["data"]["conditions"]["headcount"] == 3
    assert not _local_locks


def test_sqlite_different_owner_or_key_runs_in_parallel(threaded_shopping, monkeypatch):
    client, _ = threaded_shopping
    entered, release = Event(), Event()
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))

    def paused_update(cfg, user, key, count, version):
        entered.set()
        assert release.wait(10)
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", paused_update)
    path_a = create(client, "집들이 2명")
    path_b = create(client, "생일 3명")
    path_other = (
        URL
        + "/"
        + client.post(
            URL,
            json={"inputType": "TEXT", "utterance": "캠핑 4명"},
            headers={"X-User-Id": "user-b"},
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
                headers={"X-User-Id": "user-b", "Idempotency-Key": key_1},
            )
            assert fut_2.result(3).status_code == 200
            assert fut_3.result(3).status_code == 200
            release.set()
            assert fut_1.result(10).status_code == 200
    finally:
        entered.set()
        release.set()
    assert not _local_locks


def test_invalid_or_forbidden_request_never_calls_preference(shopping, monkeypatch):
    client, sessions = shopping
    calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 1))
    monkeypatch.setattr(
        "app.services.household.update_default",
        lambda *args: calls.append(args) or 2,
    )
    path_valid = create(client, "집들이 2명")
    path_missing_situation = create(client, "2명")
    key = str(uuid4())

    assert (
        client.patch(
            path_valid + "/conditions",
            json={"confirm": True, "saveHeadcountAsDefault": True},
            headers={"X-User-Id": "other-user", "Idempotency-Key": key},
        ).status_code
        == 403
    )
    assert (
        client.patch(
            f"{URL}/{uuid4()}/conditions",
            json={"confirm": True, "saveHeadcountAsDefault": True},
            headers={"Idempotency-Key": key},
        ).status_code
        == 404
    )
    assert (
        client.patch(
            path_missing_situation + "/conditions",
            json={"confirm": True, "saveHeadcountAsDefault": True},
            headers={"Idempotency-Key": key},
        ).status_code
        == 409
    )
    assert calls == []
    with sessions() as db:
        assert db.get(Command, ("user-a", key)) is None
        assert db.get(Command, ("other-user", key)) is None
    assert not _local_locks


def test_sqlite_retry_preserves_original_headcount_after_local_edit(
    threaded_shopping, monkeypatch
):
    """P1-1: after 503 response loss, local headcount change must not break retry or change count."""
    client, sessions = threaded_shopping
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "v1"))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return "v2"

    monkeypatch.setattr("app.services.household.update_default", flaky_update)
    path = create(client, "집들이 2명")
    req_id = path.rsplit("/", 1)[1]
    key = str(uuid4())
    body = {"confirm": True, "saveHeadcountAsDefault": True}

    first = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
    assert first.status_code == 503

    # Another request edits R1's headcount from 2 to 5 before the client retries key.
    edited = client.patch(path + "/conditions", json={"headcount": 5})
    assert edited.status_code == 200
    assert edited.json()["data"]["conditions"]["headcount"] == 5

    # Retrying with the exact same (key, requestId, body) must NOT 422 and must resend 2, not 5,
    # while preserving the newer local edit (headcount=5, status=EXTRACTED).
    retried = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
    assert retried.status_code == 200
    assert retried.json()["data"]["status"] == "EXTRACTED"
    assert retried.json()["data"]["conditions"]["headcount"] == 5
    assert retried.json()["data"]["defaultHeadcount"] == 2
    assert attempts == [(key, 2, "v1"), (key, 2, "v1")]
    with sessions() as db:
        assert db.get(CommandClaim, ("user-a", key)) is None
        cmd = db.get(Command, ("user-a", key))
        assert cmd is not None and cmd.request_id == req_id
        assert db.get(Shopping, req_id).dirty_count is True

    replayed = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
    assert replayed.status_code == 200
    assert replayed.json() == retried.json()
    assert len(attempts) == 2
    assert not _local_locks


def test_sqlite_retry_preserves_original_version_after_503(threaded_shopping, monkeypatch):
    """P1-2: after 503 response loss, payload _version bump must not override preserved v1."""
    client, sessions = threaded_shopping
    attempts = []
    defaults_state = {"value": (4, "v1")}
    monkeypatch.setattr("app.services.household.defaults", lambda *args: defaults_state["value"])

    def update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        if len(attempts) == 2:
            # Separate request triggers 409 refresh advancing row.payload["_version"] to v2.
            defaults_state["value"] = (3, "v2")
            raise Problem(409, "VERSION_CONFLICT")
        return "v3"

    monkeypatch.setattr("app.services.household.update_default", update)
    path = create(client, "집들이 2명")
    req_id = path.rsplit("/", 1)[1]
    key = str(uuid4())
    body = {"confirm": True, "saveHeadcountAsDefault": True}

    assert client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key}).status_code == 503

    # Trigger 409 on a different key so row.payload["_version"] advances to v2.
    other_key = str(uuid4())
    assert (
        client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": other_key}).status_code
        == 409
    )
    with sessions() as db:
        assert db.get(Shopping, req_id).payload["_version"] == "v2"

    # Retrying original key must still send preserved v1, NOT v2.
    retried = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
    assert retried.status_code == 200
    assert attempts[0] == (key, 2, "v1")
    assert attempts[2] == (key, 2, "v1")
    with sessions() as db:
        assert db.get(CommandClaim, ("user-a", key)) is None
        assert db.get(Command, ("user-a", key)) is not None
    assert not _local_locks


def test_sqlite_single_connection_pool_never_starves(tmp_path, monkeypatch):
    """Single-session 2-phase claim works with pool_size=1, max_overflow=0."""
    engine = create_engine(
        f"sqlite:///{tmp_path / 'pool_limit.sqlite'}",
        connect_args={"check_same_thread": False, "timeout": 10},
        pool_size=1,
        max_overflow=0,
        pool_timeout=2,
    )
    with engine.begin() as conn:
        conn.execute(text("PRAGMA journal_mode=WAL"))
    Base.metadata.create_all(engine)
    sessions = sessionmaker(bind=engine, expire_on_commit=False)

    def db():
        with sessions() as session:
            yield session

    app = create_app(Settings(_env_file=None, db_password="test", trust_gateway=True, llm_mode="mock"))
    app.dependency_overrides[get_db] = db
    calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "v1"))
    monkeypatch.setattr(
        "app.services.household.update_default",
        lambda cfg, user, key, count, version: calls.append((key, count, version)) or "v2",
    )

    try:
        with TestClient(app, headers={"X-User-Id": "user-a"}) as client:
            path = create(client, "집들이 3명")
            key = str(uuid4())
            res = client.patch(
                path + "/conditions",
                json={"confirm": True, "saveHeadcountAsDefault": True},
                headers={"Idempotency-Key": key},
            )
            assert res.status_code == 200
            assert res.json()["data"]["defaultHeadcount"] == 3
            assert calls == [(key, 3, "v1")]
    finally:
        engine.dispose()
    assert not _local_locks


def test_sqlite_prefetches_version_when_initial_version_is_none(threaded_shopping, monkeypatch):
    """P1-1: when row.payload['_version'] is None, resolve and persist v1 before PATCH."""
    client, sessions = threaded_shopping
    cfg = client.app.state.settings
    cfg.internal_key = "test-internal"
    cfg.household_read_url = "https://pref/{userId}"
    cfg.household_write_url = "https://pref/{userId}/household-size"

    state = {"version": "v1", "get_calls": 0}
    patch_calls = []

    def fake_get(url, headers, timeout):
        state["get_calls"] += 1
        if state["get_calls"] == 1:
            # Outage during request creation -> row.payload["_version"] is None.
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
            # Preference applies v1 -> v2 internally, but HTTP response times out.
            state["version"] = "v2"
            raise httpx.ReadTimeout("response lost after write")
        return httpx.Response(
            204,
            headers={"Preference-Profile-Version": "v2"},
            request=httpx.Request("PATCH", url),
        )

    monkeypatch.setattr(household.httpx, "get", fake_get)
    monkeypatch.setattr(household.httpx, "patch", fake_patch)

    path = create(client, "집들이 2명")
    req_id = path.rsplit("/", 1)[1]
    with sessions() as db:
        assert db.get(Shopping, req_id).payload["_version"] is None

    key = str(uuid4())
    body = {"confirm": True, "saveHeadcountAsDefault": True}
    first = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
    assert first.status_code == 503
    assert first.json()["error"]["code"] == "SAVE_RESULT_UNKNOWN"
    with sessions() as db:
        claim = db.get(CommandClaim, ("user-a", key))
        assert claim is not None
        assert claim.fingerprint["version"] == "v1"

    # Retry must resend preserved v1 (NOT v2) without re-fetching GET.
    retried = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key})
    assert retried.status_code == 200
    assert retried.json()["data"]["status"] == "CONFIRMED"
    assert retried.json()["data"]["defaultHeadcount"] == 2
    assert state["get_calls"] == 2
    assert patch_calls == [
        (key, "v1", {"headcount": 2}),
        (key, "v1", {"headcount": 2}),
    ]
    with sessions() as db:
        assert db.get(CommandClaim, ("user-a", key)) is None
        assert db.get(Command, ("user-a", key)) is not None
    assert not _local_locks


def test_sqlite_retry_does_not_overwrite_newer_confirmed_headcount(
    threaded_shopping, monkeypatch
):
    """P1-2: stale retry after 503 must not revert newer confirmed headcount=5 back to 2."""
    client, sessions = threaded_shopping
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "v1"))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return "v2"

    monkeypatch.setattr("app.services.household.update_default", flaky_update)

    path = create(client, "집들이 3명")
    req_id = path.rsplit("/", 1)[1]
    key1 = str(uuid4())
    body1 = {"headcount": 2, "confirm": True, "saveHeadcountAsDefault": True}

    first = client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1})
    assert first.status_code == 503

    # A newer request changes headcount to 5 and confirms R1.
    newer = client.patch(
        path + "/conditions",
        json={"headcount": 5, "confirm": True},
        headers={"Idempotency-Key": str(uuid4())},
    )
    assert newer.status_code == 200
    assert newer.json()["data"]["conditions"]["headcount"] == 5
    assert newer.json()["data"]["status"] == "CONFIRMED"

    # Retrying key1 resends original count=2, version=v1 to Preference, but preserves headcount=5.
    retried = client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1})
    assert retried.status_code == 200
    assert attempts == [(key1, 2, "v1"), (key1, 2, "v1")]

    current = client.get(path).json()["data"]
    assert current["conditions"]["headcount"] == 5
    assert current["status"] == "CONFIRMED"
    with sessions() as db:
        row = db.get(Shopping, req_id)
        assert row.payload["conditions"]["headcount"] == 5
        assert row.payload["status"] == "CONFIRMED"
        assert row.dirty_count is False
        assert db.get(CommandClaim, ("user-a", key1)) is None
        assert db.get(Command, ("user-a", key1)) is not None
    assert not _local_locks


def test_sqlite_409_refresh_failure_persists_version_before_next_patch(
    threaded_shopping, monkeypatch
):
    """After 409 refresh fails (payload _version=None), same key stays 409 and new key persists v2."""
    client, sessions = threaded_shopping
    cfg = client.app.state.settings
    cfg.internal_key = "test-internal"
    cfg.household_read_url = "https://pref/{userId}"
    cfg.household_write_url = "https://pref/{userId}/household-size"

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
            # Refresh during 409 recovery fails -> row.payload["_version"] becomes None.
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
            # Preference applies v2 -> v3, then HTTP response times out.
            state["version"] = "v3"
            raise httpx.ReadTimeout("response lost after v2 write")
        return httpx.Response(
            204,
            headers={"Preference-Profile-Version": "v3"},
            request=httpx.Request("PATCH", url),
        )

    monkeypatch.setattr(household.httpx, "get", fake_get)
    monkeypatch.setattr(household.httpx, "patch", fake_patch)

    path = create(client, "집들이 2명")
    req_id = path.rsplit("/", 1)[1]
    key1 = str(uuid4())
    key2 = str(uuid4())
    body = {"confirm": True, "saveHeadcountAsDefault": True}

    # 1st attempt: 412->409, refresh GET fails -> payload _version=None, claim1 keeps v1 + conflicted.
    r1 = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key1})
    assert r1.status_code == 409
    with sessions() as db:
        assert db.get(Shopping, req_id).payload["_version"] is None
        claim1 = db.get(CommandClaim, ("user-a", key1))
        assert claim1 is not None
        assert claim1.fingerprint["version"] == "v1"
        assert claim1.fingerprint["conflicted"] is True

    # Retrying conflicted key1 stays 409 with zero extra Preference GET/PATCH calls.
    r1_retry = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key1})
    assert r1_retry.status_code == 409
    assert r1_retry.json()["error"]["code"] == "VERSION_CONFLICT"
    assert state["get_calls"] == 2
    assert len(patch_calls) == 1

    # Fresh key2 resolves v2 via GET, persists v2 into claim2, then PATCH(v2) times out (503).
    r2 = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key2})
    assert r2.status_code == 503
    with sessions() as db:
        claim2 = db.get(CommandClaim, ("user-a", key2))
        assert claim2 is not None and claim2.fingerprint["version"] == "v2"

    # Retrying key2 must resend persisted v2 without another GET (even though server is now v3).
    r3 = client.patch(path + "/conditions", json=body, headers={"Idempotency-Key": key2})
    assert r3.status_code == 200
    assert state["get_calls"] == 3
    assert patch_calls == [
        (key1, "v1", {"headcount": 2}),
        (key2, "v2", {"headcount": 2}),
        (key2, "v2", {"headcount": 2}),
    ]
    with sessions() as db:
        assert db.get(CommandClaim, ("user-a", key2)) is None
        assert db.get(Command, ("user-a", key2)) is not None
    assert not _local_locks


def test_sqlite_retry_blocks_aba_overwrite_via_base_revision(threaded_shopping, monkeypatch):
    """P1-2 ABA: 3(rev 1) -> 5(rev 2) -> 3 confirmed(rev 3) must not be overwritten to 2."""
    client, sessions = threaded_shopping
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "v1"))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return "v2"

    monkeypatch.setattr("app.services.household.update_default", flaky_update)

    path = create(client, "집들이 3명")
    req_id = path.rsplit("/", 1)[1]
    key1 = str(uuid4())
    body1 = {"headcount": 2, "confirm": True, "saveHeadcountAsDefault": True}

    assert client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1}).status_code == 503
    assert client.patch(path + "/conditions", json={"headcount": 5}).status_code == 200
    assert (
        client.patch(
            path + "/conditions",
            json={"headcount": 3, "confirm": True},
            headers={"Idempotency-Key": str(uuid4())},
        ).status_code
        == 200
    )
    with sessions() as db:
        assert db.get(Shopping, req_id).revision == 3

    retried = client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1})
    assert retried.status_code == 200
    assert attempts == [(key1, 2, "v1"), (key1, 2, "v1")]

    current = client.get(path).json()["data"]
    assert current["conditions"]["headcount"] == 3
    assert current["status"] == "CONFIRMED"
    with sessions() as db:
        row = db.get(Shopping, req_id)
        assert row.revision == 3
        assert row.payload["conditions"]["headcount"] == 3
        assert row.payload["status"] == "CONFIRMED"
        assert db.get(CommandClaim, ("user-a", key1)) is None
        assert db.get(Command, ("user-a", key1)) is not None
    assert not _local_locks


def test_sqlite_opaque_version_token_updates_when_sent_version_matches(
    threaded_shopping, monkeypatch
):
    """P2: opaque version token z-old -> a-new updates _version & defaultHeadcount."""
    client, sessions = threaded_shopping
    attempts = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, "z-old"))

    def flaky_update(cfg, user, key, count, version):
        attempts.append((key, count, version))
        if len(attempts) == 1:
            raise Problem(503, "SAVE_RESULT_UNKNOWN")
        return "a-new"

    monkeypatch.setattr("app.services.household.update_default", flaky_update)

    path = create(client, "집들이 3명")
    req_id = path.rsplit("/", 1)[1]
    key1 = str(uuid4())
    body1 = {"headcount": 2, "confirm": True, "saveHeadcountAsDefault": True}

    assert client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1}).status_code == 503
    # Local edit bumps revision (local_unchanged=False) while _version remains z-old.
    assert client.patch(path + "/conditions", json={"dishes": ["파스타"]}).status_code == 200

    retried = client.patch(path + "/conditions", json=body1, headers={"Idempotency-Key": key1})
    assert retried.status_code == 200
    assert retried.json()["data"]["defaultHeadcount"] == 2
    assert retried.json()["data"]["conditions"]["dishes"] == ["파스타"]
    assert retried.json()["data"]["conditions"]["headcount"] == 3
    with sessions() as db:
        row = db.get(Shopping, req_id)
        assert row.payload["_version"] == "a-new"
        assert row.payload["defaultHeadcount"] == 2
    assert not _local_locks


def test_sqlite_conflicted_claim_retry_cannot_overwrite_newer_preference_headcount(
    threaded_shopping, monkeypatch
):
    """PR #311 review: A(503, 2, v1) -> B(200, 5, v2) -> A retry(409) -> A 2nd retry(409, no PATCH)."""
    client, sessions = threaded_shopping
    cfg = client.app.state.settings
    cfg.internal_key = "test-internal"
    cfg.household_read_url = "https://pref/{userId}"
    cfg.household_write_url = "https://pref/{userId}/household-size"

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
            # Request A times out before Preference applies it.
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

    path = create(client, "집들이 3명")
    req_id = path.rsplit("/", 1)[1]
    key_a = str(uuid4())
    key_b = str(uuid4())
    key_c = str(uuid4())
    body_a = {"headcount": 2, "confirm": True, "saveHeadcountAsDefault": True}
    body_b = {"headcount": 5, "confirm": True, "saveHeadcountAsDefault": True}

    # 1) Request A (2, v1) times out without updating Preference.
    res_a1 = client.patch(path + "/conditions", json=body_a, headers={"Idempotency-Key": key_a})
    assert res_a1.status_code == 503
    assert pref_state == {"headcount": 3, "version": "v1"}

    # 2) Request B (5, v1) succeeds -> local 5, Preference 5 (v2).
    res_b = client.patch(path + "/conditions", json=body_b, headers={"Idempotency-Key": key_b})
    assert res_b.status_code == 200
    assert res_b.json()["data"]["conditions"]["headcount"] == 5
    assert res_b.json()["data"]["defaultHeadcount"] == 5
    assert pref_state == {"headcount": 5, "version": "v2"}

    # 3) Request A 1st retry sends v1 -> 412 -> 409 VERSION_CONFLICT; keeps local 5 & Preference 5.
    res_a2 = client.patch(path + "/conditions", json=body_a, headers={"Idempotency-Key": key_a})
    assert res_a2.status_code == 409
    assert res_a2.json()["error"]["code"] == "VERSION_CONFLICT"
    assert pref_state == {"headcount": 5, "version": "v2"}
    with sessions() as db:
        claim_a = db.get(CommandClaim, ("user-a", key_a))
        assert claim_a is not None
        assert claim_a.fingerprint["version"] == "v1"
        assert claim_a.fingerprint["conflicted"] is True
        row = db.get(Shopping, req_id)
        assert row.payload["conditions"]["headcount"] == 5
        assert row.payload["defaultHeadcount"] == 5
        assert row.payload["_version"] == "v2"

    # 4) Request A 2nd retry immediately returns 409 without calling Preference again.
    res_a3 = client.patch(path + "/conditions", json=body_a, headers={"Idempotency-Key": key_a})
    assert res_a3.status_code == 409
    assert res_a3.json()["error"]["code"] == "VERSION_CONFLICT"
    assert len(patch_calls) == 3
    assert pref_state == {"headcount": 5, "version": "v2"}
    current = client.get(path).json()["data"]
    assert current["status"] == "CONFIRMED"
    assert current["conditions"]["headcount"] == 5
    assert current["defaultHeadcount"] == 5

    # Mismatched body with conflicted key_a still returns 422 without calling Preference.
    hijack = client.patch(path + "/conditions", json=body_b, headers={"Idempotency-Key": key_a})
    assert hijack.status_code == 422
    assert hijack.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"
    assert len(patch_calls) == 3

    # 5) Re-confirming with a new Idempotency-Key (key_c) saves cleanly against latest v2 -> v3.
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
    assert not _local_locks
