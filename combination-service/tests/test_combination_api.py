import asyncio
import re
from contextvars import ContextVar
from types import SimpleNamespace
from unittest.mock import Mock

import httpx
import pytest
from sqlalchemy import create_engine
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from app.api.combination_details import current_products, order_saved_status
from app.core.config import Settings
from app.core.database import DB_POOL_TIMEOUT_SECONDS, Base, get_db
from app.main import create_app
from app.services.combination_editor import CombinationError, store_completed_combination


@pytest.fixture
def api(engine, completed, monkeypatch):
    # Any attempted OpenAI construction in GET/PATCH fails this suite.
    monkeypatch.setattr("openai.AsyncOpenAI", Mock(side_effect=AssertionError("AI called")))
    monkeypatch.setattr("openai.OpenAI", Mock(side_effect=AssertionError("AI called")))
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()
    app = create_app(Settings(_env_file=None, db_password="test-only", trust_gateway=True))

    def database():
        with Session(engine) as db:
            yield db

    class Products:
        calls = 0
        unavailable = False

        async def current(self, context, owner, reviews):
            self.calls += 1
            if self.unavailable:
                raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
            return completed[2]

    products = Products()
    app.dependency_overrides[get_db] = database
    app.dependency_overrides[current_products] = lambda: products
    return app, products, f"/api/v1/combinations/{completed[1].combinationId}"


@pytest.mark.asyncio
@pytest.mark.parametrize("method", ["GET", "PATCH"])
async def test_external_calls_release_the_only_database_connection(tmp_path, completed, method, monkeypatch):
    engine = create_engine(f"sqlite:///{tmp_path / 'single-connection.sqlite'}",
                           pool_size=1, max_overflow=0, pool_timeout=DB_POOL_TIMEOUT_SECONDS)
    Base.metadata.create_all(engine)
    try:
        with Session(engine) as db:
            store_completed_combination(db, "user-1", *completed)
            db.commit()
        app = create_app(Settings(_env_file=None, db_password="test-only", trust_gateway=True))

        active_session = ContextVar("combination_session")

        async def database():
            with Session(engine) as db:
                token = active_session.set(db)
                try:
                    yield db
                finally:
                    active_session.reset(token)

        class Products:
            async def current(self, context, owner, reviews):
                assert not active_session.get().in_transaction()
                await asyncio.sleep(0.01)
                return completed[2]

        async def saved_status(request, owner, combination_id, fallback):
            assert not active_session.get().in_transaction()
            return fallback

        monkeypatch.setattr("app.api.combination_details.order_saved_status", saved_status)
        app.dependency_overrides[get_db] = database
        app.dependency_overrides[current_products] = Products
        path = f"/api/v1/combinations/{completed[1].combinationId}"
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),
                                     base_url="http://test") as client:
            async def call():
                headers = {"X-User-Id": "user-1", "If-Match": "1"}
                kwargs = {"json": {"title": "동시 수정"}} if method == "PATCH" else {}
                return await client.request(method, path, headers=headers, **kwargs)

            results = await asyncio.gather(*(call() for _ in range(8)))
        statuses = [r.status_code for r in results]
        if method == "GET":
            assert statuses == [200] * 8
        else:
            assert statuses.count(200) == 1
            assert statuses.count(409) == 7
            assert all(r.json()["error"]["code"] == "VERSION_CONFLICT"
                       for r in results if r.status_code == 409)
        assert engine.pool.checkedout() == 0
    finally:
        engine.dispose()


@pytest.mark.asyncio
async def test_get_patch_and_fresh_get_match(api):
    app, products, path = api
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test",
                                 headers={"X-User-Id": "user-1"}) as client:
        first = await client.get(path)
        assert first.status_code == 200
        before = first.json()["data"]
        assert before["totalAmount"] == 8500
        changed = await client.patch(path, headers={"If-Match": "1"}, json={
            "sliderLevel": 0, "title": "새 이름",
        })
        assert changed.status_code == 200
        data = changed.json()["data"]
        assert data["title"] == "새 이름" and data["sliderLevel"] == 0
        assert data["totalAmount"] == 7500 and data["version"] == 2
        assert data["itemCount"] == 2
        assert data["draftSavedAt"] != before["draftSavedAt"]
        assert re.fullmatch(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z", data["draftSavedAt"])
        fresh = await client.get(path)
        assert fresh.status_code == 200
        for field in ("title", "sliderLevel", "version"):
            assert fresh.json()["data"][field] == data[field]
        stale = await client.patch(path, headers={"If-Match": "1"}, json={"title": "오래된 변경"})
        assert stale.status_code == 409
        assert stale.json()["error"]["code"] == "VERSION_CONFLICT"
    assert products.calls == 3


@pytest.mark.asyncio
async def test_patch_requires_if_match(api):
    app, _, path = api
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
        headers={"X-User-Id": "user-1"},
    ) as client:
        for headers in ({}, {"If-Match": "0"}, {"If-Match": "abc"}):
            response = await client.patch(path, headers=headers, json={"title": "변경"})
            assert response.status_code == 428
            assert response.json()["error"]["code"] == "PRECONDITION_REQUIRED"


@pytest.mark.asyncio
@pytest.mark.parametrize("method", ["GET", "PATCH"])
async def test_ownership_checked_before_catalog(api, method):
    app, products, path = api
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as c:
        kwargs = {"json": {"sliderLevel": 0}} if method == "PATCH" else {}
        for headers, status in [({}, 401), ({"X-User-Id": "user-2"}, 403),
                                ({"X-User-Id": "user-1,user-2"}, 401)]:
            request_headers = dict(headers)
            if method == "PATCH":
                request_headers["If-Match"] = "1"
            response = await c.request(method, path, headers=request_headers, **kwargs)
            assert response.status_code == status
            assert response.json()["success"] is False
        duplicated_headers = [("X-User-Id", "user-1"), ("X-User-Id", "user-2")]
        if method == "PATCH":
            duplicated_headers.append(("If-Match", "1"))
        duplicated = await c.request(method, path, headers=duplicated_headers, **kwargs)
        assert duplicated.status_code == 401
        missing_headers = {"X-User-Id": "user-1"}
        if method == "PATCH":
            missing_headers["If-Match"] = "1"
        missing = await c.request(method, "/api/v1/combinations/missing",
                                  headers=missing_headers, **kwargs)
        assert missing.status_code == 404
    assert products.calls == 0


@pytest.mark.asyncio
@pytest.mark.parametrize("body", [
    {}, {"title": " "}, {"title": "x" * 256}, {"title": None}, {"sliderLevel": None},
    {"sliderLevel": True}, {"sliderLevel": "0"},
    {"title": "ok", "mainItems": []}, {"version": 1, "title": "구버전 본문"},
])
async def test_invalid_change_does_not_mutate(api, body):
    app, _, path = api
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test",
                                 headers={"X-User-Id": "user-1"}) as c:
        before = (await c.get(path)).json()
        response = await c.patch(path, headers={"If-Match": "1"}, json=body)
        assert response.status_code == 400
        assert response.json()["error"] == {
            "code": "VALIDATION_ERROR", "message": "입력값을 확인해 주세요.",
        }
        assert (await c.get(path)).json() == before


@pytest.mark.asyncio
@pytest.mark.parametrize("slider_level", [-1, 99])
async def test_slider_out_of_range_has_consistent_code(api, slider_level):
    app, _, path = api
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
        headers={"X-User-Id": "user-1"},
    ) as client:
        before = await client.get(path)
        response = await client.patch(
            path,
            headers={"If-Match": "1"},
            json={"sliderLevel": slider_level},
        )
        assert response.status_code == 400
        assert response.json()["error"]["code"] == "INVALID_SLIDER_LEVEL"
        assert (await client.get(path)).json() == before.json()


@pytest.mark.asyncio
async def test_catalog_failure_does_not_save(api):
    app, products, path = api
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test",
                                 headers={"X-User-Id": "user-1"}) as c:
        before = (await c.get(path)).json()
        products.unavailable = True
        assert (await c.patch(path, headers={"If-Match": "1"}, json={"title": "미저장"})).status_code == 503
        products.unavailable = False
        assert (await c.get(path)).json() == before


@pytest.mark.asyncio
async def test_title_only_then_level_only_and_sold_out(api, completed):
    app, _, path = api
    completed[2][0] = completed[2][0].model_copy(update={
        "saleStatus": "SOLD_OUT", "soldOut": True,
    })
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test",
                                 headers={"X-User-Id": "user-1"}) as c:
        title = (await c.patch(path, headers={"If-Match": "1"}, json={"title": "이름만 변경"})).json()["data"]
        assert title["sliderLevel"] == 1 and title["totalAmount"] == 5500
        level = (await c.patch(path, headers={"If-Match": "2"}, json={"sliderLevel": 0})).json()["data"]
        assert level["title"] == "이름만 변경" and level["totalAmount"] == 4500
        fresh = (await c.get(path)).json()["data"]
        assert fresh["soldOutCount"] == 1
        assert fresh["title"] == level["title"]


@pytest.mark.asyncio
async def test_commit_failure_rolls_back_change(api, monkeypatch):
    app, _, path = api
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test",
                                 headers={"X-User-Id": "user-1"}) as c:
        before = (await c.get(path)).json()
        monkeypatch.setattr(Session, "commit", Mock(side_effect=SQLAlchemyError("private SQL")))
        failed = await c.patch(path, headers={"If-Match": "1"}, json={"title": "저장 실패"})
        assert failed.status_code == 503
        assert failed.json()["error"] == {
            "code": "SERVICE_UNAVAILABLE",
            "message": "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        }
        assert "private SQL" not in failed.text
        assert (await c.get(path)).json() == before


@pytest.mark.asyncio
async def test_unknown_price_is_not_zero_or_saved(api, completed):
    app, _, path = api
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test",
                                 headers={"X-User-Id": "user-1"}) as c:
        before = (await c.get(path)).json()
        original = completed[2][0]
        completed[2][0] = original.model_copy(update={"discountPrice": None})
        failed = await c.patch(path, headers={"If-Match": "1"}, json={"title": "저장 실패"})
        assert failed.status_code == 409
        assert failed.json()["error"]["code"] == "CURRENT_PRICE_UNKNOWN"
        completed[2][0] = original
        assert (await c.get(path)).json() == before


@pytest.mark.asyncio
@pytest.mark.parametrize("first_status, second_status, expected_calls", [
    (503, 200, 2),
    (404, 200, 1),
])
async def test_saved_status_retries_only_transient_failures(
    monkeypatch, first_status, second_status, expected_calls,
):
    calls = 0

    class FakeResponse:
        def __init__(self, status_code):
            self.status_code = status_code

        def json(self):
            if self.status_code == 404:
                return {
                    "success": False,
                    "data": None,
                    "error": {
                        "code": "MY_COMBINATION_NOT_FOUND",
                        "message": "내 조합을 찾을 수 없어요.",
                    },
                }
            return {"success": True, "data": {"saved": True}}

    class FakeAsyncClient:
        def __init__(self, *args, **kwargs):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def get(self, *args, **kwargs):
            nonlocal calls
            calls += 1
            status = first_status if calls == 1 else second_status
            return FakeResponse(status)

    monkeypatch.setattr("app.api.combination_details.httpx.AsyncClient", FakeAsyncClient)
    settings = Settings(
        _env_file=None,
        db_password="test-only",
        order_service_url="http://order-service:8086",
        internal_key="test-only",
    )
    request = SimpleNamespace(
        app=SimpleNamespace(state=SimpleNamespace(combination_settings=settings))
    )
    result = await order_saved_status(request, "user-1", "cmb-1", False)
    assert calls == expected_calls
    assert result is (first_status == 503)


@pytest.mark.asyncio
async def test_saved_status_malformed_200_uses_fallback(monkeypatch):
    class FakeAsyncClient:
        def __init__(self, *args, **kwargs):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def get(self, *args, **kwargs):
            return SimpleNamespace(
                status_code=200,
                json=lambda: (_ for _ in ()).throw(ValueError("invalid JSON")),
            )

    monkeypatch.setattr("app.api.combination_details.httpx.AsyncClient", FakeAsyncClient)
    settings = Settings(
        _env_file=None,
        db_password="test-only",
        order_service_url="http://order-service:8086",
        internal_key="test-only",
    )
    request = SimpleNamespace(
        app=SimpleNamespace(state=SimpleNamespace(combination_settings=settings))
    )
    assert await order_saved_status(request, "user-1", "cmb-1", True) is True


@pytest.mark.asyncio
@pytest.mark.parametrize("body", [None, [], {}])
async def test_saved_status_non_object_or_empty_200_uses_fallback(monkeypatch, body):
    class FakeAsyncClient:
        def __init__(self, *args, **kwargs):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def get(self, *args, **kwargs):
            return SimpleNamespace(status_code=200, json=lambda: body)

    monkeypatch.setattr("app.api.combination_details.httpx.AsyncClient", FakeAsyncClient)
    settings = Settings(
        _env_file=None,
        db_password="test-only",
        order_service_url="http://order-service:8086",
        internal_key="test-only",
    )
    request = SimpleNamespace(
        app=SimpleNamespace(state=SimpleNamespace(combination_settings=settings))
    )
    assert await order_saved_status(request, "user-1", "cmb-1", True) is True


@pytest.mark.asyncio
@pytest.mark.parametrize("error_code, expected", [
    ("MY_COMBINATION_NOT_FOUND", False),
    ("ENDPOINT_NOT_FOUND", True),
])
async def test_saved_status_404_distinguishes_deleted_from_endpoint_error(
    monkeypatch, error_code, expected,
):
    calls = 0

    class FakeAsyncClient:
        def __init__(self, *args, **kwargs):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return None

        async def get(self, *args, **kwargs):
            nonlocal calls
            calls += 1
            return SimpleNamespace(
                status_code=404,
                json=lambda: {
                    "success": False,
                    "data": None,
                    "error": {"code": error_code, "message": "not found"},
                },
            )

    monkeypatch.setattr("app.api.combination_details.httpx.AsyncClient", FakeAsyncClient)
    settings = Settings(
        _env_file=None,
        db_password="test-only",
        order_service_url="http://order-service:8086",
        internal_key="test-only",
    )
    request = SimpleNamespace(
        app=SimpleNamespace(state=SimpleNamespace(combination_settings=settings))
    )
    assert await order_saved_status(request, "user-1", "cmb-1", True) is expected
    assert calls == 1
