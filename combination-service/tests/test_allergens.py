"""Allergy wording from the user's sentence to the recipes and products it rules out."""

from datetime import date
from types import SimpleNamespace

import pytest

from app.services.allergens import (
    compact,
    in_product_name,
    label_codes,
    name_allergen_codes,
    product_has,
)
from app.services.combination_calculator import avoid_exclusions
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
    assert built["avoid"]["terms"] == ["생선"]
    assert "OTHER_FISH" in built["avoid"]["nameCodes"]
    assert {"FISH", "MACKEREL"} <= set(built["avoid"]["allergenCodes"])
    supplier = GenerationData(Source.model_validate(data))
    assert "0000502" in supplier._blocked(set(), {"생선"})[1]


def test_gluten_free_products_are_kept():
    data = source()
    data["products"]["0000401"]["name"] = "글루텐프리 시험 양파"
    data["recipes"] = [recipe("R-ONION", "양파구이", line(1, "양파", "ONION"))]
    data["situations"] = []
    assert picked(data=data, dishes=["양파구이"], excludes=["글루텐"]) == "R-ONION"
    avoid = build(data=data, dishes=["양파구이"], excludes=["글루텐"])["avoid"]
    assert (avoid["terms"], avoid["nameCodes"]) == ([], ["BARLEY", "WHEAT"])


# The ingredient's own name says nothing about what is in the product.
@pytest.mark.parametrize(("product", "conditions", "sold"), [
    ("새우소스", {"allergens": ["갑각류"]}, False),
    ("새우소스", {"allergens": ["새우"]}, False),
    ("새우소스", {"allergens": ["게"]}, True),  # shrimp is not crab
    ("랍스터 소스", {"allergens": ["갑각류"]}, False),
    ("바지락 소스", {"allergens": ["조개류"]}, False),
    ("호두 소스", {"allergens": ["견과류"]}, False),
    ("치즈 소스", {"allergens": ["유제품"]}, False),
    ("새우소스", {"excludes": ["해산물"]}, False),
    ("낙지 소스", {"excludes": ["생선"]}, False),
    ("베이컨 소스", {"excludes": ["고기"]}, False),
    ("새우소스", {"allergens": ["견과류"]}, True),
    ("파스타소스", {"allergens": ["밀"]}, True),  # goes with pasta
    ("비건 치즈소스", {"allergens": ["우유"]}, True),
    ("비건 치즈소스", {"allergens": ["치즈"]}, False),  # the user's own word always counts
    ("비건 새우소스", {"excludes": ["비건"]}, True),
    ("꿀맛 소스", {"excludes": ["비건"]}, True),  # "delicious", not honey
    ("꿀 맛있는 소스", {"excludes": ["비건"]}, False),
    ("비건 치즈소스", {"excludes": ["치즈"]}, False),
    ("글루텐프리 어묵소스", {"allergens": ["생선"]}, False),  # it promises no wheat, not no fish
    ("글루텐프리 간장소스", {"allergens": ["대두"]}, False),
    ("글루텐프리 간장소스", {"allergens": ["밀"]}, True),
    ("비건 케이크소스", {"allergens": ["밀"]}, False),
    # A promise is about the food next to it, not everything sold together.
    ("비건면 + 새우소스 세트", {"allergens": ["갑각류"]}, False),
    ("새우소스 & 비건면", {"allergens": ["갑각류"]}, False),
    ("비건면과 새우소스", {"allergens": ["갑각류"]}, False),
    ("비건면 새우소스 세트", {"allergens": ["갑각류"]}, False),
    ("비건 치즈소스 + 비건 버터", {"allergens": ["우유"]}, True),
    ("비건 치즈소스 1+1", {"allergens": ["우유"]}, True),
    ("비건 치즈소스, 200g", {"allergens": ["우유"]}, True),
    ("논비건 치즈소스", {"allergens": ["우유"]}, False),
    ("논비건 치즈소스 + 비건 버터", {"allergens": ["우유"]}, False),
    ("비건 버터 + 논 비건 치즈소스", {"allergens": ["우유"]}, False),
    ("비건 아님 치즈소스", {"allergens": ["우유"]}, False),
    # "1+1" or a size after a bundle does not show where its foods are divided.
    ("비건면 새우소스 세트 1+1", {"allergens": ["갑각류"]}, False),
    ("비건면 새우소스 세트 2 + 1", {"allergens": ["갑각류"]}, False),
    ("비건면 새우소스 세트, 2인분", {"allergens": ["갑각류"]}, False),
    ("비건면 새우소스 1+1 세트", {"allergens": ["갑각류"]}, False),
    ("비건면 새우소스 １＋１ 세트", {"allergens": ["갑각류"]}, False),
    ("비건 치즈소스 (배송비 포함)", {"allergens": ["우유"]}, True),
    ("비건면 1+1 새우소스", {"allergens": ["갑각류"]}, False),
    ("비건면 (새우소스 동봉)", {"allergens": ["갑각류"]}, False),
    ("비건면 ＋ 새우소스", {"allergens": ["갑각류"]}, False),
    ("비건면＆새우소스", {"allergens": ["갑각류"]}, False),
    ("비건면／새우소스", {"allergens": ["갑각류"]}, False),
    ("비건면，새우소스", {"allergens": ["갑각류"]}, False),
    ("비건 치즈소스 ＋ 비건 버터", {"allergens": ["우유"]}, True),
    # One-letter foods, which generation once let through and editing warned about.
    ("게 소스", {"allergens": ["게"]}, False),
    ("게소스 200g", {"allergens": ["게"]}, False),
    ("게 소스", {"allergens": ["갑각류"]}, False),
    ("닭 소스", {"excludes": ["고기"]}, False),
    ("[시험] 통밀 소스", {"allergens": ["밀"]}, False),
    ("대파 소스", {"excludes": ["파"]}, False),
    ("게추출물 소스", {"allergens": ["게"]}, False),
    ("게농축액 소스", {"allergens": ["갑각류"]}, False),
    ("닭육수팩", {"allergens": ["닭고기"]}, False),
    ("닭칼국수 소스", {"allergens": ["닭"]}, False),
    ("굴엑기스 소스", {"allergens": ["굴"]}, False),
    ("게와 버섯 소스", {"allergens": ["게"]}, False),
    ("멍게추출물 소스", {"allergens": ["게"]}, True),
    ("성게알 소스", {"allergens": ["게"]}, True),
    ("메밀추출물 소스", {"allergens": ["밀"]}, True),
    ("맛있게 매운 소스", {"allergens": ["게"]}, True),
    ("멍게 소스", {"allergens": ["게"]}, True),
    ("굴비 소스", {"allergens": ["굴"]}, True),
    ("메밀 소스", {"allergens": ["밀"]}, True),
    ("양파 소스", {"excludes": ["파"]}, True),
])
def test_product_name_is_searched_for_every_food_of_a_group(product, conditions, sold):
    data = pantry(("소스", [], product))
    assert data["products"]["P1"]["allergenCodes"] == []
    assert left(data, **conditions) == ({"소스"} if sold else set())
    # The worker judges the name Catalog returns in the same way.
    said, codes = GenerationData._in_names(
        *(set(conditions.get(key, ())) for key in ("excludes", "allergens"))
    )
    request = SimpleNamespace(
        avoid_allergen_codes=frozenset(), avoid_terms=said, avoid_name_codes=codes
    )
    assert (avoid_exclusions(SimpleNamespace(name=product, ingredient_names=("소스",)), request) == []) == sold
    warned = warnings(
        product, allergies=conditions.get("allergens", ()), exclusions=conditions.get("excludes", ())
    )
    assert (warned == []) == sold


# Words found in names of unlabeled products, and other foods in which the same letters turn up.
@pytest.mark.parametrize(("product", "allergen", "sold"), [
    ("[시험] 쉬림프투움바파스타", "새우", False),
    ("[시험] 갈릭 감바스", "새우", False),
    ("[시험] 로얄크랩 100g*2", "게", False),
    ("[시험] 유기농 자유방목 유정란 10구", "계란", False),
    ("[시험] 무항생제 1+등급란 L(대란) 20구", "계란", False),
    ("[시험] XL(특란) 10구", "계란", False),
    ("[시험] 요리란 (난백)", "계란", False),
    ("[시험] 촉촉한 반숙란", "계란", False),
    ("[시험] 구운란 20구", "계란", False),
    ("[시험] 훈제란 20구", "계란", False),
    ("[시험] 에그 샌드위치", "계란", False),
    ("[시험] 모짜렐라 돈카츠 450g", "우유", False),
    ("[시험] 체다 슬라이스", "우유", False),
    ("[시험] 분유 1단계 750g", "우유", False),
    ("[시험] 리코타 샐러드", "우유", False),
    ("[시험] 부라타 125g", "우유", False),
    ("[시험] 까망베르 2종", "우유", False),
    ("[시험] 파마산 150g", "우유", False),
    ("[시험] 그라나 파다노 200g", "우유", False),
    ("[시험] 고르곤졸라 피칸테", "우유", False),
    ("[시험] 그뤼에르 200g", "우유", False),
    ("[시험] 바닐라 라떼", "우유", False),
    ("[시험] 피넛버터 473mL", "땅콩", False),
    ("[시험] 치즈 돈까스", "돼지고기", False),
    ("[시험] 더티 돈가스", "돼지고기", False),
    ("[시험] 등심 돈카츠 2입 (소스포함)", "돼지고기", False),
    ("[시험] 등심 돈까스 소스포함", "돼지고기", False),
    ("[시험] 하몽 슬라이스", "돼지고기", False),
    ("[시험] 찹쌀탕수육", "돼지고기", False),
    ("[시험] 비프 카레", "소고기", False),
    ("[시험] 왕갈비탕", "소고기", False),
    ("[시험] 돈까스 소스", "대두", False),
    ("[시험] 에그레히오 올리브오일", "계란", True),
    ("[시험] 식물성분유래 추출물", "우유", True),
    ("[시험] 비건 모짜렐라 슈레드", "우유", True),
    ("[시험] 멜라테닌 정", "우유", True),
    ("[시험] 베이비 프로바이오틱스", "소고기", True),
    ("[시험] 돈까스 소스", "돼지고기", True),
    ("[시험] 두부 탕수육", "돼지고기", True),
    ("[시험] 통가슴살 탕수육", "돼지고기", True),
    ("[시험] 황태 탕수육", "돼지고기", True),
    ("[시험] 소고기 등갈비 500g", "돼지고기", True),
    ("[시험] 등갈비 500g", "돼지고기", False),
    ("[시험] 돼지 등갈비", "돼지고기", False),
    ("[시험] 품절대란 쌀 10kg", "계란", True),
    ("[시험] 칼라브리아 페퍼", "우유", True),
    ("[시험] 현미소면", "대두", True),
])
def test_everyday_product_words_give_the_allergen_away(product, allergen, sold):
    data = pantry(("시험 재료", [], product))
    assert left(data, allergens=[allergen]) == ({"시험 재료"} if sold else set())
    assert (warnings(product, allergies=[allergen]) == []) == sold
    # Linked ingredients and dishes are read by their own names.
    codes = normalize_allergy_codes([allergen])
    assert name_allergen_codes([product]).isdisjoint(codes) == sold


def test_names_that_only_sound_like_an_allergen_are_kept():
    data = pantry(
        ("김", [], "구운 곱창김"), ("건새우", [], "국산 보리새우"), ("주키니", [], "돼지호박"),
        ("홍두깨살", [], "한우 홍두깨"),
    )
    assert left(data, excludes=["고기"]) == {"김", "건새우", "주키니"}  # 홍두깨 is beef
    assert left(data, allergens=["참깨"]) == {"김", "건새우", "주키니", "홍두깨살"}
    assert "건새우" in left(data, excludes=["글루텐"])


@pytest.mark.parametrize("food", ["치맛살", "치마살", "소고기치맛살", "한우 치맛살", "치맛살구이"])
def test_skirt_steak_is_beef_and_not_crab_stick(food):
    data = pantry((food, [], food), ("맛살", [], "시험 맛살"))
    for word in ("고기", "채식", "비건", "소고기"):
        assert food not in left(data, excludes=[word])
        assert warnings(food, food, exclusions=[word]) == ["CANNOT_EAT"]
    assert food not in left(data, allergens=["소고기"])
    for allergen in ("생선", "게", "갑각류"):
        assert left(data, allergens=[allergen]) == {food}
        assert warnings(food, food, allergies=[allergen]) == []
    assert left(data, excludes=["맛살"]) == {food}
    assert left(data, excludes=[compact("치맛살")]) == {"맛살"}


@pytest.mark.parametrize(("food", "code"), [
    ("소등심", "BEEF"), ("우목심", "BEEF"), ("돈등심", "PORK"), ("한돈사태", "PORK"), ("등갈비", "PORK"),
    ("삼계탕육수", "CHICKEN"), ("조갯살", "SHELLFISH"),
])
def test_cuts_and_other_spellings_are_known(food, code):
    assert code in name_allergen_codes([food])


@pytest.mark.parametrize(("food", "conditions", "sold"), [
    ("비건면과 새우소스", {"allergens": ["갑각류"]}, False),
    ("비건면 + 새우소스", {"allergens": ["새우"]}, False),
    ("비건면과 새우소스", {"excludes": ["해산물"]}, False),
    ("비건면과 새우소스", {"allergens": ["우유"]}, True),
    ("게추출물", {"allergens": ["게"]}, False),
    ("닭육수팩", {"excludes": ["고기"]}, False),
    ("멍게", {"allergens": ["게"]}, True),
    ("보리새우", {"allergens": ["새우"]}, False),
    ("보리새우", {"excludes": ["글루텐"]}, True),
])
def test_linked_ingredient_is_judged_alike_by_all_steps(food, conditions, sold):
    data = pantry((food, [], "혼합 상품"), ("채소", [], "다른 상품"))
    # The product is also bought for an ingredient that is fine.
    data["ingredients"]["SEM-P2"]["productIds"].append("P1")
    supplier = GenerationData(Source.model_validate(data))
    excludes, allergens = (set(conditions.get(key, ())) for key in ("excludes", "allergens"))
    blocked, rejected = supplier._blocked(excludes, allergens)
    assert ("SEM-P1" not in blocked, "P1" not in rejected) == (sold, sold)
    said, codes = supplier._in_names(excludes, allergens)
    candidate = SimpleNamespace(name="혼합 상품", ingredient_names=("채소", food))
    request = SimpleNamespace(
        avoid_allergen_codes=frozenset(), avoid_terms=said, avoid_name_codes=codes
    )
    assert (avoid_exclusions(candidate, request) == []) == sold
    assert (warnings("혼합 상품", food, allergies=allergens, exclusions=excludes) == []) == sold


def test_long_repeated_name_is_judged_quickly():
    # Exponential matching would not finish within any test run.
    for name in ("게" + "추출액" * 200 + "비", "게" + "농축액" * 200 + "비", "국산" * 200 + "비"):
        assert not in_product_name(name, {"게"}, {"CRAB"})
    assert in_product_name("국산 게추출액농축액", {"게"}, {"CRAB"})


def test_names_that_end_like_a_one_letter_allergen():
    for food in ("메밀", "오트밀", "비건 메밀과 쌀 샐러드"):
        assert "WHEAT" not in name_allergen_codes([food])
    for food in ("밀", "통밀", "비건 통밀과 쌀 샐러드", "메밀국수"):
        assert "WHEAT" in name_allergen_codes([food])
    assert "CRAB" not in name_allergen_codes(["멍게", "성게"])
    assert "CRAB" in name_allergen_codes(["꽃게"])


def test_vegan_dish_is_judged_by_its_ingredients_not_by_the_word_cake():
    def cakes(*foods):
        data = pantry(*((food, [], f"시험 {food}") for food in foods))
        lines = [line(n, food, f"P{n}") for n, food in enumerate(foods, 1)]
        data["recipes"] = [recipe("R-CAKE", "비건 초코케이크", *lines)]
        return data

    plain = cakes("현미가루", "두유")
    for conditions in ({"excludes": ["비건"]}, {"allergens": ["계란"]}, {"allergens": ["우유"]}):
        assert left(plain, **conditions) == {"R-CAKE"}
        # "비건" in the name does not cover an ingredient that says otherwise.
        assert left(cakes("현미가루", "달걀", "버터"), **conditions) == set()
    # It promises nothing about wheat, and other cakes are still taken to have egg and milk.
    assert left(plain, allergens=["밀"]) == set()
    plain["recipes"][0]["name"] = "초코케이크"
    assert left(plain, excludes=["비건"]) == left(plain, allergens=["계란"]) == set()


def warnings(name, ingredient=None, allergies=(), exclusions=()):
    candidate = Candidate(
        productId="1", name=name, saleStatus="ON_SALE", soldOut=False,
        ingredients=[{"name": ingredient}] if ingredient else [],
    )
    return candidate.review((set(allergies), set(exclusions)))["warnings"]


def test_item_editing_reads_the_wheat_label_for_gluten_free_only():
    pepper = Candidate(
        productId="1", name="시험 후추", saleStatus="ON_SALE", soldOut=False,
        ingredients=[{"name": "후추"}], allergens=[{"allergenCode": "WHEAT", "relationType": "MAY_CONTAIN"}],
    )
    assert pepper.review((set(), {"글루텐"}))["warnings"] == ["CANNOT_EAT"]
    assert pepper.review((set(), {"밀가루"}))["warnings"] == []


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


def labeled(*foods):
    """pantry() with a meat label on each product: (ingredient, product, labels)."""
    data = pantry(*((food, [], product) for food, product, _ in foods))
    for product, (_, _, codes) in zip(data["products"].values(), foods, strict=True):
        product["allergenCodes"] = codes
    return data


@pytest.mark.parametrize(("food", "labels", "term", "sold"), [
    # The name does not say which animal it is, so the label does.
    ("목살", ["PORK"], "돼지고기", False),
    ("등심", ["PORK"], "돼지고기", False),
    ("안심", ["BEEF"], "소고기", False),
    ("앞다리살", ["PORK"], "돼지고기", False),
    ("만두", ["PORK"], "돼지고기", False),
    ("잠봉", ["PORK"], "돼지고기", False),
    ("페퍼로니", ["PORK"], "돼지고기", False),
    ("소시지", ["PORK", "BEEF"], "소고기", False),
    ("슬라이스햄", ["PORK", "CHICKEN"], "닭고기", False),
    ("미트볼", ["BEEF"], "소고기", False),
    ("등심", ["BEEF"], "돼지고기", True),
    # Without a label the usual meat is assumed.
    ("목살", [], "돼지고기", False),
    ("앞다리살", [], "돼지고기", False),
    ("만두", [], "돼지고기", False),
    ("새우만두", [], "돼지고기", False),
    ("채끝", [], "소고기", False),
    ("국거리", [], "소고기", False),
    ("등심", [], "고기", False),
    ("미트볼", [], "채식", False),
    ("두부 동그랑땡", [], "고기", True),
    # The name tells the animal: a label of the same factory adds nothing.
    ("닭목살", ["PORK"], "돼지고기", True),
    ("닭목살", [], "닭고기", False),
    ("한우 등심", ["PORK", "BEEF"], "돼지고기", True),
    ("한우 앞다리살", ["PORK"], "돼지고기", True),
    ("소고기 국거리", ["PORK"], "돼지고기", True),
    ("돼지고기 앞다리살", ["BEEF"], "소고기", True),
    ("연어 스테이크", ["BEEF"], "소고기", True),
    ("미역국거리", [], "소고기", True),
    ("만두피", ["PORK"], "돼지고기", True),
    ("비건 만두", ["PORK"], "돼지고기", True),
    ("식물성 만두", [], "돼지고기", True),
    ("햄프씨드", ["PORK"], "돼지고기", True),
    ("돈까스소스", ["PORK"], "돼지고기", True),
    ("돈까스 소스포함", ["BEEF"], "소고기", False),
    ("돈까스 소스(포함)", ["PORK"], "돼지고기", False),
    ("국거리용 미역", [], "소고기", True),
    ("국거리 300g + 버섯 100g 세트", [], "소고기", False),
    ("식물성 만두 + 새우만두 세트", [], "돼지고기", False),
    ("식물성 만두 새우만두 세트", [], "돼지고기", False),
    ("쌀가루", ["PORK"], "돼지고기", True),
    ("곤약", ["BEEF"], "소고기", True),
])
def test_meat_label_counts_where_the_name_leaves_the_animal_open(food, labels, term, sold):
    data = labeled((food, f"[시험] {food} 300g", labels))
    assert left(data, excludes=[term]) == ({food} if sold else set())
    said, codes = GenerationData._in_names({term}, set())
    candidate = SimpleNamespace(
        name=f"[시험] {food} 300g", ingredient_names=(food,), allergen_codes=frozenset(labels)
    )
    request = SimpleNamespace(
        avoid_allergen_codes=frozenset(), avoid_terms=said, avoid_name_codes=codes
    )
    assert (avoid_exclusions(candidate, request) == []) == sold
    review = Candidate(
        productId="1", name=candidate.name, saleStatus="ON_SALE", soldOut=False,
        ingredients=[{"name": food}], allergens=[{"allergenCode": code} for code in labels],
    ).review((set(), {term}))
    assert (review["warnings"] == []) == sold


def test_unlabeled_cut_is_not_bought_when_the_others_say_pork():
    data = labeled(("등심", "시험 등심 1", ["PORK"]), ("쌀", "시험 등심 2", []))
    data["ingredients"]["SEM-P1"]["productIds"].append("P2")
    assert "등심" not in left(data, excludes=["돼지고기"])
    assert "등심" in left(data, excludes=["소고기"])


def test_factory_label_does_not_make_a_named_product_pork():
    data = labeled(("등심", "시험 한우 등심", ["PORK", "BEEF"]))
    assert left(data, excludes=["돼지고기"]) == {"등심"}
    data = labeled(("등심", "시험 구이용", ["PORK"]))
    data["ingredients"]["SEM-P1"]["words"] = ["고기", "한우 등심"]
    assert "PORK" not in GenerationData(Source.model_validate(data)).named["SEM-P1"]


def test_homemade_dumplings_are_judged_by_their_ingredients():
    data = pantry(("호박", [], "시험 호박"), ("다진돼지고기", [], "시험 다짐육"),
                  dishes={"호박": "호박만두", "다진돼지고기": "고기만두"})
    assert left(data, excludes=["돼지고기"]) == {"호박"}


def test_cold_noodles_hold_wheat_and_buckwheat():
    assert {"WHEAT", "BUCKWHEAT"} <= name_allergen_codes(["냉면사리"])
    assert "BEEF" in name_allergen_codes(["냉면육수"])
    assert "BEEF" not in name_allergen_codes(["냉면사리"])


@pytest.mark.parametrize(("product", "sold"), [
    ("국산보리 장수 된장", False), ("유기농 찰보리 1kg", False), ("재래 된장", True), ("국산 보리새우", True),
    ("새싹보리 유정란", True), ("보리먹은 삼겹살", True),
])
def test_gluten_free_leaves_out_products_named_after_barley(product, sold):
    codes = label_codes(["글루텐"], [])
    assert product_has(product, (), {"글루텐"}, codes) is not sold
    assert not product_has(product, (), {"밀"}, normalize_allergy_codes(["밀"]))  # barley is no wheat


def test_evaluate_product_warnings_allergy_names_single_multiple_unset_and_coexistence():
    from app.services.allergens import evaluate_product_warnings, normalize_warning_state

    # 1. Single label match (non-matching product allergen excluded)
    w, names = evaluate_product_warnings(
        name="허니 땅콩 과자",
        allergens=[
            {"allergenCode": "WHEAT", "relationType": "CONTAINS"},
            {"allergenCode": "PEANUT", "relationType": "CONTAINS"},
            {"allergenCode": "MILK", "relationType": "FREE"},
        ],
        allergies={"PEANUT", "MILK"},
        exclusions=set(),
    )
    assert w == ["ALLERGY"]
    assert names == ["땅콩"]

    # 2. Multiple matches: deduplicated and deterministic order (product label order + alias dedup)
    w_multi, names_multi = evaluate_product_warnings(
        name="땅콩 우유 두부 쿠키",
        allergens=[
            {"allergenCode": "MILK", "relationType": "CONTAINS"},
            {"allergenCode": "PEANUT", "relationType": "MAY_CONTAIN"},
            {"allergenCode": "MILK", "relationType": "MAY_CONTAIN"},
            {"allergenCode": "SOY", "relationType": "CONTAINS"},
            {"allergenCode": "SOYBEAN", "relationType": "CONTAINS"},
        ],
        allergies={"대두", "땅콩", "우유"},
        exclusions=set(),
    )
    assert w_multi == ["ALLERGY"]
    assert names_multi == ["우유", "땅콩", "대두"]

    # 3. No match -> []
    w_none, names_none = evaluate_product_warnings(
        name="순수 쌀과자",
        allergens=[{"allergenCode": "PEANUT", "relationType": "FREE"}],
        allergies={"PEANUT", "MILK"},
        exclusions=set(),
    )
    assert w_none == []
    assert names_none == []

    # 4. User allergy unset -> []
    w_unset, names_unset = evaluate_product_warnings(
        name="땅콩 우유 쿠키",
        allergens=[
            {"allergenCode": "PEANUT", "relationType": "CONTAINS"},
            {"allergenCode": "MILK", "relationType": "CONTAINS"},
        ],
        allergies=set(),
        exclusions=set(),
    )
    assert w_unset == []
    assert names_unset == []

    # 5. Non-allergy warning (CANNOT_EAT) alone vs coexisting with ALLERGY
    w_only_excl, names_only_excl = evaluate_product_warnings(
        name="고수 볶음밥",
        allergens=[],
        allergies={"PEANUT"},
        exclusions={"고수"},
    )
    assert w_only_excl == ["CANNOT_EAT"]
    assert names_only_excl == []

    w_both, names_both = evaluate_product_warnings(
        name="고수 땅콩 샐러드",
        allergens=[{"allergenCode": "PEANUT", "relationType": "CONTAINS"}],
        allergies={"PEANUT"},
        exclusions={"고수"},
    )
    assert w_both == ["ALLERGY", "CANNOT_EAT"]
    assert names_both == ["땅콩"]

    # 6. Name/linked-ingredient inference and group collapse (no spurious member explosion)
    assert evaluate_product_warnings(
        name="흰다리살 500g", linked_ingredients=["새우"], allergies={"갑각류"}
    ) == (["ALLERGY"], ["새우"])
    assert evaluate_product_warnings(
        name="견과류 믹스", allergies={"견과류"}
    ) == (["ALLERGY"], ["견과류"])
    assert evaluate_product_warnings(
        name="생굴 200g", allergies={"굴"}
    ) == (["ALLERGY"], ["굴"])
    assert evaluate_product_warnings(
        name="노르웨이 연어 200g", allergies={"생선"}
    ) == (["ALLERGY"], ["생선"])
    assert evaluate_product_warnings(
        name="들깨 미역국", allergies={"들깨"}
    ) == (["ALLERGY"], ["들깨"])
    assert evaluate_product_warnings(
        name="비건 치즈소스", allergies={"치즈"}
    ) == (["ALLERGY"], ["치즈"])

    # 7. Deterministic order when inferred only from names with unordered set input
    w_set1, names_set1 = evaluate_product_warnings(
        name="땅콩 우유 쿠키", allergies={"우유", "땅콩"}
    )
    w_set2, names_set2 = evaluate_product_warnings(
        name="땅콩 우유 쿠키", allergies=["땅콩", "우유"]
    )
    assert w_set1 == w_set2 == ["ALLERGY"]
    assert names_set1 == names_set2 == ["우유", "땅콩"]

    # 8. Unknown allergen code fallback uses allergenName when present, else code
    assert evaluate_product_warnings(
        name="수입 과자",
        allergens=[{"allergenCode": "LUPIN", "allergenName": "루핀", "relationType": "CONTAINS"}],
        allergies={"LUPIN"},
    ) == (["ALLERGY"], ["루핀"])

    # 9. normalize_warning_state invariant
    assert normalize_warning_state(["ALLERGY", "ALLERGY"], ["땅콩", "우유", "땅콩"]) == (
        ["ALLERGY"],
        ["땅콩", "우유"],
    )
    assert normalize_warning_state(["CANNOT_EAT"], ["땅콩"]) == (["CANNOT_EAT"], [])
