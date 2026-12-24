from contextlib import contextmanager
from types import SimpleNamespace
from typing import Annotated

import pytest
from fastapi import Depends
from fastapi.testclient import TestClient
from redis import RedisError
from sqlalchemy.exc import OperationalError

from app.api.common import ok, owner
from app.core import database
from app.core.config import Settings, get_settings
from app.main import create_app


def client(trusted):
    app = create_app(Settings(_env_file=None, db_password="test", trust_gateway=trusted))

    @app.get("/check")
    def check(user: Annotated[str, Depends(owner)]):
        return ok(user)

    return TestClient(app)


@pytest.mark.parametrize(
    "trusted,headers",
    [
        (False, {"X-User-Id": "attacker"}),
        (True, {}),
        (True, [("X-User-Id", "a"), ("X-User-Id", "b")]),
    ],
)
def test_untrusted(trusted, headers):
    result = client(trusted).get("/check", headers=headers)
    assert result.status_code == 401
    assert result.json()["error"]["code"] == "UNAUTHORIZED"


def test_trusted():
    c = client(True)
    assert c.get("/check", headers={"X-User-Id": "user-1"}).json() == {
        "success": True,
        "data": "user-1",
        "error": None,
    }
    assert c.get("/check", headers={"X-User-Id": "u" * 128}).status_code == 200
    assert c.get("/check", headers={"X-User-Id": "u" * 129}).json()["error"]["code"] == "UNAUTHORIZED"
    assert c.get("/missing").json()["error"]["code"] == "ENDPOINT_NOT_FOUND"
    not_allowed = c.post("/check")
    assert not_allowed.status_code == 405
    assert not_allowed.json()["error"]["code"] == "METHOD_NOT_ALLOWED"
    assert "GET" in {method.strip() for method in not_allowed.headers["allow"].split(",")}


def test_create_db_engine_configures_timeouts(monkeypatch):
    captured = {}

    def fake_create_engine(url, **kwargs):
        captured["url"] = url
        captured["kwargs"] = kwargs
        return SimpleNamespace(url=url, kwargs=kwargs)

    monkeypatch.setattr(database, "create_engine", fake_create_engine)
    injected = Settings(
        _env_file=None,
        db_host="db.internal",
        db_port=5439,
        db_name="custom_db",
        db_schema="custom_schema",
        db_username="svc",
        db_password="secret",
    )

    database.create_db_engine(injected)

    assert captured["url"] == injected.database_url
    assert captured["kwargs"]["pool_pre_ping"] is True
    assert captured["kwargs"]["pool_timeout"] == database.DB_POOL_TIMEOUT_SECONDS
    connect_args = captured["kwargs"]["connect_args"]
    assert connect_args["connect_timeout"] == database.DB_CONNECT_TIMEOUT_SECONDS
    assert "-csearch_path=custom_schema" in connect_args["options"]
    assert f"-cstatement_timeout={database.DB_STATEMENT_TIMEOUT_MS}" in connect_args["options"]


def test_readiness_uses_injected_app_settings_and_timeouts(monkeypatch):
    monkeypatch.delenv("DB_PASSWORD", raising=False)
    get_settings.cache_clear()

    injected = Settings(
        _env_file=None,
        db_host="injected-db.internal",
        db_port=5439,
        db_name="injected_db",
        db_schema="injected_schema",
        db_username="injected_user",
        db_password="injected_password",
        redis_url="redis://injected-valkey.internal:6380/0",
    )
    executed_sql = []
    seen = {}

    class FakeConn:
        dialect = SimpleNamespace(name="postgresql")

        def execute(self, statement):
            executed_sql.append(str(statement))

    class FakeEngine:
        def __init__(self):
            self.disposed = False

        @contextmanager
        def connect(self):
            yield FakeConn()

        def dispose(self):
            self.disposed = True

    fake_engine = FakeEngine()

    def fake_create_db_engine(cfg):
        seen["db_settings"] = cfg
        return fake_engine

    class FakeRedis:
        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def ping(self):
            return True

    def fake_from_url(url, **kwargs):
        seen["redis_url"] = url
        seen["redis_kwargs"] = kwargs
        return FakeRedis()

    monkeypatch.setattr(database, "create_db_engine", fake_create_db_engine)
    monkeypatch.setattr("redis.Redis.from_url", fake_from_url)

    app = create_app(injected)
    with TestClient(app) as c:
        response = c.get("/actuator/health/readiness")

    assert response.status_code == 200
    assert response.json() == {"success": True, "data": {"status": "UP"}, "error": None}
    assert seen["db_settings"] is injected
    assert any("SET LOCAL statement_timeout" in sql for sql in executed_sql)
    assert "SELECT 1" in executed_sql
    assert seen["redis_url"] == "redis://injected-valkey.internal:6380/0"
    assert seen["redis_kwargs"] == {"socket_timeout": 2, "socket_connect_timeout": 2}
    assert fake_engine.disposed is True


def test_readiness_returns_503_when_db_unavailable(monkeypatch):
    class FailingEngine:
        @contextmanager
        def connect(self):
            raise OperationalError("SELECT 1", {}, Exception("db connection failed"))
            yield

        def dispose(self):
            pass

    monkeypatch.setattr(database, "create_db_engine", lambda cfg: FailingEngine())
    app = create_app(Settings(_env_file=None, db_password="test"))

    with TestClient(app) as c:
        response = c.get("/actuator/health/readiness")

    assert response.status_code == 503
    assert response.json() == {
        "success": False,
        "data": None,
        "error": {"code": "SERVICE_UNAVAILABLE", "message": "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요."},
    }


@pytest.mark.parametrize("mode", ["error", "false"])
def test_readiness_returns_503_when_valkey_unavailable(monkeypatch, mode):
    class HealthyEngine:
        @contextmanager
        def connect(self):
            yield SimpleNamespace(
                dialect=SimpleNamespace(name="postgresql"),
                execute=lambda stmt: None,
            )

        def dispose(self):
            pass

    class FailingRedis:
        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def ping(self):
            if mode == "error":
                raise RedisError("valkey unavailable")
            return False

    monkeypatch.setattr(database, "create_db_engine", lambda cfg: HealthyEngine())
    monkeypatch.setattr("redis.Redis.from_url", lambda url, **kwargs: FailingRedis())
    app = create_app(Settings(_env_file=None, db_password="test"))

    with TestClient(app) as c:
        response = c.get("/actuator/health/readiness")

    assert response.status_code == 503
    assert response.json() == {
        "success": False,
        "data": None,
        "error": {"code": "SERVICE_UNAVAILABLE", "message": "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요."},
    }
