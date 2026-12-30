"""CMB-015 finds a product whichever way its food is written."""

from itertools import product as mixes

import httpx
import pytest
from fastapi.testclient import TestClient

from app.services import search_words
from app.services.edit_catalog import _encode_cursor
from app.services.search_words import _WORDS, MAX_TERMS, search_terms, search_text
from tests.test_combination_items import make_shop, product

NOT_READY = {"success": False, "data": None, "error": {"code": "INGREDIENT_DATA_NOT_READY", "message": "x"}}
NAMES = {
    "m1": "[시험] 모짜렐라 치즈", "m2": "[시험] 모짜렐라치즈 1kg", "m3": "[시험] 미니 모짜렐라 치즈",
    "d1": "[시험] 등심 돈까스", "d2": "[시험] 치즈돈카츠", "d3": "[시험] 돈가스와 돈까스 세트", "d4": "[시험] 안심 돈가스",
    "w1": "[시험] 탄산수 500ml", "g1": "[시험] 와인", "g2": "[시험] 포도주스", "r1": "[시험] 리코타 치즈",
    "s1": "[시험] 사탕수수 원당", "s2": "[시험] 딸기 사탕", "s3": "[시험] 목캔디", "y1": "[시험] 드링킹 요구르트 딸기",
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
    ("모차렐라", ["m1", "m2", "m3"]),  # the standard spelling, which no product uses
    ("모차렐라치즈", ["m2", "m1", "m3"]),
    ("돈가스", ["d3", "d4", "d1", "d2"]),  # what was typed comes first
    ("스파클링 워터", ["w1"]),
    ("리코타치즈", ["r1"]),
    ("포도주", ["g2", "g1"]),
    ("와인", ["g1"]),  # does not bring the grape juice
    ("등심", ["d1"]),
    ("캔디", ["s3", "s2"]),  # does not bring the sugar cane
    ("사탕", ["s1", "s2", "s3"]),  # what was typed brings all that Catalog finds
    ("마시는 요거트", ["y1"]),
    ("마시는요거트", ["y1"]),
])
def test_other_ways_to_write_the_food_are_searched_too(shop, keyword, expected):
    get, _ = shop
    assert ids(get(keyword=keyword)) == expected


@pytest.mark.parametrize("size", [1, 2, 3])
@pytest.mark.parametrize("section", [None, "SIDE"])
def test_pages_have_every_product_once(shop, size, section):
    get, _ = shop
    found, params = [], {"keyword": "돈가스", "size": size} | ({"section": section} if section else {})
    for _ in range(10):
        data = get(**params).json()["data"]
        found += [item["productId"] for item in data["items"]]
        if not data["hasNext"]:
            break
        params["cursor"] = data["nextCursor"]
    assert found == ["d3", "d4", "d1", "d2"]


def test_other_words_are_not_searched_before_they_are_needed(shop):
    get, searched = shop
    assert ids(get(keyword="돈가스", size=1)) == ["d3"]
    assert searched == ["돈가스"]
    searched.clear()
    ids(get(keyword="등심"))
    assert searched == ["등심"]


def test_cursor_from_before_the_change_continues_the_typed_keyword(shop):
    get, _ = shop
    old = _encode_cursor({"p": "src", "c": None, "o": 1, "f": 3, "i": False})
    assert ids(get(keyword="돈가스", size=2, cursor=old)) == ["d4", "d1"]


@pytest.mark.parametrize("term", [-1, 99, "1", True])
def test_wrong_term_in_the_cursor_is_refused(shop, term):
    get, _ = shop
    cursor = _encode_cursor({"p": "src", "c": None, "o": 0, "f": 3, "i": False, "k": term})
    response = get(keyword="돈가스", cursor=cursor)
    assert (response.status_code, response.json()["error"]["code"]) == (400, "VALIDATION_ERROR")


@pytest.mark.parametrize(("keyword", "expected"), [
    ("고추냉이", ["고추냉이", "와사비"]),
    ("딸기쨈", ["딸기쨈", "딸기잼"]),  # a word at the end of a longer one
    ("카페라테", ["카페라테", "카페라떼", "카페 라떼"]),
    ("리코타 치즈", ["리코타 치즈", "리코타치즈"]),
    ("닭가슴살", ["닭가슴살", "닭 가슴살"]),
    ("Sparkling", ["Sparkling"]),
    ("흰밥", ["흰밥", "쌀밥"]),  # not "밥", which is in "김밥"
    ("비빔면", ["비빔면"]), ("멜라테닌", ["멜라테닌"]), ("아구르", ["아구르"]), ("파스타", ["파스타"]),
])
def test_terms_of_a_keyword(keyword, expected):
    assert search_terms(keyword) == expected


@pytest.mark.parametrize(("keyword", "found", "not_found"), [
    ("요구르트", [], "요거트"), ("요거트", [], "요구르트"), ("딸기 요구르트", [], "요거트"),
    ("그릭 요구르트", ["그릭 요거트", "그릭요거트"], None),
    ("마시는 요구르트", ["드링킹 요거트", "드링크 요거트", "마시는 요거트", "드링킹 요구르트"], None),
])
def test_only_the_same_kind_of_yogurt_is_searched(keyword, found, not_found):
    terms = search_terms(keyword)
    assert set(found) <= set(terms)
    assert not_found is None or not any(not_found in term for term in terms)


def test_a_typed_only_word_is_not_recognised_inside_another_word():
    assert not any("와인" in term for term in search_terms("포도주스"))
    assert "와인" in search_terms("포도주")
    assert "모짜렐라치즈" in search_terms("모차렐라치즈")


@pytest.mark.parametrize(("keyword", "found"), [
    ("아구찜", "아귀찜"), ("아구포", "아귀포"), ("모밀국수", "메밀국수"), ("떡복이떡", "떡볶이떡"), ("초코렛칩", "초콜릿칩"),
])
def test_a_typed_only_word_may_have_an_ending(keyword, found):
    assert found in search_terms(keyword)


def test_a_word_is_known_with_and_without_its_space():
    for named, typed in _WORDS:
        for word in f"{named} {typed}".split():
            others = {name.replace("~", " ") for name in named.split()} - {word.replace("~", " ")}
            assert not others or len(search_terms(word.replace("~", ""))) > 1, word


def test_the_first_word_of_a_long_keyword_is_changed_too():
    text = " ".join(["돈까스"] * 5)
    assert "돈카츠 돈까스 돈까스 돈까스 돈까스" in search_words._spellings(text)


def test_a_term_that_catalog_refuses_is_left_out():
    assert "가" * 250 + " 돼지고기" in search_terms("가" * 250 + " 돈육")  # 255 letters
    assert "가" * 251 + " 돼지고기" not in search_terms("가" * 251 + " 돈육")


def test_a_keyword_with_many_known_words_stays_cheap(monkeypatch):
    made = []

    def counted(*parts):
        for choice in mixes(*parts):
            made.append(choice)
            yield choice

    monkeypatch.setattr(search_words, "product", counted)
    assert len(search_terms("돈까스 " * 200)) <= MAX_TERMS
    assert len(made) <= 50


def test_the_most_common_spelling_is_tried_before_the_limit():
    terms = search_terms("초콜렛 케익")
    assert terms[:2] == ["초콜렛 케익", "초콜릿 케이크"] and len(terms) == MAX_TERMS


def test_every_word_is_in_one_group_and_finds_the_words_we_sell():
    words = [word.replace("~", " ") for group in _WORDS for text in group for word in text.split()]
    assert len(words) == len(set(words))
    assert words == [search_text(word) for word in words]
    for named, typed in _WORDS:
        for word in typed.split():
            assert named.split()[0].replace("~", " ") in search_terms(word.replace("~", " "))
