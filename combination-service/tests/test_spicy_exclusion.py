"""WBS 3.4.3: "매운 음식" leaves out chili in recipes, products, snacks and edits."""

from types import SimpleNamespace

import pytest

from app.services.allergens import exclusion_codes, name_allergen_codes, product_has
from app.services.combination_calculator import avoid_exclusions
from app.services.combination_catalog import parse_cat_i02_response
from app.services.generation_data import GenerationData, Source
from tests.generation_data_sample import source


@pytest.mark.parametrize("term", ["매운 음식", "매운 맛", "매운거", "매콤한 음식"])
def test_wordings_of_spicy_food(term):
    assert exclusion_codes([term]) == {"SPICY"}


@pytest.mark.parametrize(("name", "spicy"), [
    ("고춧가루", True), ("시험 고추장 500g", True), ("청양고추", True), ("배추김치", True), ("마라소스", True),
    ("시험 불닭 소스", True), ("시험 라면", True), ("[시험김치] 묵은지", True), ("시험 제육볶음", True),
    ("간장", False), ("파프리카", False), ("고추냉이", False), ("꽈리고추", False), ("시험 오이맛고추 150g", False),
    ("[시험김치] 어린이 백김치", False), ("궁중떡볶이", False), ("떡볶이떡", False), ("시험 닭볶음탕용 1kg", False),
    ("시험 안매운 카레", False), ("시험 마라스 소금", False), ("시험 마라스소금 110g", False),
    ("마라 스낵", True), ("마라스낵", True), ("마라 스프", True), ("마라맛 스낵", True), ("마라 카스테라", True),
    ("고구마 라떼", False), ("오이 고추장 무침", True), ("아삭고추장아찌", False), ("시험 떡볶이용 밀떡", False),
    ("시험 떡볶이용 소스", True), ("시험 핫도그", False), ("시험 한돈 제육용", False),
])
def test_spicy_names(name, spicy):
    assert product_has(name, (), set(), {"SPICY"}) is spicy
    assert ("SPICY" in name_allergen_codes([name])) is spicy


def test_refusing_spicy_food_leaves_out_the_recipe():
    data = GenerationData(Source.model_validate(source()))
    conditions = {"situation": "저녁", "dishes": [], "allergens": []}

    def menus(excludes):
        return {data.menu(kind, {**conditions, "excludes": excludes}, "COOK")
                for kind in ("DUDU_PICK", "SEASON", "PERSONAL", "DEFAULT")} - {None}

    assert any("김치찌개" in menu for menu in menus([]))
    assert menus(["매운 음식"]) and not any("김치찌개" in menu for menu in menus(["매운 음식"]))
    built = data.build(SimpleNamespace(type="DEFAULT"),
                       {**conditions, "dishes": ["연어구이"], "excludes": ["매운 음식"]}, "COOK")
    assert "SPICY" in built["avoid"]["nameCodes"]


def test_worker_reads_the_spicy_label_of_catalog():
    row = {"productId": "1", "name": "시험 소스", "semanticId": "SEM-1", "ingredients": [], "allergens": [],
           "saleStatus": "ON_SALE", "soldOut": False, "discountPrice": 1000, "catalogVersion": "v1",
           "sourceRevision": "1", "attributes": [{"attributeId": "9", "kind": "taste", "value": "매콤"}]}
    candidate, = parse_cat_i02_response(200, {"success": True, "error": None, "data": {"items": [row]}})
    request = SimpleNamespace(avoid_allergen_codes=frozenset(), avoid_terms=frozenset(),
                              avoid_name_codes=frozenset({"SPICY"}))
    assert avoid_exclusions(candidate, request) == ["EXCLUDED_TERM"]
    request.avoid_name_codes = frozenset({"MILK"})
    assert avoid_exclusions(candidate, request) == []


@pytest.mark.parametrize(("name", "attributes"), [
    ("시험 고추장", []), ("시험 소스", [{"attributeId": "9", "kind": "spiciness", "value": "매운맛"}]),
])
def test_editing_warns_about_a_spicy_product(name, attributes):
    from app.services.edit_catalog import Candidate

    item = Candidate(productId="1", name=name, saleStatus="ON_SALE", soldOut=False, attributes=attributes)
    assert item.review(((), ("매운 음식",)))["warnings"] == ["CANNOT_EAT"]
    assert item.review(((), ("우유",)))["warnings"] == []
