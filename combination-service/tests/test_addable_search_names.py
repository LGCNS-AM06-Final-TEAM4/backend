"""CMB-015 finds a product by any name its ingredient has in the reviewed dictionary."""

import httpx
import pytest
from fastapi.testclient import TestClient

from app.services.edit_catalog import _encode_cursor, search_terms
from tests.test_combination_items import make_shop, product

NOT_READY = {"success": False, "data": None, "error": {"code": "INGREDIENT_DATA_NOT_READY", "message": "x"}}
NAMES = {
    "w1": "[시험] 탄산수 500ml", "w2": "[시험] 레몬 탄산수", "w3": "[시험] 스파클링 워터 탄산수",
    "w4": "[시험] 스파클링 워터 라임", "w5": "[시험] 소다워터", "e1": "[시험] 달걀 10구", "e2": "[시험] 계란 20구",
}


@pytest.fixture
def shop(engine, completed, monkeypatch):
    """Catalog without ingredient data: it only compares the letters of names and brands."""
    searched = []

    def custom(rows, calls, default_handle):
        def handle(request):
            params = request.url.params
            if request.url.path.endswith("/candidates") and "ingredient" in params:
                return httpx.Response(503, json=NOT_READY)
            if request.url.path.endswith("/search"):
                word, start, size = params["keyword"], int(params.get("cursor", 0)), int(params["size"])
                searched.append(word)
                found = [rows[key] for key in NAMES if word in rows[key]["name"]]
                more = start + size < len(found)
                return httpx.Response(200, json={"success": True, "data": {
                    "items": found[start:start + size], "hasNext": more,
                    "nextCursor": str(start + size) if more else None}})
            return default_handle(request)

        return handle

    extra = {key: product(key, category="drink", category_path=["음료"], name=name) for key, name in NAMES.items()}
    app, url, _, _ = make_shop(engine, completed, monkeypatch, extra_rows=extra, custom_handler=custom)
    with TestClient(app, headers={"X-User-Id": "me"}) as client:
        yield (lambda **params: client.get(url + "/addable-products", params=params)), searched


def ids(response):
    assert response.status_code == 200, response.text
    return [item["productId"] for item in response.json()["data"]["items"]]


@pytest.mark.parametrize(("keyword", "expected"), [
    ("스파클링워터", ["w1", "w2", "w3", "w4", "w5"]),  # no product is written this way
    ("스파클링 워터", ["w3", "w4", "w1", "w2", "w5"]),  # what was typed comes first
    ("Sparkling  Water", ["w1", "w2", "w3", "w4", "w5"]),
    ("탄산수", ["w1", "w2", "w3", "w4", "w5"]),
    ("계란", ["e2", "e1"]),
    ("레몬", ["w2"]),
])
def test_other_names_of_the_ingredient_are_searched_too(shop, keyword, expected):
    get, _ = shop
    assert ids(get(keyword=keyword)) == expected


@pytest.mark.parametrize("size", [1, 2, 3, 4])
@pytest.mark.parametrize("section", [None, "SIDE"])
def test_pages_have_every_product_once(shop, size, section):
    get, _ = shop
    found, params = [], {"keyword": "스파클링 워터", "size": size} | ({"section": section} if section else {})
    for _ in range(10):
        data = get(**params).json()["data"]
        found += [item["productId"] for item in data["items"]]
        if not data["hasNext"]:
            break
        params["cursor"] = data["nextCursor"]
    assert found == ["w3", "w4", "w1", "w2", "w5"]


def test_other_names_are_not_searched_before_they_are_needed(shop):
    get, searched = shop
    assert ids(get(keyword="탄산수", size=2)) == ["w1", "w2"]
    assert searched == ["탄산수"]
    searched.clear()
    ids(get(keyword="레몬"))
    assert searched == ["레몬"]


def test_cursor_from_before_the_change_continues_the_typed_keyword(shop):
    get, _ = shop
    old = _encode_cursor({"p": "src", "c": None, "o": 1, "f": 3, "i": False})
    assert ids(get(keyword="탄산수", size=2, cursor=old)) == ["w2", "w3"]


@pytest.mark.parametrize("term", [-1, 99, "1", True])
def test_wrong_term_in_the_cursor_is_refused(shop, term):
    get, _ = shop
    cursor = _encode_cursor({"p": "src", "c": None, "o": 0, "f": 3, "i": False, "k": term})
    response = get(keyword="탄산수", cursor=cursor)
    assert (response.status_code, response.json()["error"]["code"]) == (400, "VALIDATION_ERROR")


def test_names_that_find_nothing_new_are_left_out():
    assert search_terms("마늘") == ["마늘"]
    assert search_terms("다진마늘") == ["다진마늘", "마늘"]
    assert search_terms("사전에 없는 말") == ["사전에 없는 말"]
