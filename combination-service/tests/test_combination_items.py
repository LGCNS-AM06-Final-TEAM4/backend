import asyncio
import json
from contextvars import ContextVar
from unittest.mock import Mock

import httpx
import pytest
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, select
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from app.api.combination_details import current_products
from app.core.config import Settings
from app.core.database import Base, get_db
from app.main import create_app
from app.models.combination import Combination, CombinationGenerationCommand, CombinationOutbox
from app.models.shopping import Shopping
from app.schemas.combination_detail import RecommendationGeneration, SideReason
from app.services.combination_editor import store_completed_combination
from app.services.combination_products import CatalogProducts
from app.services.generation_samples import SampleProducts


def product(
    pid,
    category="rice",
    sold=False,
    *,
    discount_price=800,
    price=1300,
    name=None,
    allergens=None,
    ingredients=None,
    category_path=None,
    sale_status=None,
):
    return {
        "productId": pid,
        "name": name or pid,
        "price": price,
        "discountPrice": discount_price,
        "soldOut": sold,
        "saleStatus": sale_status or ("SOLD_OUT" if sold else "ON_SALE"),
        "brand": "가상",
        "imageUrls": [],
        "categoryId": category,
        "categoryPath": category_path if category_path is not None else ([category] if category else []),
        "reviewCount": 10,
        "rating": 4.2,
        "allergens": allergens or [],
        "ingredients": ingredients if ingredients is not None else ([{"name": "우유"}] if pid == "milk" else []),
    }


def make_shop(
    engine,
    completed,
    monkeypatch,
    *,
    extra_rows=None,
    order_service_url="http://order",
    generation_profile=None,
    shopping_payload=None,
    side_reasons=False,
    generation_sample_data=False,
    custom_handler=None,
):
    calculation, context, products = completed
    products = list(products)
    products[0] = products[0].model_copy(update={"warnings": ["ALLERGY"]})
    if side_reasons:
        context = context.model_copy(
            update={
                "sideRecommendations": [
                    SideReason(
                        itemId="item-side",
                        kind="SNACK",
                        reasonMessage="기본 추천 이유입니다.",
                        basis="PAIRING",
                        matchedPreferences=[],
                    )
                ],
                "recommendationGeneration": RecommendationGeneration(
                    provider="MOCK", model="mock-model", promptVersion="lab-side-reasons-v1"
                ),
            }
        )
    with Session(engine) as db:
        store_completed_combination(db, "me", calculation, context, products)
        if generation_profile is not None:
            db.add(
                CombinationGenerationCommand(
                    id=context.combinationId,
                    payload={"profile": generation_profile},
                )
            )
        if shopping_payload is not False:
            db.add(
                Shopping(
                    id=calculation["requestId"],
                    owner="me",
                    expires=9999999999,
                    payload=(
                        shopping_payload
                        if shopping_payload is not None
                        else {"conditions": {"allergens": ["우유"], "excludes": ["우유"]}}
                    ),
                )
            )
        db.commit()

    rows = {
        p.productId: product(
            p.productId,
            category="snack" if p.productId == "0003001" else "rice",
            category_path=["간식"] if p.productId == "0003001" else ["rice"],
            discount_price=p.discountPrice,
            price=p.price,
        )
        for p in products
    }
    rows.update(
        new=product("new", category="rice", discount_price=800),
        new_side=product("new_side", category="snack", category_path=["간식"], discount_price=700),
        milk=product("milk", category="drink", category_path=["음료"], discount_price=800),
        safe_side=product(
            "safe_side",
            category="drink",
            category_path=["음료"],
            discount_price=900,
            ingredients=[],
        ),
        safe_main=product("safe_main", category="rice", discount_price=1200, ingredients=[]),
        out=product("out", category="rice", sold=True),
        out_side=product("out_side", category="drink", category_path=["음료"], sold=True),
        peanut_rice=product(
            "peanut_rice",
            category="rice",
            discount_price=950,
            allergens=[{"allergenCode": "PEANUT", "relationType": "CONTAINS"}],
        ),
        free_peanut_rice=product(
            "free_peanut_rice",
            category="rice",
            discount_price=950,
            allergens=[{"allergenCode": "PEANUT", "relationType": "FREE"}],
        ),
        cilantro_rice=product(
            "cilantro_rice",
            category="rice",
            discount_price=1000,
            name="고수 볶음밥",
        ),
        pop1=product("pop1", category="rice", discount_price=700),
        pop2=product("pop2", category="rice", discount_price=1000),
        pop3=product("pop3", category="rice", discount_price=1500),
        pop4=product("pop4", category="rice", discount_price=1800),
    )
    if extra_rows:
        rows.update(extra_rows)

    calls = []

    def default_handle(request):
        calls.append((request.method, request.url.path, dict(request.url.params)))
        path = request.url.path
        if path.endswith("/search"):
            assert request.headers["X-User-Id"] == "me"
            keyword = request.url.params.get("keyword")
            cursor = request.url.params.get("cursor")
            if keyword == "empty":
                return httpx.Response(
                    200,
                    json={"success": True, "data": {"items": [], "nextCursor": None, "hasNext": False}},
                )
            if keyword == "mixed":
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [rows["safe_main"], rows["milk"], rows["out_side"]],
                            "nextCursor": None,
                            "hasNext": False,
                        },
                    },
                )
            if cursor == "more":
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {"items": [rows["safe_side"]], "nextCursor": None, "hasNext": False},
                    },
                )
            return httpx.Response(
                200,
                json={
                    "success": True,
                    "data": {"items": [rows["milk"]], "nextCursor": "more", "hasNext": True},
                },
            )
        assert request.headers["X-Internal-Key"] == "secret"
        if path.endswith("/batch"):
            ids = json.loads(request.content)["productIds"]
            data = {
                "items": [rows[i] for i in ids if i in rows],
                "notFoundIds": [i for i in ids if i not in rows],
            }
        elif path.endswith("/candidates"):
            if "ingredient" in request.url.params:
                data = {"items": []}
            else:
                sort = request.url.params["sort"]
                if sort == "POPULAR":
                    candidate_ids = ["0001002", "out", "safe_side", "pop1", "pop2", "pop3", "pop4"]
                else:
                    candidate_ids = ["0001002", "new", "out"]
                data = {"items": [rows[pid] for pid in candidate_ids if pid in rows]}
        elif path == "/internal/v1/users/me/purchased-products/check":
            requested_ids = json.loads(request.content)["productIds"]
            bought_ids = {"new", "pop2"}
            data = {
                "items": [
                    {
                        "productId": pid,
                        "purchased": pid in bought_ids,
                        "lastPurchasedAt": "2026-12-18T06:27:42Z" if pid in bought_ids else None,
                    }
                    for pid in requested_ids
                ]
            }
        elif "/my-combinations/by-combination/" in path:
            data = {"saved": False}
        else:
            raise AssertionError(path)
        return httpx.Response(200, json={"success": True, "data": data})

    handler = custom_handler(rows, calls, default_handle) if custom_handler else default_handle
    real = httpx.AsyncClient
    monkeypatch.setattr(
        httpx,
        "AsyncClient",
        lambda **kw: real(**kw) if "transport" in kw else real(transport=httpx.MockTransport(handler), **kw),
    )
    settings = Settings(
        _env_file=None,
        db_password="test",
        trust_gateway=True,
        internal_key="secret",
        order_service_url=order_service_url,
        generation_sample_data=generation_sample_data,
    )
    app = create_app(settings)

    def session():
        with Session(engine) as db:
            yield db

    async def provider():
        async with httpx.AsyncClient(base_url="http://catalog") as client:
            catalog = CatalogProducts(client, "secret")
            yield SampleProducts(catalog) if settings.generation_sample_data else catalog

    app.dependency_overrides[get_db] = session
    app.dependency_overrides[current_products] = provider
    return app, "/api/v1/combinations/" + context.combinationId, rows, calls


@pytest.fixture
def shop(engine, completed, monkeypatch):
    app, url, _, _ = make_shop(engine, completed, monkeypatch)
    with TestClient(app, headers={"X-User-Id": "me", "If-Match": "1"}) as c:
        yield c, url


def test_reads(shop):
    c, url = shop
    data = c.get(url + "/items/item-rice/alternatives?sort=PRICE_ASC").json()["data"]
    assert data["current"] == {"productId": "0001002", "name": "0001002", "price": 1000}
    assert [p["productId"] for p in data["candidates"]] == ["new"]
    assert data["candidates"][0]["purchasedBefore"] is True
    assert data["candidates"][0]["popularBadge"] is False
    assert data["candidates"][0]["priceDiff"] == -200

    pop = c.get(url + "/items/item-rice/alternatives?sort=POPULAR").json()["data"]
    assert [p["productId"] for p in pop["candidates"]] == ["pop1", "pop2", "pop3", "pop4"]
    assert [p["popularBadge"] for p in pop["candidates"]] == [True, True, True, False]
    assert [p["priceDiff"] for p in pop["candidates"]] == [-300, 0, 500, 800]
    assert [p["purchasedBefore"] for p in pop["candidates"]] == [False, True, False, False]

    data = c.get(url + "/addable-products?keyword=milk&section=SIDE&size=1").json()["data"]
    assert data["items"][0]["warnings"] == ["ALLERGY", "CANNOT_EAT"]
    assert data["items"][0]["allergyNames"] == ["우유"]
    assert data["nextCursor"] is not None and data["hasNext"] is True
    page2 = c.get(
        url + f"/addable-products?keyword=milk&section=SIDE&size=1&cursor={data['nextCursor']}"
    ).json()["data"]
    assert [i["productId"] for i in page2["items"]] == ["safe_side"]
    assert page2["nextCursor"] is None and page2["hasNext"] is False

    mixed = c.get(url + "/addable-products?keyword=mixed").json()["data"]
    assert [(i["productId"], i["soldOut"]) for i in mixed["items"]] == [
        ("safe_main", False),
        ("milk", False),
        ("out_side", True),
    ]
    main_only = c.get(url + "/addable-products?keyword=mixed&section=MAIN").json()["data"]
    assert [i["productId"] for i in main_only["items"]] == ["safe_main"]
    side_only = c.get(url + "/addable-products?keyword=mixed&section=SIDE").json()["data"]
    assert [i["productId"] for i in side_only["items"]] == ["milk", "out_side"]

    empty = c.get(url + "/addable-products?keyword=empty").json()["data"]
    assert empty == {"items": [], "nextCursor": None, "hasNext": False}

    for query in (
        "",
        "?keyword=%20",
        "?keyword=a&size=0",
        "?keyword=a&size=31",
        "?keyword=a&section=X",
        "?keyword=a&cursor=",
        "?keyword=a&cursor=%20",
        "?keyword=a&cursor=not-a-valid-cursor",
    ):
        assert c.get(url + "/addable-products" + query).status_code == 400
    for query in ("?sort=PRICE_DESC", "?size=0", "?size=31"):
        assert c.get(url + "/items/item-rice/alternatives" + query).status_code == 400


def test_all_edit_apis_work_with_sample_products(engine, completed, monkeypatch):
    app, url, _, _ = make_shop(engine, completed, monkeypatch, generation_sample_data=True)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        alternatives = c.get(url + "/items/item-rice/alternatives?sort=PRICE_ASC")
        assert alternatives.status_code == 200, alternatives.text

        replaced = c.put(
            url + "/items/item-rice/product",
            headers={"If-Match": "1"},
            json={"productId": "new"},
        )
        assert replaced.status_code == 200, replaced.text

        searched = c.get(url + "/addable-products?keyword=mixed")
        assert searched.status_code == 200, searched.text

        added = c.post(
            url + "/items",
            headers={"If-Match": "2"},
            json={"productId": "new_side", "section": "SIDE"},
        )
        assert added.status_code == 201, added.text

        excluded = c.patch(
            url + "/items/item-side",
            headers={"If-Match": "3"},
            json={"excluded": True},
        )
        assert excluded.status_code == 200, excluded.text


def test_alternatives_without_category_or_order_service(engine, completed, monkeypatch):
    app, url, _, calls = make_shop(
        engine,
        completed,
        monkeypatch,
        extra_rows={"0001002": product("0001002", category=None, discount_price=1000)},
        order_service_url="",
    )
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        res = c.get(url + "/items/item-rice/alternatives")
        assert res.status_code == 200
        assert res.json()["data"]["candidates"] == []
        assert not any(path.endswith(("/candidates", "/check")) for _, path, _ in calls)


def test_changes(shop, engine):
    c, url = shop
    r = c.put(url + "/items/item-rice/product", json={"productId": "new"})
    assert r.status_code == 200, r.text
    d = r.json()["data"]
    assert d["version"] == 2 and d["item"]["quantity"] == 3 and d["remainingWarningCount"] == 0
    r = c.post(
        url + "/items",
        json={"productId": "milk", "section": "SIDE", "quantity": 2},
        headers={"If-Match": "2"},
    )
    assert r.status_code == 201, r.text
    added = r.json()["data"]
    assert added["remainingWarningCount"] == 1 and added["totalAmount"] == d["totalAmount"] + 1600
    path = url + "/items/" + added["item"]["itemId"]
    for v, excluded in [(3, True), (4, False)]:
        result = c.patch(path, json={"excluded": excluded}, headers={"If-Match": str(v)}).json()[
            "data"
        ]
        assert result["remainingWarningCount"] == int(not excluded)
        assert result["itemCount"] == 4 - int(excluded)
        selected = c.get(url).json()["data"]["sliderLevel"]
        assert result["sliderLevels"][selected]["totalAmount"] == result["totalAmount"]
    with Session(engine) as db:
        events = list(
            db.scalars(select(CombinationOutbox).order_by(CombinationOutbox.aggregate_revision))
        )
        assert [e.aggregate_revision for e in events] == [1, 2, 3, 4, 5]
        assert all(e.payload["action"] == "DRAFT" for e in events)
        assert events[-1].payload["items"][-1]["quantity"] == 2
        assert len(events[-2].payload["items"]) == 3


def test_main_excluded_across_slider(shop):
    c, url = shop
    r = c.patch(url + "/items/item-rice", json={"excluded": True})
    assert r.status_code == 200 and r.json()["data"]["remainingWarningCount"] == 0
    r = c.patch(url, headers={"If-Match": "2"}, json={"sliderLevel": 0})
    assert r.status_code == 200 and "item-rice" not in r.json()["data"]["includedItemIds"]


def test_replace_side_clears_ai_recommendation_reason(engine, completed, monkeypatch):
    app, url, _, _ = make_shop(engine, completed, monkeypatch, side_reasons=True)
    with TestClient(app, headers={"X-User-Id": "me", "If-Match": "1"}) as c:
        before = c.get(url).json()["data"]
        assert len(before["sideRecommendations"]) == 1
        assert before["sliderLevels"][1]["reasonMessage"] == "기본 추천 이유입니다."
        replaced = c.put(url + "/items/item-side/product", json={"productId": "new_side"})
        assert replaced.status_code == 200, replaced.text
        assert replaced.json()["data"]["sliderLevels"][1]["reasonMessage"] is None
        after = c.get(url).json()["data"]
        assert after["sideRecommendations"] == []
        assert after["recommendationGeneration"] is None
        assert after["sliderLevels"][1]["reasonMessage"] is None
        assert after["sideItems"][0]["productId"] == "new_side"


def test_warning_resolution_and_recalculation_from_profile_and_conditions(
    engine, completed, monkeypatch
):
    app, url, _, _ = make_shop(
        engine,
        completed,
        monkeypatch,
        generation_profile={"allergyCodes": ["PEANUT"], "exclusions": ["고수"]},
        shopping_payload={"conditions": {"allergens": ["우유"], "excludes": ["오이"]}},
    )
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        # 1. Replace allergic rice with peanut allergen product -> warning persists via allergenCode
        r = c.put(
            url + "/items/item-rice/product",
            headers={"If-Match": "1"},
            json={"productId": "peanut_rice"},
        )
        assert r.status_code == 200, r.text
        assert r.json()["data"]["item"]["warnings"] == ["ALLERGY"]
        assert r.json()["data"]["item"]["allergyNames"] == ["땅콩"]
        assert r.json()["data"]["remainingWarningCount"] == 1

        # 2. Replace with relationType=FREE product -> allergy warning resolved (0 warnings)
        r = c.put(
            url + "/items/item-rice/product",
            headers={"If-Match": "2"},
            json={"productId": "free_peanut_rice"},
        )
        assert r.status_code == 200, r.text
        assert r.json()["data"]["item"]["warnings"] == []
        assert r.json()["data"]["item"]["allergyNames"] == []
        assert r.json()["data"]["remainingWarningCount"] == 0
        detail = c.get(url).json()["data"]
        assert all(i["warnings"] == [] for i in detail["mainItems"] + detail["sideItems"])
        assert all(i["allergyNames"] == [] for i in detail["mainItems"] + detail["sideItems"])

        # 3. Add product matching profile.exclusions ("고수") -> CANNOT_EAT warning counted
        r = c.post(
            url + "/items",
            headers={"If-Match": "3"},
            json={"productId": "cilantro_rice", "section": "MAIN", "quantity": 1},
        )
        assert r.status_code == 201, r.text
        added = r.json()["data"]
        assert added["item"]["warnings"] == ["CANNOT_EAT"]
        assert added["item"]["allergyNames"] == []
        assert added["remainingWarningCount"] == 1

        # 4. Exclude warned item -> remainingWarningCount drops to 0; restore -> returns to 1
        item_path = url + "/items/" + added["item"]["itemId"]
        r = c.patch(item_path, headers={"If-Match": "4"}, json={"excluded": True})
        assert r.status_code == 200 and r.json()["data"]["remainingWarningCount"] == 0
        r = c.patch(item_path, headers={"If-Match": "5"}, json={"excluded": False})
        assert r.status_code == 200 and r.json()["data"]["remainingWarningCount"] == 1


def test_auth_ownership_and_not_found_across_all_five_endpoints(engine, completed, monkeypatch):
    app, url, _, calls = make_shop(engine, completed, monkeypatch)
    missing_url = "/api/v1/combinations/missing-combination"
    endpoints = [
        ("get", "/items/item-rice/alternatives", None),
        ("get", "/addable-products?keyword=milk", None),
        ("put", "/items/item-rice/product", {"productId": "new"}),
        ("post", "/items", {"productId": "milk", "section": "SIDE"}),
        ("patch", "/items/item-rice", {"excluded": True}),
    ]
    with TestClient(app) as c:
        for method, suffix, body in endpoints:
            write_headers = {"If-Match": "1"} if method != "get" else {}
            # 401: missing / invalid / duplicate X-User-Id
            for headers in (
                {**write_headers},
                {**write_headers, "X-User-Id": "bad,user"},
            ):
                res = c.request(method, url + suffix, headers=headers, json=body)
                assert res.status_code == 401 and res.json()["error"]["code"] == "UNAUTHORIZED"
            # 403: another user
            res = c.request(
                method, url + suffix, headers={**write_headers, "X-User-Id": "other"}, json=body
            )
            assert res.status_code == 403 and res.json()["error"]["code"] == "FORBIDDEN"
            # 404: nonexistent combination
            res = c.request(
                method,
                missing_url + suffix,
                headers={**write_headers, "X-User-Id": "me"},
                json=body,
            )
            assert res.status_code == 404 and res.json()["error"]["code"] == "COMBINATION_NOT_FOUND"

        # 404 ITEM_NOT_FOUND on item-scoped endpoints
        for method, suffix, body in [
            ("get", "/items/missing-item/alternatives", None),
            ("put", "/items/missing-item/product", {"productId": "new"}),
            ("patch", "/items/missing-item", {"excluded": True}),
        ]:
            headers = {"X-User-Id": "me", **({"If-Match": "1"} if method != "get" else {})}
            res = c.request(method, url + suffix, headers=headers, json=body)
            assert res.status_code == 404 and res.json()["error"]["code"] == "ITEM_NOT_FOUND"

    # None of these rejected requests should call Catalog or Order
    assert calls == []


def test_duplicate_sold_out_and_validation_boundaries(shop, engine):
    c, url = shop
    cases = [
        # Sold-out on replace & add
        ("put", "/items/item-rice/product", {"productId": "out"}, 409, "PRODUCT_SOLD_OUT"),
        ("post", "/items", {"productId": "out", "section": "MAIN"}, 409, "PRODUCT_SOLD_OUT"),
        ("post", "/items", {"productId": "out_side", "section": "SIDE"}, 409, "PRODUCT_SOLD_OUT"),
        # Duplicate on replace (self and sibling) & add
        ("put", "/items/item-rice/product", {"productId": "0001002"}, 409, "ALREADY_IN_COMBINATION"),
        ("put", "/items/item-rice/product", {"productId": "0002001"}, 409, "ALREADY_IN_COMBINATION"),
        ("post", "/items", {"productId": "0001002", "section": "MAIN"}, 409, "ALREADY_IN_COMBINATION"),
        # Category / section mismatch
        ("put", "/items/item-rice/product", {"productId": "milk"}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "milk", "section": "MAIN"}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "safe_main", "section": "SIDE"}, 400, "VALIDATION_ERROR"),
        # Quantity boundaries on CMB-016
        ("post", "/items", {"productId": "milk", "section": "SIDE", "quantity": 0}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "milk", "section": "SIDE", "quantity": -1}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "milk", "section": "SIDE", "quantity": 100}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "milk", "section": "SIDE", "quantity": True}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "milk", "section": "SIDE", "quantity": 1.5}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "milk", "section": "SIDE", "quantity": "2"}, 400, "VALIDATION_ERROR"),
        # Empty / malformed / extra-field payloads
        ("put", "/items/item-rice/product", {}, 400, "VALIDATION_ERROR"),
        ("put", "/items/item-rice/product", {"productId": " "}, 400, "VALIDATION_ERROR"),
        ("put", "/items/item-rice/product", {"productId": "new", "extra": 1}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "milk"}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "milk", "section": "INVALID"}, 400, "VALIDATION_ERROR"),
        ("post", "/items", {"productId": "milk", "section": "SIDE", "extra": 1}, 400, "VALIDATION_ERROR"),
        ("patch", "/items/item-rice", {}, 400, "VALIDATION_ERROR"),
        ("patch", "/items/item-rice", {"excluded": None}, 400, "VALIDATION_ERROR"),
        ("patch", "/items/item-rice", {"excluded": 1}, 400, "VALIDATION_ERROR"),
        ("patch", "/items/item-rice", {"excluded": "true"}, 400, "VALIDATION_ERROR"),
        ("patch", "/items/item-rice", {"excluded": True, "extra": 1}, 400, "VALIDATION_ERROR"),
    ]
    for verb, path, data, status, code in cases:
        r = c.request(verb, url + path, json=data)
        assert r.status_code == status and r.json()["error"]["code"] == code, (verb, path, data, r.text)

    # Precondition & stale version across all 3 mutating endpoints
    for verb, path, data in [
        ("put", "/items/item-rice/product", {"productId": "new"}),
        ("post", "/items", {"productId": "milk", "section": "SIDE"}),
        ("patch", "/items/item-rice", {"excluded": True}),
    ]:
        for bad_if_match in ("", "0", "abc", "9999999999999999999"):
            r = c.request(verb, url + path, headers={"If-Match": bad_if_match}, json=data)
            assert r.status_code == 428 and r.json()["error"]["code"] == "PRECONDITION_REQUIRED"
        r = c.request(verb, url + path, headers={"If-Match": "2"}, json=data)
        assert r.status_code == 409 and r.json()["error"]["code"] == "VERSION_CONFLICT"

    with Session(engine) as db:
        assert db.scalar(select(Combination)).version == 1
        assert len(list(db.scalars(select(CombinationOutbox)))) == 1


def test_quantity_99_boundary_and_excluded_duplicate_rejection(shop):
    c, url = shop
    # Boundary quantity=99 succeeds
    r = c.post(
        url + "/items",
        headers={"If-Match": "1"},
        json={"productId": "safe_side", "section": "SIDE", "quantity": 99},
    )
    assert r.status_code == 201 and r.json()["data"]["item"]["quantity"] == 99

    # Exclude item-side, then try to add/replace with the excluded product's productId -> 409
    r = c.patch(url + "/items/item-side", headers={"If-Match": "2"}, json={"excluded": True})
    assert r.status_code == 200
    r = c.post(
        url + "/items",
        headers={"If-Match": "3"},
        json={"productId": "0003001", "section": "SIDE"},
    )
    assert r.status_code == 409 and r.json()["error"]["code"] == "ALREADY_IN_COMBINATION"
    r = c.put(
        url + "/items/item-rice/product",
        headers={"If-Match": "3"},
        json={"productId": "0003001"},
    )
    assert r.status_code == 409 and r.json()["error"]["code"] == "ALREADY_IN_COMBINATION"


def test_cannot_exclude_last_remaining_active_item(shop, engine):
    c, url = shop
    # Active initially: item-rice, item-chicken, item-side (3 active)
    assert c.patch(url + "/items/item-side", headers={"If-Match": "1"}, json={"excluded": True}).status_code == 200
    assert c.patch(url + "/items/item-rice", headers={"If-Match": "2"}, json={"excluded": True}).status_code == 200
    # Only item-chicken remains active -> excluding it must fail so combination never becomes empty
    last = c.patch(url + "/items/item-chicken", headers={"If-Match": "3"}, json={"excluded": True})
    assert last.status_code == 400 and last.json()["error"]["code"] == "VALIDATION_ERROR"
    with Session(engine) as db:
        row = db.scalar(select(Combination))
        assert row.version == 3
        events = list(db.scalars(select(CombinationOutbox).order_by(CombinationOutbox.aggregate_revision)))
        assert [e.aggregate_revision for e in events] == [1, 2, 3]
        assert all(len(e.payload["items"]) >= 1 for e in events)


def test_product_becomes_sold_out_between_lookup_and_current(engine, completed, monkeypatch):
    batch_calls = 0

    def custom(rows, calls, default_handle):
        def handle(request):
            nonlocal batch_calls
            if request.url.path.endswith("/batch"):
                batch_calls += 1
                ids = json.loads(request.content)["productIds"]
                if "new" in ids and len(ids) > 1:
                    # Second batch call (live catalog.current): "new" flipped to sold out
                    flipped = dict(rows["new"], soldOut=True, saleStatus="SOLD_OUT")
                    items = [flipped if i == "new" else rows[i] for i in ids if i in rows]
                    return httpx.Response(200, json={"success": True, "data": {"items": items, "notFoundIds": []}})
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me", "If-Match": "1"}) as c:
        res = c.put(url + "/items/item-rice/product", json={"productId": "new"})
        assert res.status_code == 409 and res.json()["error"]["code"] == "PRODUCT_SOLD_OUT"
        assert batch_calls >= 2
    with Session(engine) as db:
        assert db.scalar(select(Combination)).version == 1


@pytest.mark.parametrize(
    "verb, suffix, payload",
    [
        ("put", "/items/item-rice/product", {"productId": "new"}),
        ("post", "/items", {"productId": "milk", "section": "SIDE", "quantity": 1}),
        ("patch", "/items/item-rice", {"excluded": True}),
    ],
)
@pytest.mark.parametrize("failure_point", ["outbox", "commit"])
def test_rollback_on_persistence_failure(shop, engine, monkeypatch, verb, suffix, payload, failure_point):
    c, url = shop
    before = c.get(url).json()
    if failure_point == "outbox":
        monkeypatch.setattr(
            "app.services.combination_editor.append_draft_outbox",
            Mock(side_effect=SQLAlchemyError("outbox failure")),
        )
    else:
        monkeypatch.setattr(Session, "commit", Mock(side_effect=SQLAlchemyError("private SQL details")))

    res = c.request(verb, url + suffix, json=payload)
    assert res.status_code == 503
    assert res.json()["error"]["code"] == "SERVICE_UNAVAILABLE"
    assert "private SQL details" not in res.text
    assert "outbox failure" not in res.text

    with Session(engine) as db:
        row = db.scalar(select(Combination))
        assert row.version == 1
        assert len(list(db.scalars(select(CombinationOutbox)))) == 1
    assert c.get(url).json() == before


def test_catalog_failure_does_not_mutate(engine, completed, monkeypatch):
    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/batch"):
                return httpx.Response(503, json={"success": False})
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me", "If-Match": "1"}) as c:
        for verb, suffix, payload in [
            ("put", "/items/item-rice/product", {"productId": "new"}),
            ("post", "/items", {"productId": "milk", "section": "SIDE"}),
            ("patch", "/items/item-rice", {"excluded": True}),
        ]:
            res = c.request(verb, url + suffix, json=payload)
            assert res.status_code == 503 and res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"
    with Session(engine) as db:
        assert db.scalar(select(Combination)).version == 1
        assert len(list(db.scalars(select(CombinationOutbox)))) == 1


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "verb, suffix, payload, expected_ok",
    [
        ("PUT", "/items/item-rice/product", {"productId": "new"}, 200),
        ("POST", "/items", {"productId": "milk", "section": "SIDE", "quantity": 1}, 201),
        ("PATCH", "/items/item-rice", {"excluded": True}, 200),
    ],
)
async def test_concurrent_edits_optimistic_lock_and_db_connection_release(
    tmp_path, completed, monkeypatch, verb, suffix, payload, expected_ok
):
    race_engine = create_engine(
        f"sqlite:///{tmp_path / f'race-{verb}.sqlite'}",
        pool_size=1,
        max_overflow=0,
        pool_timeout=5.0,
    )
    Base.metadata.create_all(race_engine)
    try:
        active_session = ContextVar("item_edit_session")

        def custom(rows, calls, default_handle):
            async def slow_handle(request):
                assert not active_session.get().in_transaction()
                await asyncio.sleep(0.02)
                return default_handle(request)

            return slow_handle

        app, url, _, _ = make_shop(race_engine, completed, monkeypatch, custom_handler=custom)

        async def database():
            with Session(race_engine) as db:
                token = active_session.set(db)
                try:
                    yield db
                finally:
                    active_session.reset(token)

        app.dependency_overrides[get_db] = database

        # httpx.AsyncClient with ASGITransport passes through without MockTransport
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app=app),
            base_url="http://test",
        ) as client:
            async def call():
                return await client.request(
                    verb,
                    url + suffix,
                    headers={"X-User-Id": "me", "If-Match": "1"},
                    json=payload,
                )

            results = await asyncio.gather(*(call() for _ in range(6)))

        statuses = [r.status_code for r in results]
        assert statuses.count(expected_ok) == 1, statuses
        assert statuses.count(409) == 5, statuses
        assert all(
            r.json()["error"]["code"] == "VERSION_CONFLICT"
            for r in results
            if r.status_code == 409
        )
        assert race_engine.pool.checkedout() == 0
        with Session(race_engine) as db:
            assert db.scalar(select(Combination)).version == 2
            assert len(list(db.scalars(select(CombinationOutbox)))) == 2
    finally:
        race_engine.dispose()


def test_add_then_slider_change_and_replace_excluded_item(shop):
    c, url = shop
    # Add a side item, then switch sliderLevel 1 -> 0 -> 1; added item stays included in all levels
    added = c.post(
        url + "/items",
        headers={"If-Match": "1"},
        json={"productId": "safe_side", "section": "SIDE", "quantity": 1},
    )
    assert added.status_code == 201
    added_id = added.json()["data"]["item"]["itemId"]
    lvl0 = c.patch(url, headers={"If-Match": "2"}, json={"sliderLevel": 0})
    assert lvl0.status_code == 200
    assert added_id in lvl0.json()["data"]["includedItemIds"]
    assert "item-side" not in lvl0.json()["data"]["includedItemIds"]

    # Replace item-side while it is excluded (sliderLevel=0): stays excluded with updated product
    rep = c.put(
        url + "/items/item-side/product",
        headers={"If-Match": "3"},
        json={"productId": "new_side"},
    )
    assert rep.status_code == 200, rep.text
    assert rep.json()["data"]["item"]["productId"] == "new_side"
    detail = c.get(url).json()["data"]
    assert [i["productId"] for i in detail["excludedItems"]] == ["new_side"]


def test_search_malformed_cursor_and_missing_shopping_conditions(engine, completed, monkeypatch):
    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/search"):
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {"items": [rows["milk"]], "nextCursor": None, "hasNext": True},
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(
        engine,
        completed,
        monkeypatch,
        shopping_payload={},
        custom_handler=custom,
    )
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        res = c.get(url + "/addable-products?keyword=milk")
        assert res.status_code == 503 and res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"


def test_all_mains_excluded_blocks_empty_slider_level_zero(shop, engine):
    c, url = shop
    # Exclude both MAIN items while item-side stays active
    r1 = c.patch(url + "/items/item-rice", headers={"If-Match": "1"}, json={"excluded": True})
    assert r1.status_code == 200
    r2 = c.patch(url + "/items/item-chicken", headers={"If-Match": "2"}, json={"excluded": True})
    assert r2.status_code == 200
    levels = r2.json()["data"]["sliderLevels"]
    assert all(level["includedItemIds"] for level in levels)
    assert [level["level"] for level in levels] == [1]

    # Attempting to select sliderLevel 0 (would leave 0 active items) is rejected
    blocked = c.patch(url, headers={"If-Match": "3"}, json={"sliderLevel": 0})
    assert blocked.status_code == 400
    assert blocked.json()["error"]["code"] == "INVALID_SLIDER_LEVEL"

    with Session(engine) as db:
        row = db.scalar(select(Combination))
        assert row.version == 3
        events = list(db.scalars(select(CombinationOutbox).order_by(CombinationOutbox.aggregate_revision)))
        assert [e.aggregate_revision for e in events] == [1, 2, 3]
        assert all(len(e.payload["items"]) >= 1 for e in events)


def test_save_edit_and_select_level_block_empty_active_items(engine, completed):
    from app.schemas.combination_detail import DetailContext, SliderLevel
    from app.services.combination_editor import (
        CombinationError,
        owned_combination,
        save_edit,
        select_level,
    )

    calc, ctx, products = completed
    with Session(engine) as db:
        row = store_completed_combination(db, "me", calc, ctx, products)
        db.commit()
        persisted = owned_combination(db, row.id, "me")
        loaded = DetailContext.model_validate(persisted.context)

        # Direct empty level in sliderLevels must be rejected by select_level
        with_empty_level = loaded.model_copy(
            update={
                "sliderLevels": [
                    SliderLevel(level=0, includedItemIds=[], totalAmount=0, reasonMessage=""),
                    loaded.sliderLevels[1],
                ]
            }
        )
        with pytest.raises(CombinationError) as exc:
            select_level(with_empty_level, 0)
        assert exc.value.status == 400 and exc.value.code == "VALIDATION_ERROR"

        # Direct all-excluded context must be rejected by save_edit before any DB write
        all_excluded = loaded.model_copy(
            update={"items": [item.model_copy(update={"excluded": True}) for item in loaded.items]}
        )
        with pytest.raises(CombinationError) as exc2:
            save_edit(db, persisted, all_excluded, products, persisted.calculation)
        assert exc2.value.status == 400 and exc2.value.code == "VALIDATION_ERROR"
        assert db.get(Combination, row.id).version == 1
        assert len(list(db.scalars(select(CombinationOutbox)))) == 1


def test_side_exclude_and_restore_deduplicate_slider_levels(engine, completed, monkeypatch):
    from app.schemas.combination_detail import ItemAssignment

    calc, ctx, products = completed
    calc = {
        **calc,
        "items": [
            *calc["items"],
            {"productId": "0003002", "quantity": 1, "unitPrice": 600, "amount": 600},
        ],
        "itemCount": calc["itemCount"] + 1,
        "totalAmount": calc["totalAmount"] + 600,
    }
    ctx = ctx.model_copy(
        update={
            "items": [
                *ctx.items,
                ItemAssignment(
                    itemId="item-side-2", productId="0003002", skuId=None, role="SIDE", excluded=False
                ),
            ]
        }
    )
    products = [
        *products,
        products[-1].model_copy(update={"productId": "0003002", "name": "가상 사이드 2", "discountPrice": 600}),
    ]
    app, url, _, _ = make_shop(
        engine,
        (calc, ctx, products),
        monkeypatch,
        extra_rows={
            "0003002": product("0003002", category="snack", category_path=["간식"], discount_price=600)
        },
    )
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        initial = c.get(url).json()["data"]
        assert [lvl["level"] for lvl in initial["sliderLevels"]] == [0, 1, 2]
        assert initial["sliderLevels"][0]["reasonMessage"] is None
        assert initial["sliderLevels"][2]["reasonMessage"] == "메인 상품에 추천 사이드 2개를 더한 구성입니다."

        # Exclude first side -> duplicate [main1, main2] level collapsed; unchanged level 0 keeps reasonMessage,
        # changed remaining 1-side level clears stale 2-side reasonMessage to None.
        excluded = c.patch(url + "/items/item-side", headers={"If-Match": "1"}, json={"excluded": True})
        assert excluded.status_code == 200, excluded.text
        levels = excluded.json()["data"]["sliderLevels"]
        sets = [frozenset(lvl["includedItemIds"]) for lvl in levels]
        assert len(sets) == len(set(sets)) == 2
        assert [lvl["level"] for lvl in levels] == [0, 1]
        assert levels[0]["reasonMessage"] is None
        assert levels[1]["reasonMessage"] is None

        # Switch to level 0 (item-side-2 excluded), then restore item-side-2 -> preserves main-only
        # level 0 with its reasonMessage while restoring level 1 with item-side-2 and selecting level 1.
        lvl0 = c.patch(url, headers={"If-Match": "2"}, json={"sliderLevel": 0})
        assert lvl0.status_code == 200
        restored = c.patch(
            url + "/items/item-side-2", headers={"If-Match": "3"}, json={"excluded": False}
        )
        assert restored.status_code == 200, restored.text
        restored_levels = restored.json()["data"]["sliderLevels"]
        restored_sets = [frozenset(lvl["includedItemIds"]) for lvl in restored_levels]
        assert len(restored_sets) == len(set(restored_sets)) == 2
        assert [lvl["level"] for lvl in restored_levels] == [0, 1]
        assert restored_sets == [
            frozenset({"item-rice", "item-chicken"}),
            frozenset({"item-rice", "item-chicken", "item-side-2"}),
        ]
        assert restored_levels[0]["reasonMessage"] is None
        assert restored_levels[1]["reasonMessage"] is None
        detail = c.get(url).json()["data"]
        assert detail["sliderLevel"] == 1

        # Restore item-side as well -> retain the intermediate one-side level.
        restored_both = c.patch(
            url + "/items/item-side", headers={"If-Match": "4"}, json={"excluded": False}
        )
        assert restored_both.status_code == 200, restored_both.text
        both_levels = restored_both.json()["data"]["sliderLevels"]
        both_sets = [frozenset(lvl["includedItemIds"]) for lvl in both_levels]
        assert len(both_sets) == len(set(both_sets)) == 3
        assert [lvl["level"] for lvl in both_levels] == [0, 1, 2]
        assert both_sets == [
            frozenset({"item-rice", "item-chicken"}),
            frozenset({"item-rice", "item-chicken", "item-side"}),
            frozenset({"item-rice", "item-chicken", "item-side-2", "item-side"}),
        ]
        assert both_levels[0]["reasonMessage"] is None
        assert both_levels[1]["reasonMessage"] is None
        assert both_levels[2]["reasonMessage"] is None
        assert c.get(url).json()["data"]["sliderLevel"] == 2


def test_section_filtered_search_paginates_without_empty_pages_or_duplicates(
    engine, completed, monkeypatch
):
    extra = {
        "m1": product("m1", category="rice", category_path=["rice"]),
        "m2": product("m2", category="rice", category_path=["rice"]),
        "m3": product("m3", category="rice", category_path=["rice"]),
        "s1": product("s1", category="drink", category_path=["음료"]),
        "s2": product("s2", category="drink", category_path=["음료"]),
        "s3": product("s3", category="drink", category_path=["음료"]),
    }

    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/search"):
                cur = request.url.params.get("cursor")
                if cur is None:
                    # Page 1: only MAIN items
                    data = {"items": [rows["m1"], rows["m2"]], "nextCursor": "p2", "hasNext": True}
                elif cur == "p2":
                    # Page 2: 3 SIDE items
                    data = {
                        "items": [rows["s1"], rows["s2"], rows["s3"]],
                        "nextCursor": "p3",
                        "hasNext": True,
                    }
                elif cur == "p3":
                    # Page 3: only MAIN item, end of catalog
                    data = {"items": [rows["m3"]], "nextCursor": None, "hasNext": False}
                else:
                    raise AssertionError(cur)
                return httpx.Response(200, json={"success": True, "data": data})
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        p1 = c.get(url + "/addable-products?keyword=test&section=SIDE&size=2").json()["data"]
        assert [i["productId"] for i in p1["items"]] == ["s1", "s2"]
        assert p1["hasNext"] is True and p1["nextCursor"] is not None

        p2 = c.get(
            url + f"/addable-products?keyword=test&section=SIDE&size=2&cursor={p1['nextCursor']}"
        ).json()["data"]
        assert [i["productId"] for i in p2["items"]] == ["s3"]
        assert p2["hasNext"] is False and p2["nextCursor"] is None


def test_search_merges_ingredient_candidates_and_handles_not_ready(
    engine, completed, monkeypatch
):
    extra = {
        "ing_only": product("ing_only", category="rice", category_path=["rice"], name="대파 듬뿍 국밥"),
        "shared": product("shared", category="rice", category_path=["rice"], name="대파 라면"),
        "name_only": product("name_only", category="rice", category_path=["rice"], name="대파 향유"),
    }
    ingredient_ready = True

    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/candidates") and "ingredient" in request.url.params:
                if not ingredient_ready:
                    return httpx.Response(
                        503,
                        json={
                            "success": False,
                            "data": None,
                            "error": {"code": "INGREDIENT_DATA_NOT_READY", "message": "not ready"},
                        },
                    )
                return httpx.Response(
                    200, json={"success": True, "data": {"items": [rows["ing_only"], rows["shared"]]}}
                )
            if request.url.path.endswith("/search"):
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [rows["shared"], rows["name_only"]],
                            "nextCursor": None,
                            "hasNext": False,
                        },
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        p1 = c.get(url + "/addable-products?keyword=대파&section=MAIN&size=2").json()["data"]
        assert [i["productId"] for i in p1["items"]] == ["ing_only", "shared"]
        assert p1["hasNext"] is True and p1["nextCursor"] is not None

        p2 = c.get(
            url + f"/addable-products?keyword=대파&section=MAIN&size=2&cursor={p1['nextCursor']}"
        ).json()["data"]
        assert [i["productId"] for i in p2["items"]] == ["name_only"]
        assert p2["hasNext"] is False and p2["nextCursor"] is None

        # Graceful fallback when ingredient dictionary is not ready in catalog-service
        ingredient_ready = False
        fallback = c.get(url + "/addable-products?keyword=대파&section=MAIN&size=5").json()["data"]
        assert [i["productId"] for i in fallback["items"]] == ["shared", "name_only"]
        assert fallback["hasNext"] is False and fallback["nextCursor"] is None


def test_search_finds_section_match_after_ten_pages(engine, completed, monkeypatch):
    extra = {
        f"m{i}": product(f"m{i}", category="rice", category_path=["rice"]) for i in range(1, 12)
    }
    extra["s11"] = product("s11", category="drink", category_path=["음료"])
    extra["s12"] = product("s12", category="drink", category_path=["음료"])

    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/search"):
                cur = request.url.params.get("cursor")
                page_num = 1 if cur is None else int(cur.removeprefix("p"))
                if page_num <= 10:
                    data = {
                        "items": [rows[f"m{page_num}"]],
                        "nextCursor": f"p{page_num + 1}",
                        "hasNext": True,
                    }
                elif page_num == 11:
                    data = {"items": [rows["s11"]], "nextCursor": "p12", "hasNext": True}
                elif page_num == 12:
                    data = {"items": [rows["s12"]], "nextCursor": None, "hasNext": False}
                else:
                    raise AssertionError(page_num)
                return httpx.Response(200, json={"success": True, "data": data})
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        p1 = c.get(url + "/addable-products?keyword=test&section=SIDE&size=1").json()["data"]
        assert [i["productId"] for i in p1["items"]] == ["s11"]
        assert p1["hasNext"] is True and p1["nextCursor"] is not None

        p2 = c.get(
            url + f"/addable-products?keyword=test&section=SIDE&size=1&cursor={p1['nextCursor']}"
        ).json()["data"]
        assert [i["productId"] for i in p2["items"]] == ["s12"]
        assert p2["hasNext"] is False and p2["nextCursor"] is None


def test_search_exact_size_on_tenth_page_with_no_match_on_eleventh_sets_has_next_false(
    engine, completed, monkeypatch
):
    extra = {
        f"m{i}": product(f"m{i}", category="rice", category_path=["rice"]) for i in range(1, 12)
    }
    extra["s10"] = product("s10", category="drink", category_path=["음료"])

    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/search"):
                cur = request.url.params.get("cursor")
                page_num = 1 if cur is None else int(cur.removeprefix("p"))
                if page_num <= 9:
                    data = {
                        "items": [rows[f"m{page_num}"]],
                        "nextCursor": f"p{page_num + 1}",
                        "hasNext": True,
                    }
                elif page_num == 10:
                    data = {"items": [rows["s10"]], "nextCursor": "p11", "hasNext": True}
                elif page_num == 11:
                    data = {"items": [rows["m11"]], "nextCursor": None, "hasNext": False}
                else:
                    raise AssertionError(page_num)
                return httpx.Response(200, json={"success": True, "data": data})
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        res = c.get(url + "/addable-products?keyword=test&section=SIDE&size=1").json()["data"]
        assert [i["productId"] for i in res["items"]] == ["s10"]
        assert res["hasNext"] is False and res["nextCursor"] is None


def test_search_fails_503_when_ingredient_outage_occurs_on_next_page(
    engine, completed, monkeypatch
):
    extra = {
        "ing_only": product("ing_only", category="rice", category_path=["rice"], name="대파 듬뿍 국밥"),
        "shared": product("shared", category="rice", category_path=["rice"], name="대파 라면"),
        "name_only": product("name_only", category="rice", category_path=["rice"], name="대파 향유"),
    }
    ingredient_ready = True

    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/candidates") and "ingredient" in request.url.params:
                if not ingredient_ready:
                    return httpx.Response(
                        503,
                        json={
                            "success": False,
                            "data": None,
                            "error": {"code": "INGREDIENT_DATA_NOT_READY", "message": "not ready"},
                        },
                    )
                return httpx.Response(
                    200, json={"success": True, "data": {"items": [rows["ing_only"], rows["shared"]]}}
                )
            if request.url.path.endswith("/search"):
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [rows["shared"], rows["name_only"]],
                            "nextCursor": None,
                            "hasNext": False,
                        },
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        p1 = c.get(url + "/addable-products?keyword=대파&section=MAIN&size=2").json()["data"]
        assert [i["productId"] for i in p1["items"]] == ["ing_only", "shared"]
        assert p1["hasNext"] is True and p1["nextCursor"] is not None

        # Ingredient dictionary fails before page 2 -> must fail 503 instead of re-emitting "shared"
        ingredient_ready = False
        p2 = c.get(
            url + f"/addable-products?keyword=대파&section=MAIN&size=2&cursor={p1['nextCursor']}"
        )
        assert p2.status_code == 503
        assert p2.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"


def test_search_ingredient_not_ready_blocks_false_empty_and_paginates_name_matches(
    engine, completed, monkeypatch
):
    extra = {
        "n1": product("n1", category="rice", category_path=["rice"], name="대파 라면"),
        "n2": product("n2", category="rice", category_path=["rice"], name="대파 향유"),
    }
    ingredient_calls = 0

    def custom(rows, calls, default_handle):
        def handle(request):
            nonlocal ingredient_calls
            if request.url.path.endswith("/candidates") and "ingredient" in request.url.params:
                ingredient_calls += 1
                return httpx.Response(
                    503,
                    json={
                        "success": False,
                        "data": None,
                        "error": {"code": "INGREDIENT_DATA_NOT_READY", "message": "not ready"},
                    },
                )
            if request.url.path.endswith("/search"):
                keyword = request.url.params.get("keyword")
                if keyword == "쪽파":
                    return httpx.Response(
                        200,
                        json={
                            "success": True,
                            "data": {"items": [], "nextCursor": None, "hasNext": False},
                        },
                    )
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [rows["n1"], rows["n2"]],
                            "nextCursor": None,
                            "hasNext": False,
                        },
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        # Ingredient-only query with 0 name/brand hits must NOT return false 200 []
        empty_res = c.get(url + "/addable-products?keyword=쪽파&section=MAIN&size=5")
        assert empty_res.status_code == 503
        assert empty_res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"

        # Name/brand matches present -> succeeds and encodes i=False so page 2 stays consistent
        calls_before = ingredient_calls
        p1 = c.get(url + "/addable-products?keyword=대파&section=MAIN&size=1").json()["data"]
        assert [i["productId"] for i in p1["items"]] == ["n1"]
        assert p1["hasNext"] is True and p1["nextCursor"] is not None
        assert ingredient_calls == calls_before + 1

        p2 = c.get(
            url + f"/addable-products?keyword=대파&section=MAIN&size=1&cursor={p1['nextCursor']}"
        ).json()["data"]
        assert [i["productId"] for i in p2["items"]] == ["n2"]
        assert p2["hasNext"] is False and p2["nextCursor"] is None
        # Page 2 honors i=False and does not re-query ingredient candidates
        assert ingredient_calls == calls_before + 1


def test_search_completes_normally_on_max_search_pages_boundary(engine, completed, monkeypatch):
    from app.services.edit_catalog import MAX_SEARCH_PAGES

    extra = {
        "m_only": product("m_only", category="rice", category_path=["rice"]),
        "s_last": product("s_last", category="drink", category_path=["음료"]),
    }

    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/search"):
                cur = request.url.params.get("cursor")
                page_num = 1 if cur is None else int(cur.removeprefix("p"))
                if page_num < MAX_SEARCH_PAGES:
                    data = {
                        "items": [rows["m_only"]],
                        "nextCursor": f"p{page_num + 1}",
                        "hasNext": True,
                    }
                elif page_num == MAX_SEARCH_PAGES:
                    data = {"items": [rows["s_last"]], "nextCursor": None, "hasNext": False}
                else:
                    raise AssertionError(page_num)
                return httpx.Response(200, json={"success": True, "data": data})
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        res = c.get(url + "/addable-products?keyword=test&section=SIDE&size=1")
        assert res.status_code == 200
        data = res.json()["data"]
        assert [i["productId"] for i in data["items"]] == ["s_last"]
        assert data["hasNext"] is False and data["nextCursor"] is None


def test_search_fails_503_when_max_search_pages_exceeded_with_remaining_pages(
    engine, completed, monkeypatch
):
    from app.services.edit_catalog import MAX_SEARCH_PAGES

    extra = {
        "m_only": product("m_only", category="rice", category_path=["rice"]),
        "s_200": product("s_200", category="drink", category_path=["음료"]),
    }

    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/search"):
                cur = request.url.params.get("cursor")
                page_num = 1 if cur is None else int(cur.removeprefix("p"))
                item = rows["s_200"] if page_num == MAX_SEARCH_PAGES else rows["m_only"]
                data = {
                    "items": [item],
                    "nextCursor": f"p{page_num + 1}",
                    "hasNext": True,
                }
                return httpx.Response(200, json={"success": True, "data": data})
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        # Even though page 200 reached size=1, page 201 still remains so lookahead is unverified -> 503
        res = c.get(url + "/addable-products?keyword=test&section=SIDE&size=1")
        assert res.status_code == 503
        assert res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"


def test_search_fails_503_immediately_on_repeated_catalog_next_cursor(
    engine, completed, monkeypatch
):
    extra = {"m_only": product("m_only", category="rice", category_path=["rice"])}
    search_calls = 0

    def custom(rows, calls, default_handle):
        def handle(request):
            nonlocal search_calls
            if request.url.path.endswith("/search"):
                search_calls += 1
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {"items": [rows["m_only"]], "nextCursor": "loop", "hasNext": True},
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        res = c.get(url + "/addable-products?keyword=test&section=SIDE&size=1")
        assert res.status_code == 503
        assert res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"
        # Stops on page 2 as soon as "loop" repeats (no infinite loop)
        assert search_calls == 2


def test_alternatives_order_service_unset_fails_503_with_candidates_and_succeeds_when_empty(
    engine, tmp_path, completed, monkeypatch
):
    # Non-empty candidates with unset order_service_url -> fail-closed 503 (never fabricates false)
    app, url, _, calls = make_shop(engine, completed, monkeypatch, order_service_url="")
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        res = c.get(url + "/items/item-rice/alternatives?sort=POPULAR")
        assert res.status_code == 503
        assert res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"
        assert not any(path.endswith("/check") for _, path, _ in calls)

    # Zero candidates with unset order_service_url -> 200 [] without calling order-service
    def empty_candidates(rows, calls_inner, default_handle):
        def handle(request):
            if request.url.path.endswith("/candidates"):
                return httpx.Response(200, json={"success": True, "data": {"items": []}})
            return default_handle(request)

        return handle

    empty_engine = create_engine(f"sqlite:///{tmp_path / 'empty-candidates.sqlite'}")
    Base.metadata.create_all(empty_engine)
    try:
        app2, url2, _, calls2 = make_shop(
            empty_engine, completed, monkeypatch, order_service_url="", custom_handler=empty_candidates
        )
        with TestClient(app2, headers={"X-User-Id": "me"}) as c:
            res2 = c.get(url2 + "/items/item-rice/alternatives?sort=POPULAR")
            assert res2.status_code == 200
            assert res2.json()["data"]["candidates"] == []
            assert not any(path.endswith("/check") for _, path, _ in calls2)
    finally:
        empty_engine.dispose()


@pytest.mark.parametrize(
    "bad_items",
    [
        # Partial response: only 1 of 4 requested productIds returned
        [{"productId": "pop1", "purchased": True}],
        # Duplicate productId
        [
            {"productId": "pop1", "purchased": True},
            {"productId": "pop1", "purchased": False},
            {"productId": "pop2", "purchased": False},
            {"productId": "pop3", "purchased": False},
            {"productId": "pop4", "purchased": False},
        ],
        # Non-boolean purchased field
        [
            {"productId": "pop1", "purchased": "yes"},
            {"productId": "pop2", "purchased": False},
            {"productId": "pop3", "purchased": False},
            {"productId": "pop4", "purchased": False},
        ],
    ],
)
def test_alternatives_order_service_partial_or_malformed_response_fails_503(
    engine, completed, monkeypatch, bad_items
):
    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/purchased-products/check"):
                return httpx.Response(200, json={"success": True, "data": {"items": bad_items}})
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        res = c.get(url + "/items/item-rice/alternatives?sort=POPULAR")
        assert res.status_code == 503
        assert res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"


def test_normalize_allergy_codes_matches_all_onboarding_statutory_codes():
    from app.services.edit_catalog import normalize_allergy_codes

    expected = {
        "달걀": "EGG",
        "계란": "EGG",
        "우유": "MILK",
        "밀": "WHEAT",
        "메밀": "BUCKWHEAT",
        "대두": "SOY",
        "콩": "SOY",
        "땅콩": "PEANUT",
        "호두": "WALNUT",
        "잣": "PINE_NUT",
        "새우": "SHRIMP",
        "게": "CRAB",
        "고등어": "MACKEREL",
        "복숭아": "PEACH",
        "토마토": "TOMATO",
        "참깨": "SESAME",
        "아몬드": "ALMOND",
        "캐슈너트": "CASHEW",
        "캐슈넛": "CASHEW",
        "닭고기": "CHICKEN",
        "돼지고기": "PORK",
        "쇠고기": "BEEF",
        "소고기": "BEEF",
        "오징어": "SQUID",
        "조개류 전체": "SHELLFISH",
        "조개": "SHELLFISH",
        "아황산류": "SULFITE",
    }
    for term, code in expected.items():
        assert code in normalize_allergy_codes([term]), (term, code)
    # 들깨 must not be mapped to SESAME
    assert "SESAME" not in normalize_allergy_codes(["들깨"])


def test_korean_allergen_conditions_match_catalog_codes_across_all_edit_apis(
    engine, completed, monkeypatch
):
    extra = {
        "cheddar_cheese": product(
            "cheddar_cheese",
            category="rice",
            discount_price=900,
            name="체다 치즈",
            allergens=[{"allergenCode": "MILK", "relationType": "CONTAINS"}],
            ingredients=[{"name": "자연치즈"}],
        ),
        "vegan_cheese": product(
            "vegan_cheese",
            category="rice",
            discount_price=950,
            name="비건 치즈",
            allergens=[{"allergenCode": "MILK", "relationType": "FREE"}],
            ingredients=[{"name": "식물성유지"}],
        ),
        "cheddar_snack": product(
            "cheddar_snack",
            category="snack",
            category_path=["간식"],
            discount_price=700,
            name="체다 치즈볼",
            allergens=[{"allergenCode": "MILK", "relationType": "CONTAINS"}],
            ingredients=[{"name": "옥수수가루"}],
        ),
    }

    def custom(rows, calls, default_handle):
        def handle(request):
            path = request.url.path
            if path.endswith("/candidates") and "categoryId" in request.url.params:
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {"items": [rows["cheddar_cheese"], rows["vegan_cheese"]]},
                    },
                )
            if path.endswith("/search") and request.url.params.get("keyword") == "체다":
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [rows["cheddar_cheese"], rows["vegan_cheese"]],
                            "nextCursor": None,
                            "hasNext": False,
                        },
                    },
                )
            if path.endswith("/purchased-products/check"):
                req_ids = json.loads(request.content)["productIds"]
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [
                                {"productId": pid, "purchased": False, "lastPurchasedAt": None}
                                for pid in req_ids
                            ]
                        },
                    },
                )
            return default_handle(request)

        return handle

    # No CombinationGenerationCommand (generation_profile=None), only Korean Shopping.payload allergens
    app, url, _, _ = make_shop(
        engine,
        completed,
        monkeypatch,
        extra_rows=extra,
        generation_profile=None,
        shopping_payload={"conditions": {"allergens": ["우유"], "excludes": []}},
        custom_handler=custom,
    )
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        # CMB-013 alternatives
        alts = c.get(url + "/items/item-rice/alternatives").json()["data"]["candidates"]
        by_id = {row["productId"]: row for row in alts}
        assert by_id["cheddar_cheese"]["warnings"] == ["ALLERGY"]
        assert by_id["cheddar_cheese"]["allergyNames"] == ["우유"]
        assert by_id["vegan_cheese"]["warnings"] == []
        assert by_id["vegan_cheese"]["allergyNames"] == []

        # CMB-015 search
        found = c.get(url + "/addable-products?keyword=체다").json()["data"]["items"]
        found_by_id = {row["productId"]: row for row in found}
        assert found_by_id["cheddar_cheese"]["warnings"] == ["ALLERGY"]
        assert found_by_id["cheddar_cheese"]["allergyNames"] == ["우유"]
        assert found_by_id["vegan_cheese"]["warnings"] == []
        assert found_by_id["vegan_cheese"]["allergyNames"] == []

        # CMB-014 replace with cheddar_cheese -> ALLERGY warning triggered
        rep_allergic = c.put(
            url + "/items/item-rice/product",
            headers={"If-Match": "1"},
            json={"productId": "cheddar_cheese"},
        )
        assert rep_allergic.status_code == 200, rep_allergic.text
        assert rep_allergic.json()["data"]["item"]["warnings"] == ["ALLERGY"]
        assert rep_allergic.json()["data"]["item"]["allergyNames"] == ["우유"]
        assert rep_allergic.json()["data"]["remainingWarningCount"] == 1

        # CMB-014 replace allergic cheddar_cheese with safe vegan_cheese -> warning cleared
        rep_safe = c.put(
            url + "/items/item-rice/product",
            headers={"If-Match": "2"},
            json={"productId": "vegan_cheese"},
        )
        assert rep_safe.status_code == 200, rep_safe.text
        assert rep_safe.json()["data"]["item"]["warnings"] == []
        assert rep_safe.json()["data"]["item"]["allergyNames"] == []
        assert rep_safe.json()["data"]["remainingWarningCount"] == 0
        detail = c.get(url).json()["data"]
        assert all(i["warnings"] == [] for i in detail["mainItems"] + detail["sideItems"])
        assert all(i["allergyNames"] == [] for i in detail["mainItems"] + detail["sideItems"])

        # CMB-016 add cheddar_snack -> ALLERGY warning triggered
        added = c.post(
            url + "/items",
            headers={"If-Match": "3"},
            json={"productId": "cheddar_snack", "section": "SIDE", "quantity": 1},
        )
        assert added.status_code == 201, added.text
        assert added.json()["data"]["item"]["warnings"] == ["ALLERGY"]
        assert added.json()["data"]["item"]["allergyNames"] == ["우유"]
        assert added.json()["data"]["remainingWarningCount"] == 1


def test_deleted_product_uses_stored_category_for_alternatives_and_replace(
    engine, completed, monkeypatch
):
    calc, ctx, products = completed
    calc = {
        **calc,
        "items": [
            {**row, "categoryId": "snack" if row["productId"] == "0003001" else "rice"}
            for row in calc["items"]
        ],
    }
    products = [
        p.model_copy(update={"categoryId": "snack" if p.productId == "0003001" else "rice"})
        for p in products
    ]
    app, url, rows, _ = make_shop(engine, (calc, ctx, products), monkeypatch)
    # Simulate catalog deletion of existing item "0001002"
    rows.pop("0001002")

    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        # CMB-013 works using stored categoryId="rice" and snapshot price=1000
        alt = c.get(url + "/items/item-rice/alternatives?sort=PRICE_ASC")
        assert alt.status_code == 200, alt.text
        alt_data = alt.json()["data"]
        assert alt_data["current"] == {"productId": "0001002", "name": "가상 쌀 250g", "price": 1000}
        assert [p["productId"] for p in alt_data["candidates"]] == ["new"]
        assert alt_data["candidates"][0]["priceDiff"] == -200

        # CMB-014 rejects cross-category replacement ("milk" is category="drink")
        wrong_cat = c.put(
            url + "/items/item-rice/product",
            headers={"If-Match": "1"},
            json={"productId": "milk"},
        )
        assert wrong_cat.status_code == 400
        assert wrong_cat.json()["error"]["code"] == "VALIDATION_ERROR"

        # CMB-014 allows same-category replacement ("new" is category="rice")
        replaced = c.put(
            url + "/items/item-rice/product",
            headers={"If-Match": "1"},
            json={"productId": "new"},
        )
        assert replaced.status_code == 200, replaced.text
        rep_data = replaced.json()["data"]
        assert rep_data["item"]["productId"] == "new"
        assert rep_data["remainingWarningCount"] == 0
        assert rep_data["version"] == 2

        # Add a side item (CMB-016 saves categoryId="drink"), then delete it from Catalog
        added = c.post(
            url + "/items",
            headers={"If-Match": "2"},
            json={"productId": "safe_side", "section": "SIDE", "quantity": 1},
        )
        assert added.status_code == 201, added.text
        added_item_id = added.json()["data"]["item"]["itemId"]
        rows.pop("safe_side")
        with Session(engine) as db:
            saved_row = db.scalar(select(Combination))
            calc_by_pid = {r["productId"]: r for r in saved_row.calculation["items"]}
            assert calc_by_pid["new"]["categoryId"] == "rice"
            assert calc_by_pid["safe_side"]["categoryId"] == "drink"
        # CMB-013 on deleted newly-added item succeeds (200) using its persisted categoryId
        added_alt = c.get(url + f"/items/{added_item_id}/alternatives?sort=PRICE_ASC")
        assert added_alt.status_code == 200, added_alt.text


def test_deleted_legacy_product_without_stored_category_blocks_replace_and_returns_empty_alternatives(
    engine, completed, monkeypatch
):
    # completed fixture has no categoryId stored in calculation or product_reviews
    app, url, rows, calls = make_shop(engine, completed, monkeypatch)
    rows.pop("0001002")

    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        # CMB-013 returns 200 with empty candidates list without querying /candidates or /check
        alt = c.get(url + "/items/item-rice/alternatives")
        assert alt.status_code == 200, alt.text
        assert alt.json()["data"]["candidates"] == []
        assert not any(path.endswith(("/candidates", "/check")) for _, path, _ in calls)

        # CMB-014 blocks arbitrary category replacement with 400 VALIDATION_ERROR
        rep = c.put(
            url + "/items/item-rice/product",
            headers={"If-Match": "1"},
            json={"productId": "new"},
        )
        assert rep.status_code == 400
        assert rep.json()["error"]["code"] == "VALIDATION_ERROR"


def test_deleted_product_flow_keeps_503_on_catalog_5xx(engine, completed, monkeypatch):
    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/batch"):
                return httpx.Response(503, json={"success": False, "error": {"code": "DOWN"}})
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me", "If-Match": "1"}) as c:
        alt = c.get(url + "/items/item-rice/alternatives")
        assert alt.status_code == 503
        assert alt.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"

        rep = c.put(url + "/items/item-rice/product", json={"productId": "new"})
        assert rep.status_code == 503
        assert rep.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"


def test_single_side_exclude_and_restore_preserves_main_only_level(shop):
    c, url = shop
    # Initial: level 0 = [item-rice, item-chicken], level 1 = [item-rice, item-chicken, item-side]
    excluded = c.patch(url + "/items/item-side", headers={"If-Match": "1"}, json={"excluded": True})
    assert excluded.status_code == 200, excluded.text
    ex_levels = excluded.json()["data"]["sliderLevels"]
    assert [lvl["level"] for lvl in ex_levels] == [0]
    assert set(ex_levels[0]["includedItemIds"]) == {"item-rice", "item-chicken"}
    assert ex_levels[0]["reasonMessage"] is None

    # Restore item-side -> restores 2 levels [main] and [main+side] and selects level 1
    restored = c.patch(
        url + "/items/item-side", headers={"If-Match": "2"}, json={"excluded": False}
    )
    assert restored.status_code == 200, restored.text
    res_levels = restored.json()["data"]["sliderLevels"]
    assert [lvl["level"] for lvl in res_levels] == [0, 1]
    assert set(res_levels[0]["includedItemIds"]) == {"item-rice", "item-chicken"}
    assert res_levels[0]["reasonMessage"] is None
    assert set(res_levels[1]["includedItemIds"]) == {"item-rice", "item-chicken", "item-side"}
    assert res_levels[1]["reasonMessage"] is None
    assert res_levels[1]["totalAmount"] == restored.json()["data"]["totalAmount"]

    detail = c.get(url).json()["data"]
    assert detail["sliderLevel"] == 1

    # Can still switch slider back to level 0 (main only)
    back_to_main = c.patch(url, headers={"If-Match": "3"}, json={"sliderLevel": 0})
    assert back_to_main.status_code == 200
    assert set(back_to_main.json()["data"]["includedItemIds"]) == {"item-rice", "item-chicken"}


def test_restore_excluded_side_from_level_zero_with_other_side_keeps_all_levels_valid(
    engine, completed, monkeypatch
):
    from app.schemas.combination_detail import ItemAssignment

    calc, ctx, products = completed
    calc = {
        **calc,
        "items": [
            *calc["items"],
            {"productId": "0003002", "quantity": 1, "unitPrice": 600, "amount": 600},
        ],
        "itemCount": calc["itemCount"] + 1,
        "totalAmount": calc["totalAmount"] + 600,
    }
    ctx = ctx.model_copy(
        update={
            "items": [
                *ctx.items,
                ItemAssignment(
                    itemId="item-side-2", productId="0003002", skuId=None, role="SIDE", excluded=False
                ),
            ]
        }
    )
    products = [
        *products,
        products[-1].model_copy(update={"productId": "0003002", "name": "가상 사이드 2", "discountPrice": 600}),
    ]
    app, url, _, _ = make_shop(
        engine,
        (calc, ctx, products),
        monkeypatch,
        extra_rows={
            "0003002": product("0003002", category="snack", category_path=["간식"], discount_price=600)
        },
    )
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        # Exclude S1 -> [M], [M, S2], then switch to level 0 (active = [M])
        assert c.patch(url + "/items/item-side", headers={"If-Match": "1"}, json={"excluded": True}).status_code == 200
        assert c.patch(url, headers={"If-Match": "2"}, json={"sliderLevel": 0}).status_code == 200
        # Restore S1 while S2 is active -> retain the [M, S1] intermediate step.
        restored = c.patch(url + "/items/item-side", headers={"If-Match": "3"}, json={"excluded": False})
        assert restored.status_code == 200, restored.text
        levels = restored.json()["data"]["sliderLevels"]
        assert [lvl["level"] for lvl in levels] == [0, 1, 2]
        assert [frozenset(lvl["includedItemIds"]) for lvl in levels] == [
            frozenset({"item-rice", "item-chicken"}),
            frozenset({"item-rice", "item-chicken", "item-side"}),
            frozenset({"item-rice", "item-chicken", "item-side-2", "item-side"}),
        ]
        assert c.get(url).json()["data"]["sliderLevel"] == 1
        # All 3 levels remain selectable via CMB-012
        assert c.patch(url, headers={"If-Match": "4"}, json={"sliderLevel": 2}).status_code == 200
        assert c.patch(url, headers={"If-Match": "5"}, json={"sliderLevel": 0}).status_code == 200


def test_restoring_side_preserves_manual_additions_in_slider_levels(shop, engine):
    c, url = shop
    manual_ids = set()
    for version, product_id in ((1, "new_side"), (2, "milk")):
        added = c.post(
            url + "/items",
            headers={"If-Match": str(version)},
            json={"productId": product_id, "section": "SIDE"},
        )
        assert added.status_code == 201, added.text
        manual_ids.add(added.json()["data"]["item"]["itemId"])

    excluded = c.patch(
        url + "/items/item-side", headers={"If-Match": "3"}, json={"excluded": True}
    )
    assert excluded.status_code == 200, excluded.text
    preserved_ids = {"item-rice", "item-chicken"}

    restored = c.patch(
        url + "/items/item-side", headers={"If-Match": "4"}, json={"excluded": False}
    )
    assert restored.status_code == 200, restored.text
    levels = restored.json()["data"]["sliderLevels"]
    assert [frozenset(level["includedItemIds"]) for level in levels] == [
        frozenset(preserved_ids | manual_ids),
        frozenset(preserved_ids | manual_ids | {"item-side"}),
    ]

    selected = c.patch(url, headers={"If-Match": "5"}, json={"sliderLevel": 0})
    assert selected.status_code == 200, selected.text
    detail = c.get(url).json()["data"]
    assert detail["sliderLevel"] == 0
    active_ids = {
        item["itemId"] for item in detail["mainItems"] + detail["sideItems"]
    }
    assert active_ids == preserved_ids | manual_ids
    assert detail["totalAmount"] == detail["sliderLevels"][0]["totalAmount"]
    with Session(engine) as db:
        event = db.scalar(
            select(CombinationOutbox).order_by(CombinationOutbox.aggregate_revision.desc())
        )
        assert event.payload["action"] == "DRAFT"
        assert event.aggregate_revision == detail["version"]
        assert {item["productId"] for item in event.payload["items"]} == {
            item["productId"] for item in detail["mainItems"] + detail["sideItems"]
        }


@pytest.mark.parametrize(
    "status_code, error_code, expected_status, expected_code",
    [
        (409, "STALE_CURSOR", 409, "STALE_CURSOR"),
        (410, "SEARCH_QUERY_EXPIRED", 410, "SEARCH_QUERY_EXPIRED"),
        (409, "VERSION_CONFLICT", 503, "CURRENT_PRODUCT_UNAVAILABLE"),
    ],
)
def test_search_preserves_stale_cursor_and_expired_query_errors(
    engine, completed, monkeypatch, status_code, error_code, expected_status, expected_code
):
    def custom(rows, calls, default_handle):
        def handle(request):
            if request.url.path.endswith("/search"):
                return httpx.Response(
                    status_code,
                    json={
                        "success": False,
                        "data": None,
                        "error": {"code": error_code, "message": "catalog error"},
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        res = c.get(url + "/addable-products?keyword=milk")
        assert res.status_code == expected_status
        assert res.json()["error"]["code"] == expected_code


def test_replace_and_add_nonexistent_product_returns_404_product_not_found(shop, engine):
    c, url = shop
    rep = c.put(
        url + "/items/item-rice/product",
        headers={"If-Match": "1"},
        json={"productId": "nonexistent-product"},
    )
    assert rep.status_code == 404
    assert rep.json()["error"] == {
        "code": "PRODUCT_NOT_FOUND",
        "message": "상품을 찾을 수 없습니다.",
    }

    added = c.post(
        url + "/items",
        headers={"If-Match": "1"},
        json={"productId": "nonexistent-product", "section": "SIDE", "quantity": 1},
    )
    assert added.status_code == 404
    assert added.json()["error"] == {
        "code": "PRODUCT_NOT_FOUND",
        "message": "상품을 찾을 수 없습니다.",
    }

    with Session(engine) as db:
        assert db.scalar(select(Combination)).version == 1
        assert len(list(db.scalars(select(CombinationOutbox)))) == 1


@pytest.mark.parametrize(
    "target, failure",
    [
        ("alternatives_candidates", "503"),
        ("alternatives_candidates", "timeout"),
        ("search_ingredient", "503"),
        ("search_ingredient", "timeout"),
        ("search_catalog", "503"),
        ("purchases", "503"),
        ("purchases", "timeout"),
        ("purchases", "request_error"),
    ],
)
def test_external_lookup_retries_once_on_transient_5xx_or_timeout_and_succeeds(
    engine, completed, monkeypatch, target, failure
):
    target_calls = 0

    def is_target(request):
        path = request.url.path
        if target == "alternatives_candidates":
            return path.endswith("/candidates") and "categoryId" in request.url.params
        if target == "search_ingredient":
            return path.endswith("/candidates") and "ingredient" in request.url.params
        if target == "search_catalog":
            return path.endswith("/search")
        return path.endswith("/purchased-products/check")

    def custom(rows, calls, default_handle):
        def handle(request):
            nonlocal target_calls
            if is_target(request):
                target_calls += 1
                if target_calls == 1:
                    if failure == "timeout":
                        raise httpx.ReadTimeout("upstream timeout")
                    if failure == "request_error":
                        raise httpx.ConnectError("upstream connect error")
                    return httpx.Response(
                        503,
                        json={"success": False, "error": {"code": "SERVICE_UNAVAILABLE"}},
                    )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        if target in ("alternatives_candidates", "purchases"):
            res = c.get(url + "/items/item-rice/alternatives?sort=PRICE_ASC")
            assert res.status_code == 200, res.text
            candidates = res.json()["data"]["candidates"]
            assert [p["productId"] for p in candidates] == ["new"]
            assert candidates[0]["purchasedBefore"] is True
        else:
            res = c.get(url + "/addable-products?keyword=mixed")
            assert res.status_code == 200, res.text
            assert [i["productId"] for i in res.json()["data"]["items"]] == [
                "safe_main",
                "milk",
                "out_side",
            ]
    assert target_calls == 2


@pytest.mark.parametrize(
    "target, failure",
    [
        ("alternatives_candidates", "503"),
        ("alternatives_candidates", "timeout"),
        ("search_ingredient", "502"),
        ("search_ingredient", "request_error"),
        ("purchases", "503"),
        ("purchases", "timeout"),
    ],
)
def test_external_lookup_fails_503_after_two_consecutive_5xx_or_timeouts(
    engine, completed, monkeypatch, target, failure
):
    target_calls = 0

    def is_target(request):
        path = request.url.path
        if target == "alternatives_candidates":
            return path.endswith("/candidates") and "categoryId" in request.url.params
        if target == "search_ingredient":
            return path.endswith("/candidates") and "ingredient" in request.url.params
        return path.endswith("/purchased-products/check")

    def custom(rows, calls, default_handle):
        def handle(request):
            nonlocal target_calls
            if is_target(request):
                target_calls += 1
                if failure == "timeout":
                    raise httpx.ReadTimeout("upstream timeout")
                if failure == "request_error":
                    raise httpx.ConnectError("upstream connect error")
                return httpx.Response(
                    int(failure),
                    json={"success": False, "error": {"code": "UPSTREAM_ERROR"}},
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        if target in ("alternatives_candidates", "purchases"):
            res = c.get(url + "/items/item-rice/alternatives?sort=PRICE_ASC")
        else:
            res = c.get(url + "/addable-products?keyword=mixed")
        assert res.status_code == 503
        assert res.json()["error"]["code"] == "CURRENT_PRODUCT_UNAVAILABLE"
    assert target_calls == 2


@pytest.mark.parametrize(
    "target, status_code, error_code, expected_status, expected_code",
    [
        ("search_catalog", 409, "STALE_CURSOR", 409, "STALE_CURSOR"),
        ("search_catalog", 410, "SEARCH_QUERY_EXPIRED", 410, "SEARCH_QUERY_EXPIRED"),
        ("search_catalog", 404, "NOT_FOUND", 503, "CURRENT_PRODUCT_UNAVAILABLE"),
        ("alternatives_candidates", 404, "NOT_FOUND", 503, "CURRENT_PRODUCT_UNAVAILABLE"),
        ("purchases", 404, "NOT_FOUND", 503, "CURRENT_PRODUCT_UNAVAILABLE"),
        ("search_ingredient", 503, "INGREDIENT_DATA_NOT_READY", 200, None),
        ("search_ingredient", 404, "NOT_FOUND", 503, "CURRENT_PRODUCT_UNAVAILABLE"),
    ],
)
def test_non_retryable_4xx_and_ingredient_not_ready_never_retry(
    engine, completed, monkeypatch, target, status_code, error_code, expected_status, expected_code
):
    target_calls = 0

    def is_target(request):
        path = request.url.path
        if target == "alternatives_candidates":
            return path.endswith("/candidates") and "categoryId" in request.url.params
        if target == "search_ingredient":
            return path.endswith("/candidates") and "ingredient" in request.url.params
        if target == "search_catalog":
            return path.endswith("/search")
        return path.endswith("/purchased-products/check")

    def custom(rows, calls, default_handle):
        def handle(request):
            nonlocal target_calls
            if is_target(request):
                target_calls += 1
                return httpx.Response(
                    status_code,
                    json={
                        "success": False,
                        "data": None,
                        "error": {"code": error_code, "message": "non-retryable"},
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(engine, completed, monkeypatch, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        if target in ("alternatives_candidates", "purchases"):
            res = c.get(url + "/items/item-rice/alternatives?sort=PRICE_ASC")
        else:
            res = c.get(url + "/addable-products?keyword=mixed")
        assert res.status_code == expected_status
        if expected_code is None:
            assert [i["productId"] for i in res.json()["data"]["items"]] == [
                "safe_main",
                "milk",
                "out_side",
            ]
        else:
            assert res.json()["error"]["code"] == expected_code
    assert target_calls == 1


def test_allergy_names_end_to_end_across_detail_slider_alternatives_replace_search_add_exclude(
    engine, completed, monkeypatch
):
    extra = {
        "multi_allergy_main": product(
            "multi_allergy_main",
            category="rice",
            discount_price=1100,
            name="고수 땅콩 치즈 볶음밥",
            allergens=[
                {"allergenCode": "WHEAT", "relationType": "CONTAINS"},
                {"allergenCode": "PEANUT", "relationType": "CONTAINS"},
                {"allergenCode": "MILK", "relationType": "MAY_CONTAIN"},
                {"allergenCode": "PEANUT", "relationType": "MAY_CONTAIN"},
                {"allergenCode": "SOY", "relationType": "FREE"},
            ],
        ),
        "single_allergy_side": product(
            "single_allergy_side",
            category="snack",
            category_path=["간식"],
            discount_price=900,
            name="피넛 크래커",
            allergens=[
                {"allergenCode": "PEANUT", "relationType": "CONTAINS"},
                {"allergenCode": "WHEAT", "relationType": "CONTAINS"},
            ],
        ),
        "only_exclusion_main": product(
            "only_exclusion_main",
            category="rice",
            discount_price=1050,
            name="고수 비빔밥",
            allergens=[{"allergenCode": "WHEAT", "relationType": "CONTAINS"}],
        ),
        "no_match_main": product(
            "no_match_main",
            category="rice",
            discount_price=950,
            name="순수 현미밥",
            allergens=[{"allergenCode": "WHEAT", "relationType": "CONTAINS"}],
        ),
    }

    def custom(rows, calls, default_handle):
        def handle(request):
            path = request.url.path
            if path.endswith("/candidates") and "categoryId" in request.url.params:
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [
                                rows["multi_allergy_main"],
                                rows["only_exclusion_main"],
                                rows["no_match_main"],
                            ]
                        },
                    },
                )
            if path.endswith("/search") and request.url.params.get("keyword") == "알레르기":
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [
                                rows["multi_allergy_main"],
                                rows["single_allergy_side"],
                                rows["only_exclusion_main"],
                                rows["no_match_main"],
                            ],
                            "nextCursor": None,
                            "hasNext": False,
                        },
                    },
                )
            if path.endswith("/purchased-products/check"):
                req_ids = json.loads(request.content)["productIds"]
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [
                                {"productId": pid, "purchased": False, "lastPurchasedAt": None}
                                for pid in req_ids
                            ]
                        },
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(
        engine,
        completed,
        monkeypatch,
        extra_rows=extra,
        generation_profile={"allergyCodes": ["PEANUT", "MILK"], "exclusions": ["고수"]},
        shopping_payload={"conditions": {"allergens": ["우유"], "excludes": []}},
        custom_handler=custom,
    )

    # Simulate legacy JSONB product_reviews (missing allergyNames key) before first read/edit
    with Session(engine) as db:
        row = db.scalar(select(Combination))
        row.product_reviews = [
            {k: v for k, v in review.items() if k != "allergyNames"}
            for review in row.product_reviews
        ]
        db.commit()

    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        # CMB-011 on legacy JSONB succeeds without error and defaults allergyNames to []
        legacy_detail = c.get(url)
        assert legacy_detail.status_code == 200, legacy_detail.text
        legacy_main = legacy_detail.json()["data"]["mainItems"]
        assert legacy_main[0]["warnings"] == ["ALLERGY"]
        assert legacy_main[0]["allergyNames"] == []

        # CMB-013 alternatives: multi-match dedup+order, non-allergy exclusion, no-match
        alt_res = c.get(url + "/items/item-rice/alternatives")
        assert alt_res.status_code == 200, alt_res.text
        alts = {row["productId"]: row for row in alt_res.json()["data"]["candidates"]}
        assert alts["multi_allergy_main"]["warnings"] == ["ALLERGY", "CANNOT_EAT"]
        assert alts["multi_allergy_main"]["allergyNames"] == ["땅콩", "우유"]
        assert alts["only_exclusion_main"]["warnings"] == ["CANNOT_EAT"]
        assert alts["only_exclusion_main"]["allergyNames"] == []
        assert alts["no_match_main"]["warnings"] == []
        assert alts["no_match_main"]["allergyNames"] == []

        # CMB-015 search: consistent warnings & allergyNames
        search_res = c.get(url + "/addable-products?keyword=알레르기")
        assert search_res.status_code == 200, search_res.text
        found = {row["productId"]: row for row in search_res.json()["data"]["items"]}
        assert found["multi_allergy_main"]["warnings"] == ["ALLERGY", "CANNOT_EAT"]
        assert found["multi_allergy_main"]["allergyNames"] == ["땅콩", "우유"]
        assert found["single_allergy_side"]["warnings"] == ["ALLERGY"]
        assert found["single_allergy_side"]["allergyNames"] == ["땅콩"]
        assert found["only_exclusion_main"]["warnings"] == ["CANNOT_EAT"]
        assert found["only_exclusion_main"]["allergyNames"] == []
        assert found["no_match_main"]["warnings"] == []
        assert found["no_match_main"]["allergyNames"] == []

        # CMB-014 replace item-rice with multi_allergy_main -> persisted to CMB-011
        rep = c.put(
            url + "/items/item-rice/product",
            headers={"If-Match": "1"},
            json={"productId": "multi_allergy_main"},
        )
        assert rep.status_code == 200, rep.text
        assert rep.json()["data"]["item"]["warnings"] == ["ALLERGY", "CANNOT_EAT"]
        assert rep.json()["data"]["item"]["allergyNames"] == ["땅콩", "우유"]

        # CMB-016 add single_allergy_side -> returned & persisted
        added = c.post(
            url + "/items",
            headers={"If-Match": "2"},
            json={"productId": "single_allergy_side", "section": "SIDE", "quantity": 1},
        )
        assert added.status_code == 201, added.text
        added_item = added.json()["data"]["item"]
        assert added_item["warnings"] == ["ALLERGY"]
        assert added_item["allergyNames"] == ["땅콩"]

        # CMB-012 title/slider patch preserves allergyNames in DB and subsequent CMB-011
        patched = c.patch(
            url,
            headers={"If-Match": "3"},
            json={"title": "알레르기 테스트 조합", "sliderLevel": 0},
        )
        assert patched.status_code == 200, patched.text

        detail_after_patch = c.get(url).json()["data"]
        main_by_id = {i["itemId"]: i for i in detail_after_patch["mainItems"]}
        side_by_id = {i["itemId"]: i for i in detail_after_patch["sideItems"]}
        assert main_by_id["item-rice"]["warnings"] == ["ALLERGY", "CANNOT_EAT"]
        assert main_by_id["item-rice"]["allergyNames"] == ["땅콩", "우유"]
        assert side_by_id[added_item["itemId"]]["warnings"] == ["ALLERGY"]
        assert side_by_id[added_item["itemId"]]["allergyNames"] == ["땅콩"]

        # CMB-017 exclude & restore preserve allergyNames
        excluded = c.patch(
            f"{url}/items/{added_item['itemId']}",
            headers={"If-Match": "4"},
            json={"excluded": True},
        )
        assert excluded.status_code == 200, excluded.text
        assert excluded.json()["data"]["item"]["warnings"] == ["ALLERGY"]
        assert excluded.json()["data"]["item"]["allergyNames"] == ["땅콩"]

        restored = c.patch(
            f"{url}/items/{added_item['itemId']}",
            headers={"If-Match": "5"},
            json={"excluded": False},
        )
        assert restored.status_code == 200, restored.text
        assert restored.json()["data"]["item"]["warnings"] == ["ALLERGY"]
        assert restored.json()["data"]["item"]["allergyNames"] == ["땅콩"]


def test_user_without_allergies_returns_empty_allergy_names_across_alternatives_and_search(
    engine, completed, monkeypatch
):
    extra = {
        "peanut_snack": product(
            "peanut_snack",
            category="rice",
            discount_price=900,
            name="땅콩 우유 쿠키",
            allergens=[
                {"allergenCode": "PEANUT", "relationType": "CONTAINS"},
                {"allergenCode": "MILK", "relationType": "CONTAINS"},
            ],
        )
    }

    def custom(rows, calls, default_handle):
        def handle(request):
            path = request.url.path
            if path.endswith("/candidates") and "categoryId" in request.url.params:
                return httpx.Response(
                    200, json={"success": True, "data": {"items": [rows["peanut_snack"]]}}
                )
            if path.endswith("/search"):
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [rows["peanut_snack"]],
                            "nextCursor": None,
                            "hasNext": False,
                        },
                    },
                )
            if path.endswith("/purchased-products/check"):
                req_ids = json.loads(request.content)["productIds"]
                return httpx.Response(
                    200,
                    json={
                        "success": True,
                        "data": {
                            "items": [
                                {"productId": pid, "purchased": False, "lastPurchasedAt": None}
                                for pid in req_ids
                            ]
                        },
                    },
                )
            return default_handle(request)

        return handle

    app, url, _, _ = make_shop(
        engine,
        completed,
        monkeypatch,
        extra_rows=extra,
        generation_profile={"allergyCodes": [], "exclusions": []},
        shopping_payload={"conditions": {"allergens": [], "excludes": []}},
        custom_handler=custom,
    )
    with TestClient(app, headers={"X-User-Id": "me"}) as c:
        alt = c.get(url + "/items/item-rice/alternatives").json()["data"]["candidates"]
        assert alt[0]["warnings"] == []
        assert alt[0]["allergyNames"] == []

        found = c.get(url + "/addable-products?keyword=땅콩").json()["data"]["items"]
        assert found[0]["warnings"] == []
        assert found[0]["allergyNames"] == []
