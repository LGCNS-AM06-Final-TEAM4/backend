"""WBS 3.4.1 regression tests: ORD-I03 purchase history & CMB-012 title sync."""

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.api.combination_details import current_products
from app.core.config import Settings
from app.core.database import get_db
from app.main import create_app
from app.models.combination import Combination, CombinationOutbox
from app.services.combination_editor import format_utc_seconds, store_completed_combination
from tests.test_combination_items import make_shop, product


def _start_loopback_server(rows: dict[str, dict], bought_ids: set[str], internal_key: str):
    """Run a real local TCP HTTP server implementing Catalog + Order ORD-I03 contracts."""
    recorded: list[dict] = []

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format, *args):
            return

        def _send_json(self, status: int, payload: dict) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            parsed = urlsplit(self.path)
            params = {k: v[0] for k, v in parse_qs(parsed.query).items()}
            recorded.append(
                {
                    "method": "GET",
                    "path": parsed.path,
                    "params": params,
                    "internal_key": self.headers.get("X-Internal-Key"),
                }
            )
            if self.headers.get("X-Internal-Key") != internal_key:
                self._send_json(
                    401,
                    {"success": False, "data": None, "error": {"code": "UNAUTHORIZED"}},
                )
                return
            if parsed.path == "/internal/v1/products/candidates":
                items = [
                    row
                    for row in rows.values()
                    if row["categoryId"] == params.get("categoryId")
                ]
                self._send_json(200, {"success": True, "data": {"items": items}, "error": None})
                return
            if "/my-combinations/by-combination/" in parsed.path:
                self._send_json(
                    404,
                    {
                        "success": False,
                        "data": None,
                        "error": {
                            "code": "MY_COMBINATION_NOT_FOUND",
                            "message": "내 조합을 찾을 수 없어요.",
                        },
                    },
                )
                return
            self._send_json(404, {"success": False, "data": None, "error": {"code": "NOT_FOUND"}})

        def do_POST(self):
            parsed = urlsplit(self.path)
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            recorded.append(
                {
                    "method": "POST",
                    "path": parsed.path,
                    "body": body,
                    "internal_key": self.headers.get("X-Internal-Key"),
                }
            )
            if self.headers.get("X-Internal-Key") != internal_key:
                self._send_json(
                    401,
                    {"success": False, "data": None, "error": {"code": "UNAUTHORIZED"}},
                )
                return
            if parsed.path == "/internal/v1/products/batch":
                ids = body["productIds"]
                self._send_json(
                    200,
                    {
                        "success": True,
                        "data": {
                            "items": [rows[pid] for pid in ids if pid in rows],
                            "notFoundIds": [pid for pid in ids if pid not in rows],
                        },
                        "error": None,
                    },
                )
                return
            if parsed.path.endswith("/purchased-products/check"):
                ids = body["productIds"]
                # Reverse item order to verify combination-service maps by productId
                # while preserving Catalog's candidate ranking order.
                items = [
                    {
                        "productId": pid,
                        "purchased": pid in bought_ids,
                        "lastPurchasedAt": "2026-12-20T09:15:00Z" if pid in bought_ids else None,
                    }
                    for pid in reversed(ids)
                ]
                self._send_json(200, {"success": True, "data": {"items": items}, "error": None})
                return
            self._send_json(404, {"success": False, "data": None, "error": {"code": "NOT_FOUND"}})

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    host, port = server.server_address
    return server, thread, f"http://{host}:{port}", recorded


def test_alternatives_ord_i03_real_http_loopback_roundtrip(engine, completed):
    calculation, context, products = completed
    with Session(engine) as db:
        store_completed_combination(db, "user-1", calculation, context, products)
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
            "alt-1": product("alt-1", category="rice", discount_price=900, price=1100),
            "alt-2": product("alt-2", category="rice", discount_price=1200, price=1400),
            "alt-3": product("alt-3", category="rice", discount_price=1500, price=1700),
        }
    )

    server, thread, base_url, recorded = _start_loopback_server(
        rows, bought_ids={"alt-2"}, internal_key="loopback-secret"
    )
    try:
        settings = Settings(
            _env_file=None,
            db_password="test-only",
            trust_gateway=True,
            internal_key="loopback-secret",
            catalog_service_url=base_url,
            order_service_url=base_url,
        )
        app = create_app(settings)

        def database():
            with Session(engine) as db:
                yield db

        app.dependency_overrides[get_db] = database
        with TestClient(app, headers={"X-User-Id": "user-1"}) as client:
            res = client.get(
                f"/api/v1/combinations/{context.combinationId}/items/item-rice/alternatives",
                params={"sort": "POPULAR", "size": 10},
            )

        assert res.status_code == 200, res.text
        data = res.json()["data"]
        assert [c["productId"] for c in data["candidates"]] == ["alt-1", "alt-2", "alt-3"]
        assert [c["purchasedBefore"] for c in data["candidates"]] == [False, True, False]
        assert [c["popularBadge"] for c in data["candidates"]] == [True, True, True]
        assert [c["priceDiff"] for c in data["candidates"]] == [-100, 200, 500]

        order_calls = [c for c in recorded if c["path"].endswith("/purchased-products/check")]
        assert len(order_calls) == 1
        assert order_calls[0]["method"] == "POST"
        assert order_calls[0]["path"] == "/internal/v1/users/user-1/purchased-products/check"
        assert order_calls[0]["internal_key"] == "loopback-secret"
        assert order_calls[0]["body"] == {"productIds": ["alt-1", "alt-2", "alt-3"]}
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


@pytest.mark.parametrize("mode, expected_flags", [
    ("none", [False, False, False, False]),
    ("all", [True, True, True, True]),
])
def test_alternatives_ord_i03_all_false_and_all_true(engine, completed, monkeypatch, mode, expected_flags):
    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/purchased-products/check"):
                req_ids = json.loads(request.content)["productIds"]
                purchased = mode == "all"
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [
                                {
                                    "productId": pid,
                                    "purchased": purchased,
                                    "lastPurchasedAt": "2026-12-20T09:15:00Z" if purchased else None,
                                }
                                for pid in req_ids
                            ]
                        },
                        "error": None,
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as client:
        res = client.get(url + "/items/item-rice/alternatives?sort=POPULAR")
        assert res.status_code == 200, res.text
        candidates = res.json()["data"]["candidates"]
        assert [c["productId"] for c in candidates] == ["pop1", "pop2", "pop3", "pop4"]
        assert [c["purchasedBefore"] for c in candidates] == expected_flags


def test_alternatives_ord_i03_max_size_30_stays_within_order_limit(engine, completed, monkeypatch):
    extra = {
        f"cand-{i:02d}": product(f"cand-{i:02d}", category="rice", discount_price=900 + i * 10)
        for i in range(1, 36)
    }
    captured_ids: list[str] = []

    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/candidates") and "categoryId" in request.url.params:
                return httpx.Response(
                    200,
                    json={"success": True, "data": {"items": [rows[f"cand-{i:02d}"] for i in range(1, 36)]}},
                )
            if request.url.path.endswith("/purchased-products/check"):
                req_ids = json.loads(request.content)["productIds"]
                captured_ids.extend(req_ids)
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [
                                {
                                    "productId": pid,
                                    "purchased": int(pid.split("-")[1]) % 2 == 0,
                                    "lastPurchasedAt": (
                                        "2026-12-20T09:15:00Z"
                                        if int(pid.split("-")[1]) % 2 == 0
                                        else None
                                    ),
                                }
                                for pid in req_ids
                            ]
                        },
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(
        engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom
    )
    with TestClient(app, headers={"X-User-Id": "me"}) as client:
        res = client.get(url + "/items/item-rice/alternatives?sort=POPULAR&size=30")
        assert res.status_code == 200, res.text
        candidates = res.json()["data"]["candidates"]
        assert len(candidates) == 30
        assert len(captured_ids) == 30
        assert len(captured_ids) <= 100
        assert [c["purchasedBefore"] for c in candidates[:4]] == [False, True, False, True]


@pytest.mark.parametrize("status_code, error_code", [
    (401, "UNAUTHORIZED"),
    (403, "FORBIDDEN"),
])
def test_alternatives_ord_i03_401_and_403_fail_closed_without_retry(
    engine, completed, monkeypatch, status_code, error_code
):
    order_calls = 0

    def custom(rows, calls, default_handle):
        def handle(request):
            nonlocal order_calls
            if request.url.path.endswith("/purchased-products/check"):
                order_calls += 1
                return httpx.Response(
                    status_code,
                    json={
                        "success": False,
                        "data": None,
                        "error": {"code": error_code, "message": "denied"},
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as client:
        res = client.get(url + "/items/item-rice/alternatives?sort=PRICE_ASC")
        assert res.status_code == 503
        assert res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"
    assert order_calls == 1


@pytest.mark.parametrize("bad_response", [
    # Unexpected productId in response
    httpx.Response(
        200,
        json={
            "success": True,
            "data": {"items": [{"productId": "unexpected", "purchased": True}]},
        },
    ),
    # Non-dict item in items list
    httpx.Response(200, json={"success": True, "data": {"items": ["new"]}}),
    # Integer 1 instead of strict bool
    httpx.Response(
        200,
        json={"success": True, "data": {"items": [{"productId": "new", "purchased": 1}]}},
    ),
    # success=False with HTTP 200
    httpx.Response(200, json={"success": False, "data": {"items": []}}),
    # Non-JSON payload
    httpx.Response(200, content=b"not-json"),
])
def test_alternatives_ord_i03_strict_schema_validation_fails_503(
    engine, completed, monkeypatch, bad_response
):
    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/purchased-products/check"):
                return bad_response
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as client:
        res = client.get(url + "/items/item-rice/alternatives?sort=PRICE_ASC")
        assert res.status_code == 503
        assert res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"


@pytest.mark.asyncio
async def test_title_validation_boundaries_and_surrounding_whitespace(engine, completed):
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()

    app = create_app(
        Settings(
            _env_file=None,
            db_password="test-only",
            trust_gateway=True,
            internal_key="internal-test",
        )
    )

    def database():
        with Session(engine) as db:
            yield db

    class Products:
        async def current(self, context, owner, reviews):
            return completed[2]

    app.dependency_overrides[get_db] = database
    app.dependency_overrides[current_products] = lambda: Products()
    path = f"/api/v1/combinations/{completed[1].combinationId}"

    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
        headers={"X-User-Id": "user-1"},
    ) as client:
        # Surrounding whitespace is rejected without silent trimming
        for bad_title in (" 앞공백", "뒤공백 ", "\t탭공백", ""):
            res = await client.patch(path, headers={"If-Match": "1"}, json={"title": bad_title})
            assert res.status_code == 400
            assert res.json()["error"]["code"] == "VALIDATION_ERROR"

        # 1-char minimum boundary succeeds
        min_res = await client.patch(path, headers={"If-Match": "1"}, json={"title": "가"})
        assert min_res.status_code == 200
        assert min_res.json()["data"]["title"] == "가"
        assert min_res.json()["data"]["version"] == 2

        # 255-char maximum boundary succeeds
        max_title = "가" * 255
        max_res = await client.patch(path, headers={"If-Match": "2"}, json={"title": max_title})
        assert max_res.status_code == 200
        assert max_res.json()["data"]["title"] == max_title
        assert max_res.json()["data"]["version"] == 3

        detail = await client.get(path)
        assert detail.status_code == 200
        assert detail.json()["data"]["title"] == max_title
        assert detail.json()["data"]["version"] == 3


@pytest.mark.asyncio
async def test_title_rename_syncs_detail_snapshot_evt005_and_post_save_flow(
    engine, completed, monkeypatch
):
    with Session(engine) as db:
        store_completed_combination(db, "user-1", *completed)
        db.commit()

    app = create_app(
        Settings(
            _env_file=None,
            db_password="test-only",
            trust_gateway=True,
            internal_key="internal-test",
            order_service_url="http://order-service:8086",
        )
    )

    def database():
        with Session(engine) as db:
            yield db

    class Products:
        async def current(self, context, owner, reviews):
            return completed[2]

    order_saved = {"value": False, "status": "DRAFT", "version": 1, "saved_state_at": None}
    real_async_client = httpx.AsyncClient

    def order_handler(request: httpx.Request) -> httpx.Response:
        assert request.headers.get("X-Internal-Key") == "internal-test"
        return httpx.Response(
            200,
            json={
                "success": True,
                "data": {
                    "savedCombinationId": "sc-1",
                    "saved": order_saved["value"],
                    "status": order_saved["status"],
                    "version": order_saved["version"],
                    "savedStateAt": order_saved["saved_state_at"],
                },
                "error": None,
            },
        )

    monkeypatch.setattr(
        "app.api.combination_details.httpx.AsyncClient",
        lambda **kwargs: real_async_client(
            transport=httpx.MockTransport(order_handler), **kwargs
        ),
    )

    app.dependency_overrides[get_db] = database
    app.dependency_overrides[current_products] = lambda: Products()

    cid = completed[1].combinationId
    path = f"/api/v1/combinations/{cid}"
    snapshot_path = f"/internal/v1/combinations/{cid}/snapshot"

    async with real_async_client(
        transport=httpx.ASGITransport(app=app),
        base_url="http://test",
    ) as client:
        # 1. CMB-012 title rename (v1 -> v2)
        renamed = await client.patch(
            path,
            headers={"X-User-Id": "user-1", "If-Match": "1"},
            json={"title": "캠핑 바비큐 조합"},
        )
        assert renamed.status_code == 200, renamed.text
        renamed_data = renamed.json()["data"]
        assert renamed_data["title"] == "캠핑 바비큐 조합"
        assert renamed_data["version"] == 2

        # 2. Immediate CMB-011 detail & CMB-I01 snapshot reflect new title and version
        detail_v2 = await client.get(path, headers={"X-User-Id": "user-1"})
        assert detail_v2.status_code == 200
        assert detail_v2.json()["data"]["title"] == "캠핑 바비큐 조합"
        assert detail_v2.json()["data"]["version"] == 2
        assert detail_v2.json()["data"]["draftSavedAt"] == renamed_data["draftSavedAt"]
        assert detail_v2.json()["data"]["saved"] is False

        snap_v2 = await client.get(
            snapshot_path,
            params={"userId": "user-1"},
            headers={"X-Internal-Key": "internal-test"},
        )
        assert snap_v2.status_code == 200
        assert snap_v2.json()["data"]["title"] == "캠핑 바비큐 조합"
        assert snap_v2.json()["data"]["version"] == 2

        # 3. CMB-018 save at v2 + idempotent replay + mismatch check
        save_key = str(uuid4())
        save_headers = {
            "X-User-Id": "user-1",
            "If-Match": "2",
            "Idempotency-Key": save_key,
        }
        saved = await client.put(path + "/saved", headers=save_headers, json={"saved": True})
        assert saved.status_code == 200
        replay = await client.put(path + "/saved", headers=save_headers, json={"saved": True})
        assert replay.status_code == 200
        assert replay.json() == saved.json()
        mismatch = await client.put(
            path + "/saved",
            headers={**save_headers, "If-Match": "3"},
            json={"saved": True},
        )
        assert mismatch.status_code == 422
        assert mismatch.json()["error"]["code"] == "COMMAND_PAYLOAD_MISMATCH"

        # Simulate Order consuming EVT-005 SAVE
        order_saved.update(
            value=True,
            status="SAVED",
            version=2,
            saved_state_at="2026-12-29T00:00:00Z",
        )

        # 4. Post-save CMB-012 title rename (v2 -> v3)
        post_save_rename = await client.patch(
            path,
            headers={"X-User-Id": "user-1", "If-Match": "2"},
            json={"title": "주말 캠핑 최종 조합"},
        )
        assert post_save_rename.status_code == 200, post_save_rename.text
        assert post_save_rename.json()["data"]["title"] == "주말 캠핑 최종 조합"
        assert post_save_rename.json()["data"]["version"] == 3

        # 5. Stale If-Match retry rejected with 409; other user rejected with 403
        stale = await client.patch(
            path,
            headers={"X-User-Id": "user-1", "If-Match": "2"},
            json={"title": "충돌 시도"},
        )
        assert stale.status_code == 409
        assert stale.json()["error"]["code"] == "VERSION_CONFLICT"

        forbidden = await client.patch(
            path,
            headers={"X-User-Id": "user-2", "If-Match": "3"},
            json={"title": "타인 수정"},
        )
        assert forbidden.status_code == 403
        assert forbidden.json()["error"]["code"] == "FORBIDDEN"

        # 6. CMB-011 detail & CMB-I01 snapshot stay consistent at v3 with saved=True
        detail_v3 = await client.get(path, headers={"X-User-Id": "user-1"})
        assert detail_v3.status_code == 200
        assert detail_v3.json()["data"]["title"] == "주말 캠핑 최종 조합"
        assert detail_v3.json()["data"]["version"] == 3
        assert detail_v3.json()["data"]["saved"] is True

        snap_v3 = await client.get(
            snapshot_path,
            params={"userId": "user-1"},
            headers={"X-Internal-Key": "internal-test"},
        )
        assert snap_v3.status_code == 200
        assert snap_v3.json()["data"]["title"] == "주말 캠핑 최종 조합"
        assert snap_v3.json()["data"]["version"] == 3

    # 7. Outbox EVT-005 events match title/version/items at every transition & preserve save timestamp
    with Session(engine) as db:
        row = db.get(Combination, cid)
        assert row.version == 3
        assert row.context["title"] == "주말 캠핑 최종 조합"
        assert row.context["saved"] is True
        assert row.last_save_occurred_at is not None

        events = sorted(
            db.scalars(select(CombinationOutbox)).all(),
            key=lambda e: (e.aggregate_revision, 0 if e.payload["action"] == "DRAFT" else 1),
        )
        assert [(e.payload["action"], e.aggregate_revision, e.payload["title"]) for e in events] == [
            ("DRAFT", 1, completed[1].title),
            ("DRAFT", 2, "캠핑 바비큐 조합"),
            ("SAVE", 2, "캠핑 바비큐 조합"),
            ("DRAFT", 3, "주말 캠핑 최종 조합"),
        ]
        save_event = next(e for e in events if e.payload["action"] == "SAVE")
        assert format_utc_seconds(row.last_save_occurred_at) == save_event.payload["occurredAt"]
        assert events[-1].payload["items"] == snap_v3.json()["data"]["items"]
