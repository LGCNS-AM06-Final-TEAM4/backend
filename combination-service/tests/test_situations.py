"""From the occasion in a sentence to the dishes on the four cards."""

from datetime import date

import pytest

from app.services.card_jobs import TYPES, Snapshot
from app.services.event_runtime import EventRuntime, generate_cards, with_menus
from app.services.generation_data import GenerationData, Source
from app.services.shopping_extract import extract_rules, merge_conditions
from app.services.situations import SITUATIONS, choose_situation, find_situation
from tests.generation_data_sample import line, recipe, source
from tests.test_allergens import left, pantry

TODAY = date(2026, 12, 27)


def kitchen(*dishes):
    """(dish name, foods in it, options for recipe()). Every food is sold without a label."""
    foods = list(dict.fromkeys(food for _, foods, _ in dishes for food in foods))
    data = pantry(*((food, [], f"시험 {food}") for food in foods))
    data["recipes"] = [
        recipe(name, name, *(line(n, food, f"P{foods.index(food) + 1}") for n, food in enumerate(inside)),
               **options)
        for name, inside, options in dishes
    ]
    return GenerationData(Source.model_validate(data))


KITCHEN = kitchen(
    ("미역국", ["미역", "마늘"], {}),
    ("소고기미역국", ["미역", "소고기"], {"popularity": 9.0}),
    ("케이크", ["박력분", "달걀"], {"auto": False}),
    ("쿠키", ["박력분", "버터"], {"auto": False}),
    ("복숭아화채", ["복숭아"], {"auto": False}),
    ("불고기", ["돼지고기", "양파"], {}),
    ("토마토파스타", ["토마토", "마늘"], {"popularity": 9.0}),  # the source forgot the pasta
    ("크림파스타", ["스파게티", "크림"], {}),
    ("녹차샐러드", ["양상추"], {}),
    ("김치찌개", ["돼지고기", "두부"], {"popularity": 50.0}),
    ("두부조림", ["두부"], {"popularity": 40.0}),
)


def cards(situation, excludes=(), allergens=(), dishes=(), kitchen=KITCHEN):
    conditions = {
        "situation": situation, "excludes": list(excludes), "allergens": list(allergens),
        "dishes": list(dishes),
    }
    return [kitchen.menu(kind, conditions, "COOK") for kind in TYPES]


@pytest.mark.parametrize("row", SITUATIONS, ids=lambda row: row.label)
def test_a_stored_label_means_the_same_situation(row):
    assert find_situation(row.label).label == row.label


@pytest.mark.parametrize(("text", "label"), [
    ("엄마 생신이라 한 상 차리고 싶어", "생일상"),
    ("친구들 불러서 생일파티 할 거야", "생일"),
    ("홈파티 하려는데 사실 친구 생일이야. 둘이 케이크 만들 거야", "생일 홈베이킹"),
    ("크리스마스에 아이랑 쿠키 만들고 싶어", "크리스마스 홈베이킹"),
    ("추석에 가족이 다 모여", "추석"),
    ("설 명절 음식 추천해줘", "설날"),
    ("어제 회식해서 혼자 해장하려고", "해장"),
    ("어제 친구 생일이라 과음했어", "해장"),
    ("숙취 때문에 속이 안 좋아", "속 편한 해장"),
    ("캠핑 가서 다음 날 아침은 해장국으로", "캠핑"),
    ("둘이서 캠핑 가는데 찌개나 전골로", "캠핑 국물 요리"),
    ("한강 가서 먹을 거", "피크닉"),
    ("시부모님 모시고 집들이하려고 해", "부모님 집들이"),
    ("세 명이 먹을 저녁", "일상 식사"),
    ("회식 메뉴 추천해줘", None),
    ("업데이트 기념으로 뭐 먹지", None),
])
def test_occasion_is_read_from_the_sentence(text, label):
    assert extract_rules(text, TODAY).situation == label


@pytest.mark.parametrize(("text", "model", "expected"), [
    ("친구 생일에 케이크 만들 거야", "생일", "생일 홈베이킹"),  # the table is more exact
    ("어제 회식해서 해장하려고", "회식", "해장"),
    ("추석에 저녁 먹을 거야", "저녁 식사", "추석"),
    ("아이 생일이야", "아이 생일파티", "아이 생일파티"),  # the same occasion in fuller words
    ("친구들이랑 저녁 먹을 거야", "홈파티", "홈파티"),
    ("팀 워크숍 저녁", "워크숍", "워크숍"),
    ("새로 이사했어", "집들이", "집들이"),
    ("아무거나", None, None),
])
def test_model_and_table_agree_on_one_situation(text, model, expected):
    assert choose_situation(text, model) == expected
    content = "{}" if model is None else f'{{"situation": "{model}"}}'
    merged = merge_conditions(text, extract_rules(text, TODAY), content, today=TODAY)
    assert merged.situation == expected


def test_birthday_offers_seaweed_soup_then_cake_then_two_more():
    # 토마토파스타 is popular, but its source has no pasta in it.
    assert cards("생일") == cards("친구 생일파티") == ["미역국", "케이크", "불고기", "크림파스타"]
    assert cards("생일", excludes=["돼지고기"]) == ["미역국", "케이크", "크림파스타", "녹차샐러드"]
    assert "케이크" not in cards("생일", allergens=["계란"])


def test_baking_is_never_answered_with_a_meal():
    assert cards("생일 홈베이킹") == ["케이크", "쿠키", "복숭아화채", "케이크"]
    assert cards("홈베이킹", allergens=["우유", "계란"]) == ["복숭아화채"] * 4
    assert cards("홈베이킹", allergens=["우유", "계란", "복숭아"]) == [None] * 4


def test_other_situations_are_filled_up_to_four_different_dishes():
    assert cards("데이트", excludes=["크림"]) == ["녹차샐러드", "김치찌개", "두부조림", "소고기미역국"]
    # 토마토파스타 without pasta does not come back as a spare either.
    assert cards("처음 듣는 상황") == ["김치찌개", "두부조림", "소고기미역국", "녹차샐러드"]


def test_repeated_name_does_not_move_a_popular_dish_back():
    twice = source()
    twice["recipes"].append({**twice["recipes"][0], "recipeId": "R-STEW-2", "popularity": 0.5})
    kitchen = GenerationData(Source.model_validate(twice))
    assert cards("", kitchen=kitchen)[0] == "돼지고기김치찌개"


MEATS = {"베이컨", "소시지", "사골육수", "닭육수", "부챗살", "훈제오리", "라면", "젤라틴"}
SEA = {"새우", "멸치육수", "액젓", "어묵"}
DAIRY_EGG = {"달걀", "우유", "치즈", "버터", "마요네즈"}
PLANTS = {"두부", "미역", "꿀", "현미", "아몬드", "돼지호박"}
DIET = pantry(*((food, [], f"시험 {food}") for food in (*MEATS, *SEA, *DAIRY_EGG, *PLANTS)))


@pytest.mark.parametrize(("term", "blocked"), [
    ("고기", MEATS), ("육류", MEATS),
    ("채식", MEATS | SEA), ("비건", MEATS | SEA | DAIRY_EGG),
])
def test_way_of_eating_excludes_every_food_it_covers(term, blocked):
    everything = MEATS | SEA | DAIRY_EGG | PLANTS
    assert everything - left(DIET, excludes=[term]) == blocked


def test_factory_label_makes_nothing_meat_but_still_counts_for_an_allergy():
    data = pantry(("소고기", [], "시험 소고기"), ("현미가루", [], "시험 현미가루"), ("모닝빵", [], "시험 모닝빵"))
    for product, codes in zip(data["products"].values(), (["PORK"], ["PORK"], ["MILK"]), strict=True):
        product["allergenCodes"] = codes
    assert left(data, excludes=["돼지고기"]) == {"소고기", "현미가루", "모닝빵"}
    assert left(data, allergens=["돼지고기"]) == {"모닝빵"}
    # Milk in bread shows only on the label, so a vegan needs it.
    assert left(data, excludes=["비건"]) == {"현미가루"}


def test_vegan_product_is_not_excluded_by_its_own_name():
    data = pantry(("비건패티", [], "비건 패티"), dishes={"비건패티": "비건버거"})
    assert left(data, excludes=["비건"]) == {"비건패티"}


@pytest.mark.parametrize(("text", "excludes"), [
    ("비건 친구랑 브런치", ["비건"]),
    ("채식하는 엄마랑 저녁", ["채식"]),
    ("채식주의자야", ["채식"]),
    ("채식주의자는 아니야", []),
    ("비건 말고 일반식으로", []),
    ("고기랑 생선을 안 먹어", ["고기", "생선"]),
])
def test_way_of_eating_is_stored_as_an_exclusion(text, excludes):
    assert extract_rules(text, TODAY).excludes == excludes


def test_model_wording_of_a_diet_becomes_the_same_exclusion():
    text = "vegan 브런치"
    merged = merge_conditions(text, extract_rules(text, TODAY), '{"excludes": ["Vegan"]}', today=TODAY)
    assert merged.excludes == ["비건"]


def snapshot(mode="COOK"):
    conditions = extract_rules("친구 생일파티 네 명", TODAY).model_dump(mode="json")
    return Snapshot("user-a", "request", 1, conditions, "친구 생일파티 네 명", mode)


def test_cards_name_the_dish_they_lead_to():
    snap = snapshot()
    plain = generate_cards(snap)
    named = with_menus(plain, lambda kind: KITCHEN.menu(kind, snap.conditions, "COOK"))
    assert [card.title.split(" · ")[-1] for card in named] == ["미역국", "케이크", "불고기", "크림파스타"]
    for card in named:
        built = KITCHEN.build(card, snap.conditions, "COOK")
        assert card.title.endswith(built["recipe"]["recipeId"])
    assert with_menus(plain, lambda kind: None) == ()
    assert EventRuntime().recipes() is None


@pytest.mark.parametrize(("text", "excludes", "dishes"), [
    ("도시락 싸 줘. 김밥 말고 샌드위치로", ["김밥"], ["샌드위치"]),
    ("김밥말고 샌드위치", ["김밥"], ["샌드위치"]),
    ("참치김밥 말고 샌드위치", ["참치김밥"], ["샌드위치"]),
    ("참치김밥말고 샌드위치", ["참치김밥"], ["샌드위치"]),
    ("참치김밥이랑 치즈떡볶이 말고 샌드위치", ["참치김밥", "치즈떡볶이"], ["샌드위치"]),
    ("참치김밥 빼고 김밥", ["참치김밥"], ["김밥"]),
    ("김밥 말고 참치김밥", [], ["참치김밥"]),
    ("김밥 대신 참치김밥으로 해줘", [], ["참치김밥"]),
    ("참치김밥먹지않고 샌드위치", ["참치김밥"], ["샌드위치"]),
    ("참치김밥 먹으면 안 돼 샌드위치", ["참치김밥"], ["샌드위치"]),
    ("김치 빼고 김치찌개", ["김치"], ["김치찌개"]),
    ("해물파스타는 싫어 크림파스타 해줘", ["해물파스타"], ["크림파스타"]),
    ("김밥이 아니라 샌드위치야", ["김밥"], ["샌드위치"]),
    ("김밥 대신 샌드위치", ["김밥"], ["샌드위치"]),
    ("전 대신 잡채", ["전"], []),
    ("밥 대신 샐러드", ["밥"], ["샐러드"]),
    ("국 없이 차려 줘", ["국"], []),
    ("회가 아니라 스테이크", ["회"], ["스테이크"]),
    ("크림파스타 말고 토마토파스타", ["크림파스타"], ["파스타"]),
    ("고기 빼고, 멸치육수도 안 돼", ["고기", "멸치육수"], []),
    ("돼지고기 빼고, 새우 빼줘", ["돼지고기", "새우"], []),
    ("전은 사서 할 거라 빼고 차려 줘", ["전"], []),
    ("고수는 싫어", ["고수"], []),
    ("포도도 안 돼", ["포도"], []),
    ("땅콩 먹으면 안 돼", ["땅콩"], []),
    ("고기 없이 만들어 줘", ["고기"], []),
    ("매운 거 말고", ["매운 음식"], []),
    ("묵은지 말고", ["묵은지"], []),
    ("햄버거 말고", ["햄버거"], []),
    ("딸기 말고", ["딸기"], []),
    ("딸기랑 깍두기 말고", ["딸기", "깍두기"], []),
    ("깍두기는 싫어", ["깍두기"], []),
    ("낙지 말고, 시래기도 안 돼", ["낙지", "시래기"], []),
    ("가지 말고 호박 넣어 줘", ["가지"], []),
    ("2명 저녁 차려줘 가지 말고", ["가지"], []),
    ("고기랑 가지 말고", ["고기", "가지"], []),
    ("호박이랑 가지 말고", ["호박", "가지"], []),
    ("가지는 싫어", ["가지"], []),
    ("만두 가지 대신", ["가지"], []),
    ("딸기 대신 바나나", ["딸기"], []),
    ("딸기 없이", ["딸기"], []),
    ("고기는 좋은데 새우 빼줘", ["새우"], []),
])
def test_foods_and_dishes_turned_down(text, excludes, dishes):
    found = extract_rules(text, TODAY)
    assert (found.excludes, found.dishes or []) == (excludes, dishes)


@pytest.mark.parametrize("text", [
    "김밥 말고 참치김밥으로", "고기 빼지 말고 넣어 줘", "4명 말고 6명", "월요일 말고 수요일",
    "3만원 말고 5만원", "집에서 말고 공원에서", "캠핑 말고 집들이", "이렇게 말고", "맵지 말고 순하게",
    "비싼거 말고 싼거", "시간은 안 돼", "불도 안 되는 곳이야", "조리 안 해도 되는 걸로", "속이 안 좋아",
    "나가기 싫어", "5만원 넘으면 안 돼", "양식 말고 한식", "부담 없이", "엄마 대신 내가 차려",
    "밖에 가지 말고 집에서", "캠핑 가지 말고 집에서 먹자", "가지 말고 집에서 먹자", "여러 가지 말고 하나만",
    "장 보러 가지 말고", "친구랑 가지 말고 집에서 먹자", "친구랑 가지 말고 혼자 먹자", "튀기지 말고 구워 줘", "만들기 싫어", "맛있게 말고", "여러 가지 대신 하나만",
    "저는 바쁘니까 빼주세요", "친구랑 빼빼로 만들 거야", "그 시간은 전 안 돼요",
])
def test_other_refusals_are_not_foods(text):
    assert extract_rules(text, TODAY).excludes == []


def test_an_excluded_dish_is_not_offered_but_its_ingredients_are():
    menu = kitchen(
        ("불고기", ["불고기용소고기"], {}), ("잡채", ["당면", "불고기용소고기"], {}),
        ("김치전", ["김치"], {}), ("동그랑땡", ["두부"], {}), ("나물", ["시금치"], {}),
        ("바나나팬케익", ["바나나"], {}),
    )
    assert "불고기" not in cards("추석", ["불고기"], kitchen=menu)
    assert "잡채" in cards("추석", ["불고기"], kitchen=menu)
    assert not {"김치전", "동그랑땡"} & set(cards("추석", ["전"], kitchen=menu))
    assert "바나나팬케익" not in cards("생일", ["케이크"], kitchen=menu)


def test_chuseok_offers_other_dishes_without_songpyeon():
    dishes = [("잡채", ["당면"], {}), ("소갈비찜", ["소고기"], {}), ("육전", ["달걀"], {}), ("나물", ["시금치"], {})]
    assert cards("추석", kitchen=kitchen(*dishes)) == ["잡채", "소갈비찜", "육전", "나물"]
    # It takes its card as soon as a recipe exists.
    assert "송편" in cards("추석", kitchen=kitchen(*dishes[:3], ("송편", ["쌀가루"], {})))


@pytest.mark.parametrize("dishes", [[], ["케이크"]])
def test_fewer_dishes_mean_fewer_cards(dishes):
    menu = kitchen(
        ("케이크", ["박력분", "달걀"], {"auto": False}), ("공갈빵", ["박력분"], {"auto": False}),
        ("복숭아화채", ["복숭아"], {"auto": False}), ("두부조림", ["두부"], {}),
    )
    conditions = snapshot().conditions | {
        "situation": "생일 홈베이킹", "excludes": ["비건"], "dishes": dishes,
    }
    snap = Snapshot("user-a", "request", 1, conditions, "비건 생일 케이크를 만들 거야", "COOK")
    named = with_menus(generate_cards(snap), lambda kind: menu.menu(kind, conditions, "COOK"))
    assert [card.title.split(" · ")[-1] for card in named] == ["공갈빵", "복숭아화채"]
    for card in named:
        assert card.title.endswith(menu.build(card, conditions, "COOK")["recipe"]["recipeId"])


def test_requested_bakes_that_are_possible_are_kept():
    menu = kitchen(
        ("현미쿠키", ["현미가루"], {"auto": False}), ("케이크", ["박력분", "달걀"], {"auto": False}),
        ("공갈빵", ["현미가루"], {"auto": False}), ("복숭아화채", ["복숭아"], {"auto": False}),
    )
    assert cards("홈베이킹", dishes=["쿠키", "케이크"], kitchen=menu)[0] is not None
    # Only the cake is impossible, so the cookies stay and nothing else takes their place.
    assert set(cards("홈베이킹", ["비건"], dishes=["쿠키", "케이크"], kitchen=menu)) == {"현미쿠키"}
    # A meal is still never offered in part.
    assert cards("생일", dishes=["불고기", "없는요리"]) == [None] * 4


@pytest.mark.parametrize(("text", "count"), [
    ("친구 둘이랑 나랑 셋이 캠핑 갈 거야", 3),
    ("친구 두 명 초대해서 나까지 셋이 브런치 먹어", 3),
    ("다섯 명이 와서 나까지 여섯이야", 6),
    ("아이 둘이랑 나랑 셋이서 쿠키 구울 거야", 3),
    ("친구 세 명이랑 나랑 캠핑 가", 4),
    ("친구 세 명이랑 나랑 가는데 한 명은 땅콩 알레르기야", 4),
    ("나까지 여덟 명", 8),
    ("누나랑 둘이", 2),
    ("나랑 한 번 먹어 보자", None),
    ("나랑 열 시에 만나", None),
    ("부모님이랑 친구 세 명이랑 나랑 집들이", None),  # how many parents is not said
    ("친구 세 명이랑 나랑 동생", None),
    ("부모님 모시고 집들이", None),
])
def test_headcount_includes_the_speaker(text, count):
    rules = extract_rules(text, TODAY)
    assert rules.headcount == count
    if count:  # A model that forgets the speaker does not win.
        merged = merge_conditions(text, rules, '{"headcount": 2}', today=TODAY)
        assert merged.headcount == count
