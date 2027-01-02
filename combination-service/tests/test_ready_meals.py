"""조리모드: ready-meal products on the cards and in the combination. All products are fictional."""

import asyncio
import json
import time
from types import SimpleNamespace

import httpx
import pytest

from app.core.config import Settings
from app.models.generation_job import CalculatedCombination
from app.services import generation_sources
from app.services.card_jobs import TYPES, Card
from app.services.combination_calculator import calculate_combination
from app.services.combination_catalog import (
    CatalogCandidateProvider,
    CatalogError,
    CombinationCandidate,
    parse_product_batch,
)
from app.services.combination_models import parse_calculation_input
from app.services.event_runtime import CardRun
from app.services.generation_data import GenerationData, Source, load_generation_data
from app.services.job_worker import run_one
from app.services.ready_meals import CurrentProducts, dish_name, one_slice
from app.services.situations import READY_FIRST, READY_SAID, SITUATIONS, find_situation
from tests.generation_data_sample import VERSION, source
from tests.test_event_cards import key
from tests.test_generation_input import accept, flow, snapshot_of  # noqa: F401

KEY = "test-internal-key"
IMAGE = "https://images.example/{}.jpg"


def meal(number, name, kind="MAIN", servings=None, contains=(), **options):
    return {
        "productId": f"90{number:02d}", "name": name, "kind": kind, "autoPick": True,
        "hasOptions": False, "servings": servings,
        "popularity": 50.0 - number,
        "containsCodes": list(contains), "mayContainCodes": [], "allergensKnown": True, **options,
    }


MEALS = [
    meal(1, "[시험] 함박스테이크 2인분", servings=2, contains=["PORK", "BEEF"]),
    meal(2, "[시험] 크림 파스타 600g", "NOODLE", contains=["MILK", "WHEAT"]),
    meal(3, "[시험] 리코타 샐러드", "SALAD", contains=["MILK"]),
    meal(4, "[시험] 월남쌈 밀키트 (2인분)", "KIT", 2, contains=["SHRIMP"]),
    meal(5, "[시험] 소고기 미역국 500g", "SOUP", contains=["BEEF"]),
    meal(6, "[시험] 새우볶음밥 2개입", "RICE", contains=["SHRIMP"]),
    meal(7, "[시험] 해장국 1인분", "SOUP", 1, contains=["BEEF"]),
    meal(8, "[시험] 모둠 덮밥", "RICE", allergensKnown=False),
    meal(9, "[시험] 수제 송편 600g", "SWEET", autoPick=False),
    meal(10, "[시험] 붕어빵 2종 (택1)", "SWEET", autoPick=False, hasOptions=True),
    meal(11, "[시험] 생크림 케이크", "SWEET", autoPick=False, contains=["MILK", "EGG", "WHEAT"]),
    meal(12, "[시험] 식물성 콩 볶음밥", "RICE", allergensKnown=False),
    meal(13, "[시험] 반반닭강정", "SNACK", autoPick=False),
    meal(14, "[시험] 초코스틱 만들기세트", "SWEET", autoPick=False, contains=["MILK"]),
    meal(15, "[시험] 쌀 가래떡 500g", "SWEET", autoPick=False),
]
# Only for the tests that name them, so that the choices above stay easy to read.
MORE = [
    meal(18, "[시험] 구슬 초콜렛 90g", "SWEET", autoPick=False),
    meal(19, "[시험] 초콜릿 컬렉션 9개입", "SWEET", autoPick=False),
    meal(20, "[시험] 과일 캔디 80g", "SWEET", autoPick=False),
    meal(16, "[시험] 레몬케이크 50g", "SWEET", autoPick=False),
    meal(17, "[시험] 막대사탕 2종", "SWEET", autoPick=False),
    meal(21, "[시험] 등심 탕수육", contains=["PORK"]),
    meal(22, "[시험] 막걸리 보쌈", contains=["PORK"]),
    meal(23, "[시험] LA 양념 갈비 500g", autoPick=False, contains=["BEEF"]),
    meal(24, "[시험] 모듬 소시지 410g", "SIDE", autoPick=False, contains=["PORK"]),
    meal(25, "[시험] 새우 소금구이 500g", autoPick=False, contains=["SHRIMP"]),
    meal(26, "[시험] 모듬 꼬치", autoPick=False, contains=["CHICKEN"]),
    meal(27, "[시험] 애호박 감자채전", "SIDE", contains=["WHEAT"]),
    meal(28, "[시험] 쇠고기 야채죽", "SOUP", contains=["BEEF"]),
    meal(29, "[시험] 큐브스테이크", contains=["BEEF"]),
    meal(30, "[시험] 매콤 떡볶이", "SNACK", contains=["WHEAT"]),
    meal(31, "[시험] 곤약 떡볶이", "SNACK", contains=["WHEAT"]),
    meal(32, "[시험] 당근케이크믹스 380g", "SWEET", autoPick=False, contains=["WHEAT"]),
    meal(33, "[시험] 핫케이크믹스 1kg", "SWEET", autoPick=False, contains=["WHEAT"]),
    meal(34, "[시험] 크리스마스 쿠키 만들기 세트", "SWEET", autoPick=False, contains=["WHEAT"]),
    meal(35, "[시험] 토이쿠키 만들기", "SWEET", autoPick=False, contains=["WHEAT"]),
    meal(36, "[시험] 버터 쿠키", "SWEET", autoPick=False, contains=["WHEAT"]),
    meal(37, "[시험] 호박찰떡", "SWEET", autoPick=False),
    meal(38, "[시험] 식물성 두부텐더", "SIDE", autoPick=False),
]
PRICES = {row["productId"]: 10000 for row in MEALS} | {"9003": 4000}


def ready_source():
    return source() | {"readyMeals": MEALS}


def rows(ids, **changes):
    """Catalog rows. changes: {product ID: fields that differ, or None when it is gone}."""
    known = {row["productId"]: row for row in MEALS}
    items = [
        {
            "productId": id_, "name": known[id_]["name"], "semanticId": None, "ingredients": [],
            "allergens": [{"allergenCode": code} for code in known[id_]["containsCodes"]],
            "price": PRICES[id_], "discountPrice": PRICES[id_], "saleStatus": "ON_SALE",
            "soldOut": False, "imageUrls": [IMAGE.format(id_)], "categoryId": "ready",
            "catalogVersion": VERSION, "sourceRevision": "0", **(changes.get(id_) or {}),
        }
        for id_ in ids if id_ in known and changes.get(id_, {}) is not None
    ]
    found = {row["productId"] for row in items}
    return {"items": items, "notFoundIds": [id_ for id_ in ids if id_ not in found]}


def catalog(calls=None, **changes):
    def answer(request):
        if calls is not None:
            calls.append(request)
        assert request.headers["X-Internal-Key"] == KEY
        data = rows(json.loads(request.content)["productIds"], **changes)
        return httpx.Response(200, json={"success": True, "data": data, "error": None})
    return httpx.MockTransport(answer)


def settings():
    return Settings(
        _env_file=None, db_password="test", internal_key=KEY, catalog_service_url="http://catalog"
    )


def asked(**conditions):
    return {
        "situation": "집들이", "headcount": 4, "dishes": [], "excludes": [], "allergens": [],
        "budget": {"type": "ANY", "amountKrw": None}, **conditions,
    }


def chosen(campaign=None, changes=None, said="", **conditions):
    ready = GenerationData(Source.model_validate(ready_source())).ready
    current = CurrentProducts(settings(), catalog(**(changes or {})))
    picks, _ = ready.choose(asked(**conditions), campaign, current, said)
    return ["+".join(row.dish for row in pick.meals) for pick in picks]


@pytest.mark.parametrize(("name", "dish"), [
    ("[비움] 소고기 미역국 460g (냉장)", "소고기 미역국"),
    ("[비움] 두부찌개 밀키트 (2인분)", "두부찌개"),
    ("[비움] 1++한우 된장찌개 260g", "1++한우 된장찌개"),
    ("[비움] 만두 400gx2", "만두"),
    ("교자 2종 (택1)", "교자"),
    ("500g", "500g"),
])
def test_dish_name_leaves_out_brand_and_amount(name, dish):
    assert dish_name(name) == dish


def test_the_situation_chooses_four_different_products():
    assert chosen() == ["함박스테이크", "크림 파스타", "리코타 샐러드", "월남쌈"]
    assert chosen(situation="추석")[0] == "수제 송편"
    assert chosen(situation="겨울 간식")[0] == "붕어빵"
    assert chosen(situation="생일")[:2] == ["소고기 미역국", "생크림 케이크"]
    # A cake or a rice cake is never a meal nobody asked for.
    assert not {"수제 송편", "생크림 케이크", "붕어빵"} & set(chosen(situation="일상 식사"))
    # Only sweets on a day for sweets, and only as many cards as there are.
    assert chosen(situation="화이트데이") == ["생크림 케이크"]


@pytest.mark.parametrize(("name", "expected"), [
    ("[시험] 레몬케이크 50g", True), ("[시험] 치즈케이크 조각케익 200g", True),
    ("[시험] 조각타르트 2개입 4종, 택1", True), ("[시험] 바나나케이크 7g*18개입", False),
    ("[시험] 치즈타르트 (40g X 5개입)", False), ("[시험] 파운드케이크 200g", False),
    ("[시험] 생크림 케이크", False), ("[시험] 버터쿠키 90g", False),
])
def test_one_slice_of_cake(name, expected):
    assert one_slice(ready_of([meal(1, name, "SWEET")]).by_id["9001"]) is expected


def test_chocolate_and_candy_for_their_days():
    assert lists_of("", situation="발렌타인데이")[0][:4] == ["초콜릿 컬렉션", "구슬 초콜렛", "토이쿠키", "생크림 케이크"]
    white_day = lists_of("", situation="화이트데이")[0]
    assert white_day[:4] == ["막대사탕", "과일 캔디", "토이쿠키", "생크림 케이크"]
    assert "레몬케이크" not in white_day  # One slice is no gift, but it can be asked for.
    assert "레몬케이크" in lists_of("", situation="화이트데이", dishes=["케이크"])[0]
    assert lists_of("", situation="화이트데이", dishes=["사탕"])[0] == ["막대사탕", "과일 캔디"]
    assert "구슬 초콜렛" in lists_of("", situation="발렌타인데이", dishes=["초콜릿"])[0]


def test_the_ready_meals_decided_for_a_situation_come_first():
    # 닭강정 is no 강정 for a day of sweets, but it is what to eat with a match.
    assert chosen(situation="빼빼로데이 홈베이킹")[:2] == ["초코스틱 만들기", "쌀 가래떡"]
    assert "반반닭강정" not in chosen(situation="빼빼로데이 홈베이킹")
    assert chosen(situation="경기 응원")[0] == "반반닭강정"
    labels = {row.label for row in SITUATIONS}
    assert set(READY_FIRST) | {label for label, _, _ in READY_SAID} <= labels
    # 요리모드 keeps its own dishes.
    chuseok = find_situation("추석")
    assert chuseok.menus_for("COOK") == chuseok.menus
    assert chuseok.menus_for("PREPARED")[0] == ("송편",)


@pytest.mark.parametrize(("said", "label", "first"), [
    ("주말에 글램핑 가", "캠핑", "큐브스테이크"),
    ("둘이 차박 여행", "캠핑", "볶음밥"),
    ("글램핑 말고 차박", "캠핑", "볶음밥"),
    ("가족이랑 캠핑", "캠핑", "바베큐폭립"),
    ("바다로 놀러 가", "피크닉", "핫도그"),
    ("한강 피크닉", "피크닉", "유부초밥"),
    ("자취방 집들이", "집들이", "떡볶이"),
    ("신혼집 집들이", "집들이", "바베큐폭립"),
    ("손님 오는데 술안주", "손님맞이", "어묵탕"),
    ("프로포즈 저녁", "데이트", "큐브스테이크"),
])
def test_the_users_words_tell_kinds_of_an_occasion_apart(said, label, first):
    known = find_situation(said)
    assert known.label == label  # The name of the situation and 요리모드 do not change.
    assert known.menus_for("COOK", said) == known.menus
    assert known.menus_for("PREPARED", said)[0][0] == first


def test_the_words_reach_the_choice_of_products():
    assert chosen(situation="캠핑", said="차박 가")[0] == "새우볶음밥"
    assert chosen(situation="캠핑", said="글램핑 가")[:2] == ["함박스테이크", "크림 파스타"]
    # A situation changed on the confirmation screen counts, not the old words.
    assert chosen(situation="추석", said="글램핑 가")[0] == "수제 송편"


def test_requested_dishes_are_never_replaced():
    assert chosen(dishes=["파스타"]) == ["크림 파스타"]
    assert chosen(dishes=["파스타", "미역국"]) == ["크림 파스타+소고기 미역국"]
    assert chosen(dishes=["파스타", "없는요리"]) == []
    assert chosen(dishes=["밀키트"]) == chosen()


def test_the_campaign_takes_the_second_card_only():
    assert chosen(campaign="추석") == ["함박스테이크", "수제 송편", "크림 파스타", "리코타 샐러드"]
    assert "수제 송편" not in chosen(campaign="추석", situation="캠핑")


@pytest.mark.parametrize(("conditions", "gone"), [
    ({"allergens": ["새우"]}, {"월남쌈", "새우볶음밥", "모둠 덮밥", "식물성 콩 볶음밥"}),
    ({"excludes": ["돼지고기"]}, {"함박스테이크", "모둠 덮밥"}),
    ({"excludes": ["매운 음식"]}, {"해장국"}),
    ({"excludes": ["파스타"]}, {"크림 파스타"}),
    ({"excludes": ["밥"]}, {"새우볶음밥", "모둠 덮밥", "식물성 콩 볶음밥"}),
])
def test_foods_to_avoid_are_in_no_card(conditions, gone):
    ready = GenerationData(Source.model_validate(ready_source())).ready
    left = {row.dish for row in ready._allowed(asked(**conditions))}
    assert not gone & left
    assert left


def test_a_vegan_only_gets_products_that_say_so():
    assert chosen(situation="일상 식사", excludes=["비건"]) == ["식물성 콩 볶음밥"]


def ready_of(meals):
    return GenerationData(Source.model_validate(source() | {"readyMeals": meals})).ready


def lists_of(said="", **conditions):
    """The meals in order, before Catalog is asked."""
    ready = ready_of(MEALS + MORE)
    lists, _ = ready._lists(asked(**conditions), None, said)
    return [[row.dish for row in ready._distinct(rows)] for rows in lists]


@pytest.mark.parametrize(("dish", "found"), [
    ("수육", ["막걸리 보쌈"]),  # Never 탕수육.
    ("감자전", ["애호박 감자채전"]),
    ("소고기죽", ["쇠고기 야채죽"]),
    ("빼빼로", ["초코스틱 만들기"]),
    ("호박 디저트", ["호박찰떡"]),
    ("스테이크", ["큐브스테이크", "함박스테이크"]),
    ("고기구이", ["LA 양념 갈비", "모듬 소시지", "모듬 꼬치"]),
    ("바베큐", ["LA 양념 갈비", "모듬 소시지", "새우 소금구이", "모듬 꼬치"]),
    ("연어 포케", []),
])
def test_a_dish_is_found_by_the_name_it_is_sold_under(dish, found):
    assert lists_of(dishes=[dish]) == [found]


def test_who_bakes_gets_something_to_bake():
    cake = {"situation": "생일 홈베이킹", "dishes": ["케이크"]}
    assert lists_of("케이크를 만들고 싶어", **cake) == [["당근케이크믹스", "생크림 케이크", "레몬케이크"]]
    cookies = lists_of("쿠키 구울래", situation="생일 홈베이킹", dishes=["쿠키"])[0]
    assert cookies == ["토이쿠키", "버터 쿠키"]
    cookies = lists_of("쿠키 구울래", situation="크리스마스 홈베이킹", dishes=["쿠키"])[0]
    assert cookies[:2] == ["크리스마스 쿠키 만들기", "토이쿠키"]
    assert lists_of(dishes=["쿠키"])[0][-1] == "버터 쿠키"
    assert lists_of("구워 줄래", situation="생일 홈베이킹")[0][:2] == ["당근케이크믹스", "토이쿠키"]


def test_year_end_snacks_leave_out_dried_raw_fish_when_told_so():
    year_end = find_situation("연말 모임")
    assert ("과메기초무침",) in year_end.menus_for("PREPARED", "해넘이 안주")
    assert ("과메기초무침",) not in year_end.menus_for("PREPARED", "해넘이 안주, 날생선은 빼줘")


def test_low_calorie_products_come_first_when_asked_for():
    assert lists_of(dishes=["떡볶이"])[0][0] == "매콤 떡볶이"
    assert lists_of("칼로리 낮은 떡볶이", dishes=["떡볶이"])[0][0] == "곤약 떡볶이"


def test_a_vegan_is_also_offered_side_dishes():
    assert lists_of(situation="일상 식사", excludes=["비건"]) == [["식물성 콩 볶음밥", "식물성 두부텐더"]]


def test_a_label_about_the_factory_only_does_not_clear_other_foods():
    """"같은 시설에서 제조" lists what is not in the food. The rest is simply not told."""
    sausage = meal(40, "[시험] 순한 프랑크", mayContainCodes=["CHICKEN", "SHRIMP"])
    left = lambda **conditions: ready_of([sausage])._allowed(asked(**conditions))
    assert left()
    assert left(excludes=["닭고기"])
    assert not left(excludes=["돼지고기"])
    assert not left(allergens=["새우"])
    assert not left(allergens=["우유"])


@pytest.mark.parametrize("allergy", ["참깨", "생선", "해산물", "아몬드", "견과류", "키위", "kiwi"])
def test_an_allergy_that_no_label_tells_gets_no_card(allergy):
    """Sesame and most fish need not be declared, so a label without them says nothing."""
    assert chosen(allergens=[allergy]) == []


@pytest.mark.parametrize("allergy", ["새우", "우유", "고등어", "조개류", "땅콩", "아황산류"])
def test_an_allergy_that_labels_must_declare_still_gets_cards(allergy):
    assert chosen(allergens=[allergy])


def picked(meals, prices, facts=None, **conditions):
    """Dishes and product IDs of the cards when Catalog gives these prices, or None: sold out."""
    def current(ids):
        return tuple(
            CombinationCandidate(
                id_, frozenset(), "SOLD_OUT" if prices[id_] is None else "ON_SALE", prices[id_] is None,
                prices[id_] or 1000, VERSION, "0", allergen_codes=frozenset(), **(facts or {}).get(id_, {}),
            ) for id_ in ids
        )
    picks, _ = ready_of(meals).choose(asked(**conditions), None, current)
    return [[row.productId for row in pick.meals] for pick in picks]


def test_another_size_is_offered_when_the_first_is_sold_out():
    soups = [meal(41, "[시험] 미역국 460g", "SOUP"), meal(42, "[시험] 미역국 1kg", "SOUP")]
    ask = {"dishes": ["미역국"]}
    assert picked(soups, {"9041": 5000, "9042": 9000}, **ask) == [["9041"]]
    assert picked(soups, {"9041": None, "9042": 9000}, **ask) == [["9042"]]
    cheap = {"budget": {"type": "CUSTOM", "amountKrw": 6000}}
    assert picked(soups, {"9041": 9000, "9042": 5000}, **ask, **cheap) == [["9042"]]


def test_the_budget_is_for_all_products_of_a_card():
    meals = [
        meal(43, "[시험] 김치찌개", "SOUP"), meal(44, "[시험] 두부 김치찌개", "SOUP"),
        meal(45, "[시험] 계란말이"), meal(46, "[시험] 치즈 계란말이"),
    ]
    prices = {"9043": 18000, "9044": 12000, "9045": 15000, "9046": 12000}
    ask = {"dishes": ["김치찌개", "계란말이"]}
    assert picked(meals, prices, **ask)[0] == ["9043", "9045"]
    cards = picked(meals, prices, **ask, budget={"type": "CUSTOM", "amountKrw": 25000})
    assert cards == [["9044", "9046"]]
    cards = picked(meals, prices, **ask, budget={"type": "CUSTOM", "amountKrw": 30000})
    assert cards == [["9044", "9046"], ["9043", "9046"]]
    # Over budget is still better than no answer.
    assert picked(meals, prices, **ask, budget={"type": "CUSTOM", "amountKrw": 20000})


def test_another_size_is_tried_before_going_over_the_budget():
    meals = [
        meal(41, "[시험] 미역국 1kg", "SOUP"), meal(42, "[시험] 미역국 460g", "SOUP"),
        meal(43, "[시험] 계란말이"),
    ]
    prices = {"9041": 15000, "9042": 9000, "9043": 8000}
    ask = {"dishes": ["미역국", "계란말이"]}
    assert picked(meals, prices, **ask, budget={"type": "CUSTOM", "amountKrw": 20000}) == [["9042", "9043"]]
    # The first size stays when it fits, and another size of the same meals is no other card.
    assert picked(meals, prices, **ask, budget={"type": "CUSTOM", "amountKrw": 23000}) == [["9041", "9043"]]


def test_a_card_of_two_meals_never_has_two_sizes_of_one():
    meals = [
        meal(44, "[시험] 김치볶음밥 600g"), meal(45, "[시험] 김치볶음밥 300g"), meal(46, "[시험] 유부초밥"),
    ]
    prices = {"9044": 10000, "9045": 9000, "9046": 11000}
    cards = picked(meals, prices, situation="첫 자취", budget={"type": "CUSTOM", "amountKrw": 20000})
    assert [sorted(card) for card in cards] == [["9045", "9046"]]


def test_the_search_for_a_set_within_the_budget_ends():
    """The dishes share their products, so only trying every set would tell that none fits."""
    word = "매콤한치즈김치볶음밥"
    dishes = [word[start:] for start in range(8)]
    meals = [meal(20 + n, f"[시험] {n}번 {word}", "RICE") for n in range(30)]
    prices = {row["productId"]: 5000 + 10 * n for n, row in enumerate(meals)}
    least = sum(sorted(prices.values())[:len(dishes)])
    start = time.perf_counter()
    cards = picked(meals, prices, dishes=dishes, budget={"type": "CUSTOM", "amountKrw": least - 10})
    assert time.perf_counter() - start < 5
    assert cards  # Over budget is still better than no answer.
    # An easy budget is not affected.
    cards = picked(meals, prices, dishes=dishes, budget={"type": "CUSTOM", "amountKrw": least * 2})
    assert len(cards[0]) == len(set(cards[0])) == len(dishes)


def test_a_plant_diet_does_not_hide_that_a_label_is_missing():
    assert chosen(situation="일상 식사", excludes=["비건"]) == ["식물성 콩 볶음밥"]
    for more in ({"excludes": ["비건", "땅콩"]}, {"excludes": ["채식", "땅콩"]},
                 {"excludes": ["비건"], "allergens": ["땅콩"]}):
        assert chosen(situation="일상 식사", **more) == []
    # Neither a taste nor a food without an allergen needs a label.
    assert chosen(situation="일상 식사", excludes=["비건", "매운 음식", "오이"]) == ["식물성 콩 볶음밥"]


def test_the_label_of_catalog_counts_for_an_exclusion_too():
    soups = [
        meal(47, "[시험] 맑은 국", "SOUP", contains=["SOY"]),
        meal(48, "[시험] 진한 국", "SOUP", contains=["SOY"]),
    ]
    prices = {"9047": 5000, "9048": 5000}
    facts = {"9047": {"contained_codes": frozenset({"SHRIMP"})}}
    assert picked(soups, prices, facts, dishes=["국"], excludes=["새우"]) == [["9048"]]


@pytest.mark.parametrize(("relation", "contained"), [("CONTAINS", {"SHRIMP"}), ("MAY_CONTAIN", set())])
def test_what_the_factory_also_handles_is_not_in_the_food(relation, contained):
    label = [{"allergenCode": "SHRIMP", "relationType": relation}]
    body = rows(["9001"], **{"9001": {"allergens": label}})
    row, = parse_product_batch(httpx.Response(200, json={"success": True, "data": body, "error": None}), ["9001"])
    assert row.allergen_codes == {"SHRIMP"}
    assert row.contained_codes == contained


def test_what_catalog_says_now_decides():
    first = "함박스테이크"
    sold_out = {"saleStatus": "SOLD_OUT", "soldOut": True}
    for change in (sold_out, None, {"discountPrice": None}):
        assert first not in chosen(changes={"9001": change})
    # A label or a taste that was added after the file was made.
    added = {"allergens": [{"allergenCode": "PEANUT"}]}
    assert first not in chosen(changes={"9001": added}, allergens=["땅콩"])
    hot = {"attributes": [{"value": "매콤"}]}
    assert first not in chosen(changes={"9001": hot}, excludes=["매운 음식"])
    with pytest.raises(CatalogError, match="CATALOG_VERSION_MISMATCH"):
        chosen(changes={"9001": {"catalogVersion": "other"}})


def test_products_within_the_budget_come_first():
    assert "함박스테이크" in chosen(budget={"type": "CUSTOM", "amountKrw": 10000})
    assert chosen(budget={"type": "CUSTOM", "amountKrw": 5000}) == ["리코타 샐러드"]
    assert len(chosen(budget={"type": "CUSTOM", "amountKrw": 1000})) == 4


def test_catalog_is_asked_twice_at_most():
    calls = []

    def down(request):
        calls.append(request)
        return httpx.Response(503, json={"success": False, "data": None, "error": {}})

    with pytest.raises(CatalogError, match="CATALOG_UNAVAILABLE"):
        CurrentProducts(settings(), httpx.MockTransport(down))(["9001"])
    assert len(calls) == 2


@pytest.mark.parametrize(("ids", "headcount"), [
    (["9001"], 1), (["9001"], 12), (["9003"], 4), (["9001", "9005"], 4),
])
def test_one_package_whatever_the_headcount(ids, headcount):
    data = GenerationData(Source.model_validate(ready_source()))
    asked_for = asked(headcount=headcount)
    built = data.build(SimpleNamespace(type="DEFAULT", meals=ids), asked_for, "PREPARED")
    request = parse_calculation_input({
        "requestId": "r", "eventCardId": "c", "headcount": headcount, "pantrySemanticIds": [],
        **{key: built[key] for key in (
            "catalogVersion", "recipe", "packageSpecs", "avoid", "quantityPolicy",
        )},
    })

    async def run():
        async with httpx.AsyncClient(base_url="http://catalog", transport=catalog()) as client:
            return await calculate_combination(
                request, CatalogCandidateProvider(client, KEY, data.purchases())
            )

    result = asyncio.run(run())
    assert result["status"] == "SUCCEEDED", result
    assert {row["productId"]: (row["quantity"], row["quantityBasis"]) for row in result["items"]} == {
        id_: (1, "ONE_SALES_UNIT_UNCONVERTED") for id_ in ids
    }
    assert result["totalAmount"] == sum(PRICES[id_] for id_ in ids)


@pytest.mark.parametrize(("relation", "asked_for", "status"), [
    ("CONTAINS", {"excludes": ["새우"]}, "PARTIAL"),
    ("MAY_CONTAIN", {"excludes": ["새우"]}, "SUCCEEDED"),
    ("CONTAINS", {"allergens": ["새우"]}, "PARTIAL"),
    ("MAY_CONTAIN", {"allergens": ["새우"]}, "PARTIAL"),
    ("CONTAINS", {}, "SUCCEEDED"),
])
def test_the_worker_reads_a_label_that_changed_after_the_card(relation, asked_for, status):
    data = GenerationData(Source.model_validate(ready_source()))
    built = data.build(SimpleNamespace(type="DEFAULT", meals=["9001"]), asked(**asked_for), "PREPARED")
    request = parse_calculation_input({
        "requestId": "r", "eventCardId": "c", "headcount": 4, "pantrySemanticIds": [],
        **{key: built[key] for key in (
            "catalogVersion", "recipe", "packageSpecs", "avoid", "quantityPolicy",
        )},
    })
    label = {"9001": {"allergens": [{"allergenCode": "SHRIMP", "relationType": relation}]}}

    async def run():
        async with httpx.AsyncClient(base_url="http://catalog", transport=catalog(**label)) as client:
            return await calculate_combination(
                request, CatalogCandidateProvider(client, KEY, data.purchases())
            )

    result = asyncio.run(run())
    assert result["status"] == status, result
    assert [row["productId"] for row in result["items"]] == (["9001"] if status == "SUCCEEDED" else [])


def test_a_card_whose_product_left_the_file_cannot_be_built():
    data = GenerationData(Source.model_validate(ready_source()))
    for meals in ((), ("9999",)):
        assert data.build(SimpleNamespace(type="DEFAULT", meals=meals), asked(), "PREPARED") is None


def test_a_card_whose_label_changed_in_the_file_cannot_be_built():
    card = SimpleNamespace(type="DEFAULT", meals=["9003"])
    changed = [
        row | {"containsCodes": ["MILK", "SHRIMP"]} if row["productId"] == "9003" else row
        for row in MEALS
    ]
    for meals, built in ((MEALS, True), (changed, False)):
        data = GenerationData(Source.model_validate(source() | {"readyMeals": meals}))
        for condition in ({"excludes": ["새우"]}, {"allergens": ["새우"]}):
            assert bool(data.build(card, asked(**condition), "PREPARED")) == built
        assert data.build(card, asked(), "PREPARED")


def test_a_file_without_ready_meals_is_still_read():
    data = GenerationData(Source.model_validate(source()))
    assert data.ready is None
    assert data.build(SimpleNamespace(type="DEFAULT"), asked(), "PREPARED") is None
    twice = source() | {"readyMeals": [MEALS[0], MEALS[0]]}
    with pytest.raises(ValueError):
        Source.model_validate(twice)


@pytest.fixture
def prepared(flow, tmp_path, monkeypatch):  # noqa: F811
    """The app in 조리모드 with a Catalog stand-in, and a picture maker that must not be used."""
    client, sessions, repo = flow
    path = tmp_path / "generation-data.json"
    path.write_text(json.dumps(ready_source(), ensure_ascii=False), encoding="utf-8")
    load_generation_data.cache_clear()
    config = client.app.state.settings
    monkeypatch.setattr(config, "generation_data_path", str(path))
    monkeypatch.setattr(config, "internal_key", KEY)
    changes = {}

    def no_images():
        raise AssertionError("조리모드 never makes a picture")

    runtime = client.app.state.shopping_jobs
    runtime.images = no_images
    runtime.products = lambda: CurrentProducts(config, catalog(**changes))
    real = httpx.AsyncClient
    monkeypatch.setattr(
        generation_sources.httpx, "AsyncClient",
        lambda **options: real(**options, transport=catalog(**changes)),
    )
    yield client, sessions, repo, changes
    load_generation_data.cache_clear()


def cards_of(client, utterance, **conditions):
    created = client.post("/api/v1/ai-shopping/requests", json={
        "inputType": "TEXT", "utterance": utterance, "cookMode": "PREPARED",
    })
    path = "/api/v1/ai-shopping/requests/" + created.json()["data"]["requestId"]
    confirmed = client.patch(
        path + "/conditions", json={"confirm": True, "date": "2027-06-01", **conditions}
    )
    assert confirmed.status_code == 200, confirmed.text
    job = client.post(path + "/event-cards", headers=key())
    assert job.status_code == 202, job.text
    return path, job.json()["data"]["jobId"], client.get(path + "/event-cards")


def test_from_the_cards_to_the_combination(prepared):
    client, sessions, repo, _ = prepared
    path, job_id, response = cards_of(client, "집들이 4명")
    cards = response.json()["data"]["cards"]
    assert [card["type"] for card in cards] == list(TYPES)
    # The same fields as in 요리모드: the product IDs stay in the database.
    assert all(set(card) == {
        "eventCardId", "type", "title", "description", "imageUrl", "imageStatus",
    } for card in cards)
    assert [(card["imageStatus"], card["imageUrl"]) for card in cards] == [
        ("READY", IMAGE.format(id_)) for id_ in ("9001", "9002", "9003", "9004")
    ]
    assert cards[0]["title"].endswith("· [시험] 함박스테이크")
    assert [card["description"] for card in cards] == [
        "간편식 · 2인분 상품 1개", "간편식 · 상품 1개", "델리 · 상품 1개", "밀키트 · 2인분 상품 1개",
    ]
    with sessions() as db:
        assert [Card.model_validate(card).meals for card in db.get(CardRun, job_id).cards] == [
            ("9001",), ("9002",), ("9003",), ("9004",),
        ]
    candidates = generation_sources.create_candidates(client.app.state.settings)
    for card, amount in zip(cards, (10000, 10000, 4000, 10000), strict=True):
        accepted = accept(client, path, card["eventCardId"])
        assert accepted.status_code == 202, accepted.text
        event = snapshot_of(sessions, accepted)["eventContext"]
        assert (event["mode"], event["imageUrl"]) == ("PREPARED", card["imageUrl"])
        assert asyncio.run(run_one(repo, candidates))
        job = client.get("/api/v1/ai-shopping/jobs/" + accepted.json()["data"]["jobId"])
        assert job.json()["data"]["status"] == "SUCCEEDED", job.text
        with sessions() as db:
            result = db.get(CalculatedCombination, job.json()["data"]["resultId"]).calculation
        assert result["totalAmount"] == amount


def test_fewer_cards_or_none(prepared):
    client, *_ = prepared
    _, _, response = cards_of(client, "집들이 4명", dishes=["파스타"])
    assert (response.status_code, response.json()["data"]["totalCount"]) == (200, 1)
    _, _, response = cards_of(client, "집들이 4명", dishes=["없는요리"])
    assert (response.status_code, response.json()["data"]["cards"]) == (200, [])


@pytest.mark.parametrize("images", [[], ["not a web address"]])
def test_a_product_without_a_picture_is_shown_without_one(prepared, images):
    client, _, _, changes = prepared
    changes["9001"] = {"imageUrls": images}
    _, _, response = cards_of(client, "집들이 4명")
    first = response.json()["data"]["cards"][0]
    assert (first["imageStatus"], first["imageUrl"]) == ("FAILED", None)


def test_cards_fail_when_catalog_has_other_products(prepared):
    client, _, _, changes = prepared
    changes["9001"] = {"catalogVersion": "other"}
    _, job_id, response = cards_of(client, "집들이 4명")
    assert response.status_code == 404
    job = client.get(f"/api/v1/ai-shopping/jobs/{job_id}").json()["data"]
    assert (job["status"], job["errorCode"]) == ("FAILED", "EVENT_CARD_GENERATION_FAILED")
