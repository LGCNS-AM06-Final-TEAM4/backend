"""Allergy wording from the user's sentence to the recipes and products it rules out."""

from datetime import date

import pytest

from app.services.edit_catalog import Candidate, normalize_allergy_codes
from app.services.generation_data import GenerationData, Source
from app.services.shopping_extract import extract_rules, merge_conditions
from tests.generation_data_sample import line, recipe, source
from tests.test_generation_data import build, picked

TODAY = date(2026, 12, 27)


def pantry(*foods, dishes=None):
    """One recipe per food. Every food is sold as one product without any allergen label."""
    data = source()
    data["ingredients"], data["products"], data["recipes"] = {}, {}, []
    for number, (name, words, product) in enumerate(foods, 1):
        key = f"P{number}"
        data["ingredients"][f"SEM-{key}"] = {"name": name, "words": words, "productIds": [key]}
        data["products"][key] = {"name": product, "quantity": None, "unit": None, "allergenCodes": []}
        dish = (dishes or {}).get(name, f"요리{number}")
        data["recipes"].append(recipe(name, dish, line(1, name, key)))
    data["situations"] = []
    return data


def left(data, **conditions):
    """Names of the foods that can still be recommended."""
    supplier = GenerationData(Source.model_validate(data))
    excludes, allergens = (set(conditions.get(key, ())) for key in ("excludes", "allergens"))
    blocked, rejected = supplier._blocked(excludes, allergens)
    units = supplier.package_units(rejected)
    return {row.recipeId for row in supplier._candidates(excludes, allergens, blocked, units)}


SEA = ["수산물", "해물", "해산물"]
FOODS = pantry(
    ("연어", SEA, "노르웨이 연어"), ("멸치육수", [], "국물용 육수"), ("캔참치", [], "라이트 스탠다드"),
    ("어묵", [], "사각 어묵"), ("새우", SEA, "흰다리새우"), ("바지락", SEA, "바지락"), ("굴소스", [], "프리미엄 소스"),
    ("문어", SEA, "자숙 문어"), ("미역", SEA, "자른 미역"), ("호두", [], "호두"), ("피스타치오", [], "피스타치오"),
    ("식빵", [], "우리 식빵"), ("보리", [], "찰보리"), ("쌀", [], "백미"), ("치맛살", [], "한우 치맛살"),
)
FISH = {"연어", "멸치육수", "캔참치", "어묵"}
SHELLS = {"새우", "바지락", "굴소스", "문어"}
ALL = {row["recipeId"] for row in FOODS["recipes"]}


@pytest.mark.parametrize(("term", "blocked"), [
    ("생선", FISH), ("어류", FISH),
    ("해산물", FISH | SHELLS | {"미역"}), ("해물", FISH | SHELLS | {"미역"}), ("어패류", FISH | SHELLS),
    ("갑각류", {"새우"}), ("조개", {"바지락", "굴소스"}),
    ("견과류", {"호두", "피스타치오"}), ("견과", {"호두", "피스타치오"}),
    ("콩", {"굴소스"}), ("우유", {"식빵"}),
    ("밀", {"어묵", "굴소스", "식빵"}), ("글루텐", {"어묵", "굴소스", "식빵", "보리"}),
])
def test_allergy_word_blocks_unlabeled_food_and_nothing_else(term, blocked):
    assert ALL - left(FOODS, allergens=[term]) == blocked


def test_not_eating_fish_also_means_no_shrimp_or_shellfish():
    assert ALL - left(FOODS, excludes=["생선"]) == FISH | SHELLS
    assert "새우" in left(FOODS, allergens=["생선"])


def test_one_fish_or_shrimp_does_not_block_the_rest_of_the_sea():
    assert ALL - left(FOODS, allergens=["고등어"]) == set()
    assert ALL - left(FOODS, allergens=["연어"]) == {"연어"}
    assert ALL - left(FOODS, allergens=["새우"]) == {"새우"}


def test_dish_name_counts_when_the_source_forgot_the_ingredient():
    data = pantry(("깨소금", [], "깨소금"), dishes={"깨소금": "꼬막무침"})
    assert left(data) == {"깨소금"}
    assert left(data, allergens=["해산물"]) == left(data, allergens=["조개"]) == set()


def test_perilla_dish_is_not_sesame():
    data = pantry(("미역", [], "미역"), ("깨", [], "깨"), dishes={"미역": "들깨미역국"})
    assert left(data, allergens=["참깨"]) == {"미역"}


def test_product_that_names_a_fish_is_not_bought_for_another_ingredient():
    data = source()
    data["products"]["0000502"]["name"] = "시험 멸치 간장"
    built = build(data=data, dishes=["파프리카파스타"], allergens=["생선"])
    # The worker checks these words again on the names Catalog returns.
    assert {"생선", "멸치", "연어"} <= set(built["avoid"]["terms"])
    assert {"FISH", "MACKEREL"} <= set(built["avoid"]["allergenCodes"])
    supplier = GenerationData(Source.model_validate(data))
    assert "0000502" in supplier._blocked(set(), {"생선"})[1]


def test_gluten_free_products_are_kept():
    data = source()
    data["products"]["0000401"]["name"] = "글루텐프리 시험 양파"
    data["recipes"] = [recipe("R-ONION", "양파구이", line(1, "양파", "ONION"))]
    data["situations"] = []
    assert picked(data=data, dishes=["양파구이"], excludes=["글루텐"]) == "R-ONION"
    assert build(data=data, dishes=["양파구이"], excludes=["글루텐"])["avoid"]["terms"] == []


def warnings(name, ingredient=None, allergies=(), exclusions=()):
    candidate = Candidate(
        productId="1", name=name, saleStatus="ON_SALE", soldOut=False,
        ingredients=[{"name": ingredient}] if ingredient else [],
    )
    return candidate.review((set(allergies), set(exclusions)))["warnings"]


def test_item_editing_warns_about_the_same_foods():
    # Neither product has a label or the user's word in its name.
    assert warnings("노르웨이 연어 200g", allergies=["생선"]) == ["ALLERGY"]
    assert warnings("흰다리살 500g", "새우", allergies=["갑각류"]) == ["ALLERGY"]
    assert warnings("흰다리살 500g", "새우", exclusions=["생선"]) == ["CANNOT_EAT"]
    assert warnings("구운 간식", "캐슈넛", allergies=["견과"]) == ["ALLERGY"]
    assert warnings("흰다리살 500g", "새우", allergies=["생선"]) == []
    assert warnings("한우 치맛살", "치맛살", allergies=["생선"]) == []
    assert warnings("글루텐프리 쌀과자", exclusions=["글루텐"]) == []


@pytest.mark.parametrize(("text", "allergens", "excludes"), [
    ("한 명은 견과류 알레르기야", ["견과류"], []),
    ("견과류 갑각류 알레르기 있어요", ["견과류", "갑각류"], []),
    ("밀가루랑우유 알레르기 있어", ["밀가루", "우유"], []),
    ("생선이랑 해산물 알러지 있어요", ["생선", "해산물"], []),
    ("생선 알레르기는 없어요", [], []),
    ("케이크를 만들고 싶은데 글루텐 프리여야 해", [], ["글루텐"]),
    ("글루텐프리로 하고 땅콩은 빼줘", [], ["땅콩", "글루텐"]),
    ("글루텐 프리 아니어도 돼", [], []),
])
def test_allergy_words_are_read_from_the_sentence(text, allergens, excludes):
    found = extract_rules(text, TODAY)
    assert (found.allergens, found.excludes) == (allergens, excludes)


def test_model_wording_for_gluten_free_becomes_one_exclusion():
    text = "글루텐 프리로 부탁해"
    merged = merge_conditions(
        text, extract_rules(text, TODAY), '{"excludes": ["글루텐 프리"]}', today=TODAY
    )
    assert merged.excludes == ["글루텐"]


def test_group_words_reach_catalog_labels():
    assert {"FISH", "MACKEREL"} <= normalize_allergy_codes(["생선"])
    assert not {"SHRIMP", "SHELLFISH"} & normalize_allergy_codes(["생선"])
    assert {"FISH", "CRUSTACEAN", "SHRIMP", "MOLLUSC", "SQUID"} <= normalize_allergy_codes(["해산물"])
    assert normalize_allergy_codes(["견과"]) == normalize_allergy_codes(["견과류"])
    assert "WHEAT" in normalize_allergy_codes(["글루텐"])
