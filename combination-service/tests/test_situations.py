"""From the occasion in a sentence to the dishes on the four cards."""

import json
from datetime import date

import pytest

from app.services.card_jobs import TYPES, Snapshot
from app.services.event_runtime import EventRuntime, generate_cards, with_menus
from app.services.generation_data import GenerationData, Source
from app.services.shopping_extract import extract_rules, merge_conditions
from app.services.situations import SITUATIONS, campaign_near, choose_situation, find_situation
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
PLANTS = {"두부", "미역", "꿀고구마", "현미", "아몬드", "돼지호박"}
HONEY = {"꿀", "아카시아꿀"}
DIET = pantry(*((food, [], f"시험 {food}") for food in (*MEATS, *SEA, *DAIRY_EGG, *PLANTS, *HONEY)))


@pytest.mark.parametrize(("term", "blocked"), [
    ("고기", MEATS), ("육류", MEATS),
    ("채식", MEATS | SEA), ("비건", MEATS | SEA | DAIRY_EGG | HONEY),
])
def test_way_of_eating_excludes_every_food_it_covers(term, blocked):
    everything = MEATS | SEA | DAIRY_EGG | PLANTS | HONEY
    assert everything - left(DIET, excludes=[term]) == blocked


def test_factory_label_makes_nothing_meat_but_still_counts_for_an_allergy():
    data = pantry(("소고기", [], "시험 소고기"), ("현미가루", [], "시험 현미가루"), ("모닝빵", [], "시험 모닝빵"))
    for product, codes in zip(data["products"].values(), (["PORK"], ["PORK"], ["MILK"]), strict=True):
        product["allergenCodes"] = codes
    assert left(data, excludes=["돼지고기"]) == {"소고기", "현미가루", "모닝빵"}
    assert left(data, allergens=["돼지고기"]) == {"모닝빵"}
    # Milk in bread shows only on the label, so a vegan needs it.
    assert left(data, excludes=["비건"]) == {"현미가루"}


@pytest.mark.parametrize("text", [
    "고수는 많이 넣으면 싫어", "고수는 많이 먹으면 싫어", "고수 들어가면 싫어", "고수가 너무 많으면 싫어", "고수는 싫어",
])
def test_too_much_of_a_food_turns_that_food_down(text):
    assert extract_rules(text, TODAY).excludes == ["고수"]


def test_too_much_without_a_food_turns_nothing_down():
    assert extract_rules("많이 먹으면 싫어", TODAY).excludes == []


@pytest.mark.parametrize(("term", "blocked"), [
    ("젓갈", {"새우젓", "명란젓"}), ("햄", {"스팸마일드"}), ("초콜릿", {"코코아가루", "초코크림"}),
    ("멸치육수", {"국물용멸치"}), ("새우젓", {"새우젓"}),
])
def test_an_exclusion_covers_foods_with_another_name(term, blocked):
    foods = ("새우젓", "명란젓", "스팸마일드", "코코아가루", "초코크림", "국물용멸치", "두부")
    data = pantry(*((food, [], f"시험 {food}") for food in foods))
    assert set(foods) - left(data, excludes=[term]) == blocked


def test_a_wide_request_gets_different_dishes_of_that_kind():
    data = pantry(
        *((food, [], f"시험 {food}") for food in ("삼겹살", "목살", "닭", "새우", "전복")),
        dishes={"삼겹살": "삼겹살", "목살": "목살구이", "닭": "닭꼬치", "새우": "마늘새우구이", "전복": "전복죽"},
    )
    kitchen = GenerationData(Source.model_validate(data))
    assert cards("캠핑", dishes=["바베큐"], kitchen=kitchen) == ["삼겹살", "목살구이", "닭꼬치", "마늘새우구이"]
    assert set(cards("어버이날", dishes=["전복 요리"], kitchen=kitchen)) == {"전복죽"}
    assert cards("캠핑", dishes=["국물 요리"], kitchen=kitchen) == [None] * 4


def test_gluten_free_reads_the_wheat_label():
    data = pantry(("후추", [], "시험 후추"), ("소금", [], "시험 소금"))
    next(iter(data["products"].values()))["allergenCodes"] = ["WHEAT"]
    assert left(data, excludes=["글루텐"]) == {"소금"}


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
    with_songpyeon = kitchen(*dishes, ("송편", ["쌀가루"], {}))
    assert cards("추석", kitchen=with_songpyeon) == ["송편", "잡채", "소갈비찜", "육전"]
    asked = {"situation": "집들이", "excludes": [], "allergens": [], "dishes": []}
    others = [(name, ["감자"], {"popularity": 9.0}) for name in ("감자조림", "감자볶음", "감자샐러드")]
    party = kitchen(*dishes, ("송편", ["쌀가루"], {}), *others)
    assert party.menu("SEASON", asked, "COOK", "추석") == "송편"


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


@pytest.mark.parametrize(("text", "label"), [
    ("12월 25일에 둘이 저녁 먹을 거야", "크리스마스"),
    ("12/25에 쿠키 구울래", "크리스마스 홈베이킹"),
    ("10월 마지막 날 애들이랑 디저트 만들 거야", "할로윈 홈베이킹"),
    ("12월 31일에 먹을 안주", "연말 모임"),
    ("12월 25일 내 생일이야", "생일"),
    ("12월 25일에 집들이해", "집들이"),
    ("2월 25일에 둘이 저녁", "일상 식사"),
    ("1/2인분만", None),
    ("우리 강아지 생일이라 강아지가 먹을 케이크 만들래", None),
    ("친구 생일에 강아지도 와", "생일"),
    ("강아지랑 한강 피크닉", "피크닉"),
    ("여자친구랑 100일이라 스테이크", "데이트"),
    ("100일 동안 다이어트 저녁", "일상 식사"),
    ("추석에 차 타고 가면서 먹을 간식", "귀성길"),
    ("추석 상차림", "추석"),
    ("아이 도시락 싸 줄 거야", "아이 도시락"),
    ("아이랑 한강 피크닉 도시락", "피크닉"),
    ("아이 돌봐주는데 점심", "일상 식사"),
    ("처음 자취방 집들이", "집들이"),
    ("비 오는데 캠핑", "캠핑"),
    ("중복 없이 추천해줘", None),
    ("공연히 배고파", None),
    ("크리스마스인데 내 생일이기도 해", "크리스마스 생일"),
    ("크리스마스에 생일 케이크 만들래", "생일 홈베이킹"),
    ("크리스마스에 엄마 생신상", "생일상"),
    ("크리스마스 생일", "크리스마스 생일"),
    ("헬스 끝나고 먹을 거", "운동 후"),
    ("헬스장 다녀와서 저녁", "운동 후"),
    ("운동 후", "운동 후"),
    ("아이 운동회 도시락", "아이 도시락"),
    ("운동 후식 말고 저녁", "일상 식사"),
    ("5월 8일 저녁", "어버이날"),
    ("가래떡데이 간식", "가래떡데이"),
    ("11월 11일 가래떡데이", "가래떡데이"),
    ("빼빼로데이", "빼빼로데이 홈베이킹"),
    ("스승의 날", "스승의 날"),
    ("스승의 날 선생님께 드릴 거", "스승의 날"),
    ("스승의 날 선물", "스승의 날 홈베이킹"),
    ("스승의날 쿠키 구울래", "스승의 날 홈베이킹"),
    ("스승의 날 모임 간식", "스승의 날 홈베이킹"),
    ("스승의 날 감사 파티 간식", "스승의 날 홈베이킹"),
    ("스승의 날 감사 파티", "스승의 날 식사"),
    ("스승의 날 간식 말고 식사 대접", "스승의 날 식사"),
    ("스승의 날 간식은 빼고 식사", "스승의 날 식사"),
    ("스승의 날 간식은 말고 저녁", "스승의 날 식사"),
    ("스승의 날 간식이 아니라 식사", "스승의 날 식사"),
    ("스승의 날 간식을 제외한 한 상", "스승의 날 식사"),
    ("스승의 날 모임에 간식은 뭐가 좋을까", "스승의 날 홈베이킹"),
    ("스승의 날에 식사 대접하려고", "스승의 날 식사"),
    ("5월 15일 저녁", "스승의 날 식사"),
    ("5월 15일 집들이", "집들이"),
    ("5월 가정의 달 모임", "가정의 달"),
    ("3월 14일에 줄 간식", "화이트데이"),
    ("수능 보는 아들 도시락", "수능"),
    ("합격 기원 수험생 간식", "수능"),
    ("신학기 아이 도시락", "신학기"),
    ("동지 팥죽", "동지"),
    ("동지들과 저녁", "일상 식사"),
    ("친구 합격 축하 파티", "합격 축하"),
    ("불합격해서 야식", "야식"),
    ("퇴사 파티", "퇴사 기념"),
    ("브라이덜 샤워 파티", "브라이덜 샤워"),
    ("베이비 샤워 파티", "베이비 샤워"),
    ("이사한 날 저녁", "이사"),
    ("이사님이랑 저녁", "일상 식사"),
    ("이사한 친구 집들이", "집들이"),
    ("축구 보면서 먹을 야식", "경기 응원"),
    ("경기도에서 저녁", "일상 식사"),
    ("독서모임 다과", "독서모임"),
    ("파티 세트", "홈파티"),
    ("등산 가서 먹을 도시락", "등산"),
    ("등산하고 막걸리", "하산 후 술상"),
    ("골프 치러 가서 먹을 간식", "골프"),
    ("벚꽃 보러 가서 먹을 도시락", "벚꽃놀이"),
    ("단풍 소풍", "단풍놀이"),
    ("낚시터에서 밤샘", "낚시"),
    ("별 보러 가서 먹을 간식", "별 보기"),
    ("특별 보양식 저녁", "일상 식사"),
    ("주말농장 다녀와서 점심", "주말농장"),
    ("치팅데이 저녁", "치팅데이"),
    ("바디프로필 준비", "바디프로필"),
    ("냉장고 파먹기", "냉장고 파먹기"),
    ("장염 나아가는 중", "장염 회복"),
    ("더위에 입맛이 없어", "무더위"),
    ("고혈압이라 싱겁게", "저염식"),
    ("당뇨 있는 아버지 생신", "생일상"),
    ("당뇨 있는 아버지 저녁", "혈당 관리"),
    ("밑반찬 만들래", "밑반찬"),
    ("겨울 간식", "겨울 간식"),
    ("전어 철이라", "제철 해산물"),
    ("기대하는 저녁", "일상 식사"),
    ("바다 보러 가서 먹을 간식", "피크닉"),
    ("바다향 나는 저녁", "일상 식사"),
    ("식물원 산책하며 먹을 간식", "피크닉"),
    ("냉장고에 감자가 남았어", "냉장고 파먹기"),
    ("새벽에 출출해", "야식"),
    ("새벽배송으로 받을 저녁", "일상 식사"),
    ("날씨가 덥네", "무더위"),
    ("어버이날 쿠키 구워서 드릴래", "홈베이킹"),
    ("동생 합격 선물로 케이크 만들래", "홈베이킹"),
    ("티타임에 먹을 쿠키 구울래", "홈베이킹"),
    ("어버이날 쿠키는 안 만들고 저녁 준비할래", "어버이날"),
    ("어버이날 케이크 만들지 말고 저녁", "어버이날"),
    ("시험 합격 기원 간식", None),
    ("수능 끝나고 친구들이랑 파티", "홈파티"),
    ("새벽에 출근하면서 먹을 아침", "일상 식사"),
    ("임신해서 입맛이 없어 저녁 추천", "일상 식사"),
    ("더워서 입맛이 없는데 날이 너무 더워", "무더위"),
    ("화이트데이에 줄 초콜릿", "화이트데이"),
    ("화이트데이에 둘이 저녁", "데이트"),
    ("화이트데이 저녁에 줄 쿠키", "화이트데이"),
    ("3월 14일에 둘이 저녁", "데이트"),
    ("2월 14일에 줄 초콜릿", "발렌타인데이"),
    ("밸런타인데이 저녁 코스", "데이트"),
    ("오늘 이사 왔어", "이사"),
    ("이사 온 날 짜장면", "이사"),
    ("이사님 오셔서 저녁", "일상 식사"),
])
def test_dates_pets_and_more_situations(text, label):
    found = find_situation(text)
    assert (found and found.label) == label


def test_teachers_day_offers_gifts_unless_a_meal_is_said():
    assert cards("스승의 날")[0] == "쿠키"
    assert not {"불고기", "토마토파스타", "김치찌개"} & set(cards("스승의 날"))
    assert cards("스승의 날 식사")[0] == "불고기"
    assert not any("전" in menu for menu in find_situation("스승의 날 식사").menus)


def test_chocolate_and_candy_come_first_on_their_days():
    sweets = kitchen(
        ("시험초콜릿", ["다크초콜릿"], {"auto": False}), ("딸기사탕", ["딸기"], {"popularity": 9.0}),
        ("수제사탕", ["설탕"], {"auto": False}), ("쿠키", ["박력분"], {"auto": False}),
    )
    assert cards("발렌타인데이", kitchen=sweets)[:2] == ["시험초콜릿", "쿠키"]
    assert cards("화이트데이", kitchen=sweets)[:2] == ["수제사탕", "쿠키"]
    assert cards("화이트데이")[0] == "쿠키"  # nothing changes without such a recipe


def test_teachers_day_is_no_campaign():
    assert campaign_near(date(2027, 5, 14))[0] == "로즈데이"
    assert campaign_near(date(2027, 5, 15)) is None


def test_first_home_skips_a_tuna_dish_without_tuna():
    tuna = kitchen(("참치계란말이", ["달걀"], {"popularity": 9.0}), ("계란말이", ["달걀", "당근"], {}), ("감자조림", ["감자"], {}))
    assert tuna.menu("DUDU_PICK", {
        "situation": "자취 시작", "excludes": [], "allergens": [], "dishes": [],
    }, "COOK") == "계란말이, 감자조림"


def test_rice_written_as_white_or_brown_rice_counts_as_rice():
    rice = kitchen(("청국장볶음밥", ["백미", "현미"], {}), ("두부볶음밥", ["두부"], {"popularity": 9.0}))
    asked = {"situation": "일상 식사", "excludes": [], "allergens": [], "dishes": ["볶음밥"]}
    shown = {rice.menu(card, asked, "COOK") for card in ("DUDU_PICK", "SEASON", "PERSONAL", "DEFAULT")}
    assert shown == {"청국장볶음밥"}


def test_a_named_dish_gives_the_plain_recipe_first():
    noodles = kitchen(
        ("고추장짜장면", ["돼지고기", "고추장"], {"popularity": 9.0}),
        ("해물짜장면", ["중화면", "오징어"], {"popularity": 5.0}),
        ("짜장면", ["중화면", "춘장"], {"popularity": 0.0}),
    )
    asked = {"situation": "일상 식사", "excludes": [], "allergens": [], "dishes": ["짜장면"]}
    assert noodles.menu("DUDU_PICK", asked, "COOK") == "짜장면"
    shown = {noodles.menu(card, asked, "COOK") for card in ("DUDU_PICK", "SEASON", "PERSONAL", "DEFAULT")}
    assert shown == {"짜장면", "해물짜장면"}
    # An incomplete recipe is still better than no answer to what was asked.
    only = kitchen(("고추장짜장면", ["돼지고기", "고추장"], {}))
    assert only.menu("DUDU_PICK", asked, "COOK") == "고추장짜장면"


def test_model_cannot_turn_a_pets_birthday_into_a_persons():
    text = "강아지 생일이라 케이크 만들 거야"
    assert choose_situation(text, "생일") is None


def test_first_home_cards_hold_two_easy_dishes_each():
    names = ("계란볶음밥", "김치볶음밥", "카레라이스", "계란밥", "계란말이", "감자조림", "두부조림", "계란국")
    easy = kitchen(*((name, ["달걀", "쌀"], {}) for name in names))
    assert cards("자취 시작", kitchen=easy) == [
        "계란볶음밥, 계란말이", "김치볶음밥, 감자조림", "카레라이스, 두부조림", "계란밥, 계란국",
    ]


@pytest.mark.parametrize(("dishes", "expected"), [
    (1, []),
    (2, ["요리1, 요리2"]),
    (4, ["요리1, 요리3", "요리2, 요리4"]),
    (5, ["요리1, 요리3", "요리2, 요리4"]),
    (7, ["요리1, 요리4", "요리2, 요리5", "요리3, 요리6"]),
])
def test_first_home_shows_only_cards_with_two_dishes(dishes, expected):
    few = kitchen(*(
        (f"요리{n}", ["달걀", "쌀"], {"popularity": 10.0 - n}) for n in range(1, dishes + 1)
    ))
    conditions = {**snapshot().conditions, "situation": "자취 시작", "excludes": [], "allergens": [], "dishes": []}
    shown = with_menus(generate_cards(snapshot()), lambda kind: few.menu(kind, conditions, "COOK"))
    assert [card.title.split(" · ")[-1] for card in shown] == expected


def test_a_named_dish_needs_the_food_of_its_own_name():
    menu = kitchen(("참치계란말이", ["달걀"], {"popularity": 9.0}), ("김치계란말이", ["달걀", "김치"], {}))
    assert set(cards(None, dishes=["계란말이"], kitchen=menu)) == {"김치계란말이"}


@pytest.mark.parametrize("text", [
    "어른 두 명과 아이 다섯 살 한 명이 먹을 저녁", "어른 두 명과 다섯 살 아이 한 명", "성인 2명, 7세 아이 1명",
])
def test_an_age_is_not_a_number_of_people(text):
    merged = merge_conditions(text, extract_rules(text, TODAY), '{"headcount": 3}', today=TODAY)
    assert merged.headcount == 3


def test_living_alone_is_no_age():
    assert extract_rules("혼자 살고 2만원 정도", TODAY).headcount == 1
    assert extract_rules("첫 자취야. 혼자 살아", TODAY).headcount == 1


@pytest.mark.parametrize(("text", "count", "excludes", "allergens"), [
    ("네 명 중 한 명 비건, 한 명 새우 알레르기", 4, [], ["새우"]),
    ("네 명인데 비건 한 명", 4, [], []),
    ("넷 중 하나는 비건", 4, [], []),
    ("네 명 중 두 명 채식", 4, [], []),
    ("우리 중 한 명 비건이야", None, [], []),
    ("친구들 중 비건 한 명 있어", None, [], []),
    ("우리 중에서 한 명 비건이야", None, [], []),
    ("친구들 중에 비건 한 명 있어", None, [], []),
    ("우리 세 명은 비건이야", 3, ["비건"], []),
    ("저희 두 명은 채식주의자예요", 2, ["채식"], []),
    ("혼자 먹을 비건 저녁", 1, ["비건"], []),
    ("비건 네 명이 먹을 저녁", 4, ["비건"], []),
    ("세 명 모두 비건", 3, ["비건"], []),
    ("네 명인데 아이 한 명은 채소를 안 먹어", 4, [], []),
    ("네 명인데 다섯 살 아이가 채소를 안 먹어", 4, [], []),
    ("네 명이고 채소를 안 먹는 아이 한 명이 있어", 4, [], []),
])
def test_some_guests_diets_and_everyones_allergies(text, count, excludes, allergens):
    rules = extract_rules(text, TODAY)
    assert (rules.headcount, rules.excludes, rules.allergens) == (count, excludes, allergens)
    said = [word for word in ("비건", "채식", "채소") if word in text]
    merged = merge_conditions(text, rules, json.dumps({"headcount": count, "excludes": said}), today=TODAY)
    assert (merged.headcount, merged.excludes, merged.allergens) == (count, excludes, allergens)


@pytest.mark.parametrize(("text", "diet"), [
    ("우리 한 명은 비건이야", "비건"),
    ("저희 한 명이 채식이에요", "채식"),
    ("우리 비건 한 명 있어", "비건"),
])
def test_one_person_in_our_group_does_not_set_the_group_diet_or_size(text, diet):
    rules = extract_rules(text, TODAY)
    assert (rules.headcount, rules.excludes) == (None, [])
    merged = merge_conditions(text, rules, json.dumps({"headcount": 1, "excludes": [diet]}), today=TODAY)
    assert (merged.headcount, merged.excludes) == (None, [])


@pytest.mark.parametrize("text", ["우리 둘 비건인데 4인분 해줘", "비건 둘이서 먹을 3인분"])
def test_serving_size_does_not_make_a_group_diet_partial(text):
    rules = extract_rules(text, TODAY)
    assert rules.excludes == ["비건"]
    assert merge_conditions(text, rules, '{"excludes": ["비건"]}', today=TODAY).excludes == ["비건"]


@pytest.mark.parametrize(("text", "count"), [
    ("아이 여섯에 어른 둘이야", 8),
    ("어른 여섯에 아기 하나야", 7),
    ("선물할 쿠키야. 선생님 세 분께 드릴 거야", 3),
    ("부모님 두 분 모시고 저녁", None),
    ("10분 안에 되는 저녁", None),
    ("세 식구 먹을 거야", 3),
    ("집에서 프로포즈하려고 해", 2),
    ("일곱 명이고 2박 3일 먹을 거", 7),
    ("2박 3일 여행 가", None),
    ("여섯 명이 모이는데 한 명은 비건이야", 6),
    ("네 명이서 가고 한 명은 견과류 알레르기야", 4),
    ("친구 한 명은 비건이야", None),
    ("우리 부부랑 친구 네 명이 먹을 거야. 손님 한 명이 새우 알레르기가 있어", 6),
    ("우리 부부랑 부모님이랑 친구 네 명 집들이", None),
    ("부모님 네 분 모시고 우리 부부까지 여섯 명이서", 6),
    ("우리 부부 포함 여섯 명", 6),
    ("우리 부부 집들이", None),
    ("친구 커플이랑 우리 커플이랑 홈파티", 4),
    ("여자친구랑 한강 피크닉", 2),
    ("여자친구 생일이라 여자친구랑 저녁", 2),
    ("여자친구랑 셋이 저녁", 3),
    ("여자친구랑 친구들이랑 캠핑", None),
    ("여자친구랑 집들이", None),
    ("여자친구랑 헤어져서 야식", None),
    ("여자친구 생일", None),
    ("남편이랑 아들 둘 데리고 캠핑", 4),
    ("남편이랑 아들 둘이 먹을 저녁", 2),
    ("남편이랑 아이 여섯 살이랑 저녁", None),
    ("시부모님 모시고 남편이랑 집들이", None),
    ("아내랑 장모님이랑 저녁", None),
    ("우리 부부랑 친구 부부 두 쌍 초대", None),
    ("남편이랑 둘 다 과음했어", 2),
    ("언니랑 오빠랑 둘 다 못 먹어", None),
    ("김밥이랑 떡볶이 둘 다 좋아", None),
    ("여덟 명이서 하려다가 다섯 명이서 하기로 했어", 5),
    ("두 명이 먹으려다가 세 명 더 와", None),
])
def test_headcount_counts_everyone_once(text, count):
    rules = extract_rules(text, TODAY)
    assert rules.headcount == count
    if count is None and "한 명" in text:
        assert merge_conditions(text, rules, '{"headcount": 1}', today=TODAY).headcount is None
    if count is None and "친구 네 명" in text:
        assert merge_conditions(text, rules, '{"headcount": 4}', today=TODAY).headcount is None


@pytest.mark.parametrize(("text", "excludes"), [
    ("여섯 명인데 한 명은 비건이야", []),
    ("둘이 비건 브런치", ["비건"]),
    ("비건 친구 두 명 초대해서 나까지 셋이", ["비건"]),
    ("애가 채소를 안 먹어", []),
    ("나는 채소 안 먹어", ["채소"]),
    ("우리 아이가 새우를 안 먹어", ["새우"]),
    ("아이들이 매운 건 못 먹어", ["매운 음식"]),
    ("인삼은 못 드셔", ["인삼"]),
])
def test_one_guests_diet_and_picky_eating_are_not_exclusions(text, excludes):
    rules = extract_rules(text, TODAY)
    assert rules.excludes == excludes
    if not excludes:  # A model that adds them anyway does not win.
        word = "비건" if "비건" in text else "채소"
        answer = json.dumps({"excludes": [word]})
        assert merge_conditions(text, rules, answer, today=TODAY).excludes == []


@pytest.mark.parametrize(("text", "won"), [
    ("간식 만원어치만", 10000), ("만 원 안쪽으로", 10000), ("만오천 원", 15000), ("이십만 원", 200000),
    ("십오만원", 150000), ("그것만 원해", None), ("5만원", 50000),
    ("10만원에서 7만원으로 줄일게", 70000), ("5만원에서 8만원 정도로 올려줘", 80000), ("십만원에서 칠만원으로 바꿔줘", 70000),
])
def test_money_said_in_words(text, won):
    assert extract_rules(text, TODAY).budget.amountKrw == won


@pytest.mark.parametrize(("text", "excludes"), [
    ("3일 동안 먹을 밑반찬", []),
    ("일주일 동안 못 먹었어", []),
    ("한동안 못 먹었어", []),
    ("우동 안 먹어", ["우동"]),
    ("우동안 먹어", ["우동"]),
    ("설탕은 안 넣을래", ["설탕"]),
    ("설탕이 안 들어간 간식", ["설탕"]),
    ("소금 안 들어간 닭가슴살 식단", ["소금"]),
    ("소금이랑 설탕 안 넣은 걸로", ["소금", "설탕"]),
    ("오이 안 들어가는 걸로", ["오이"]),
    ("고수는 절대 넣지 마", ["고수"]),
    ("새우 넣지 말고 해줘", ["새우"]),
    ("양파는 안 넣어도 돼", []),
    ("양파 넣지 않아도 돼", []),
    ("냉장고에 안 들어가", []),
    ("냉장고에 안 들어간 고기", []),
    ("많이 안 넣을래", []),
])
def test_foods_left_out_of_the_pot(text, excludes):
    assert extract_rules(text, TODAY).excludes == excludes


@pytest.mark.parametrize(("text", "excludes"), [
    ("치즈가 안 들어간 피자", ["치즈"]),
    ("참치가 안 들어간 샌드위치", ["참치"]),
    ("고기 안 들어가는 김밥", ["고기"]),
    ("고기 안 넣는 비빔밥", ["고기"]),
    ("고기 안 들어가는지 알려 줘", []),
    ("손이 안 들어가는 요리", []),
    ("시간 안 들어가는 요리", []),
    ("냉이 안 넣은 된장국", ["냉이"]),
    ("새우도 빼줘", ["새우"]),
    ("새우가 싫어", ["새우"]),
    ("땅콩이 들어가면 안 돼", ["땅콩"]),
    ("닭고기만 빼줘", ["닭고기"]),
    ("새우나 게 빼줘", ["게", "새우"]),
    ("오이나 게 빼줘", ["게", "오이"]),
    ("수박이나 게 빼줘", ["게", "수박"]),
    ("혹시나 게 빼줘", ["게"]),
    ("맵거나 게 빼줘", ["게"]),
    ("특히나 게 빼줘", ["게"]),
    ("게가 싫어", ["게"]),
    ("내가 싫어", []),
    ("친구가 싫어", []),
    ("포도도 빼줘", ["포도"]),
    ("아보카도 싫어", ["아보카도"]),
    ("아보카도 빼줘", ["아보카도"]),
    ("바나나 빼줘", ["바나나"]),
    ("바나나 우유 빼줘", ["우유"]),
    ("오이 빼줘", ["오이"]),
    ("떡볶이 말고", ["떡볶이"]),
    ("새송이 빼줘", ["새송이"]),
    ("골뱅이 빼줘", ["골뱅이"]),
    ("차돌박이 싫어", ["차돌박이"]),
    ("수박이 싫어", ["수박"]),
    ("계란말이 빼줘", ["계란말이"]),
])
def test_a_particle_is_not_part_of_the_food(text, excludes):
    assert extract_rules(text, TODAY).excludes == excludes


def test_a_diet_of_everyone_counts_for_everyone():
    for text in ("세 명이 모두 비건이야", "세 명이  모두 비건이야"):
        rules = extract_rules(text, TODAY)
        assert (rules.headcount, rules.excludes) == (3, ["비건"])
    assert extract_rules("여섯 명인데 한 명은 비건이야", TODAY).excludes == []


@pytest.mark.parametrize(("said", "count"), [(5, 5), (4, None)])
def test_a_model_may_add_up_the_groups(said, count):
    text = "남자 2명, 여자 3명이 피자 또는 치킨 먹을 저녁"
    assert merge_conditions(
        text, extract_rules(text, TODAY), json.dumps({"headcount": said}), today=TODAY
    ).headcount == count


@pytest.mark.parametrize("text", ["2명 또는 3명이 먹을 저녁", "2명이나 3명이 먹을 저녁"])
def test_alternatives_do_not_add_up(text):
    merged = merge_conditions(text, extract_rules(text, TODAY), '{"headcount": 5}', today=TODAY)
    assert merged.headcount is None


@pytest.mark.parametrize(("dish", "foods", "made"), [
    ("소고기탕수육", ["소고기"], True), ("수육", ["소고기"], False),
    ("토마토스파게티", ["토마토"], False), ("토마토스파게티", ["스파게티면"], True),
])
def test_what_a_dish_is_made_of(dish, foods, made):
    recipe = kitchen((dish, foods, {})).recipes[0]
    assert GenerationData._made_of(dish, recipe) is made


def test_a_complete_recipe_goes_before_one_without_noodles():
    menu = kitchen(("짜장면", ["양파"], {}), ("짜장면(2인분)", ["중화면", "양파"], {}))
    assert set(cards(None, dishes=["짜장면"], kitchen=menu)) == {"짜장면(2인분)"}


def test_a_day_for_sweets_never_offers_a_meal():
    menu = kitchen(
        ("쿠키", ["박력분"], {"auto": False}), ("복숭아화채", ["복숭아"], {"auto": False}),
        ("오이무침", ["오이"], {"popularity": 9.0}), ("피자빵", ["치즈"], {"popularity": 9.0}),
    )
    assert set(cards("화이트데이", ["글루텐"], kitchen=menu)) == {"복숭아화채"}


def test_leaving_an_ingredient_out_keeps_the_dish():
    rules = extract_rules("치즈 안 들어간 피자", TODAY)
    assert (rules.excludes, rules.dishes) == (["치즈"], ["피자"])


@pytest.mark.parametrize(("text", "answer", "excludes", "dishes"), [
    ("초밥 해 먹을래. 간장이랑 와사비는 있어.", {"excludes": ["간장", "와사비"], "dishes": ["초밥"]}, [], ["초밥"]),
    ("떡국 끓일래. 사골 육수랑 김은 집에 있어.", {"excludes": ["사골 육수", "김"], "dishes": ["떡국"]}, [], ["떡국"]),
    ("맥주는 냉장고에 있으니까 저녁만", {"excludes": ["맥주"]}, [], []),
    ("냉장고에 계란이랑 두부가 남았는데 뭐 해 먹지", {"dishes": ["계란", "두부"]}, [], []),
    ("미역국은 꼭 있어야 해", {"dishes": ["미역국"]}, [], ["미역국"]),
    ("연어는 못 먹는 친구가 있어", {"excludes": ["연어"]}, ["연어"], []),
    ("된장은 있어. 두부는 빼줘", {"excludes": ["된장", "두부"]}, ["두부"], []),
    ("카레에 새우가 들어 있으니 빼줘", {"excludes": ["새우"]}, ["새우"], ["카레"]),
    ("새우가 있어서 못 먹겠어", {"excludes": ["새우"]}, ["새우"], []),
    ("새우가 있어서 안 먹어", {"excludes": ["새우"]}, ["새우"], []),
    ("새우가 있어서 싫어", {"excludes": ["새우"]}, ["새우"], []),
    ("땅콩 넣어 만든 소스는 못 먹어", {"excludes": ["땅콩"]}, ["땅콩"], []),
    ("불도 못 써", {"excludes": ["불"]}, [], []),
    ("추석에 명절 음식 조금", {"dishes": ["명절 음식"]}, [], []),
    ("담백한 한식으로 저녁", {"dishes": ["담백한 한식", "저녁 메뉴"]}, [], []),
    ("전복 요리 해줘", {"dishes": ["전복 요리"]}, [], ["전복 요리"]),
    ("전복은 꼭 넣고 싶어", {"excludes": ["전복"]}, [], []),
    ("땅콩 알레르기가 있어", {"excludes": ["땅콩"]}, [], []),
    ("버터랑 파스타 면은 있어", {"dishes": ["파스타"]}, [], []),
    ("바로 먹을 수 있는 걸로", {"dishes": ["바로 먹을 수 있는 음식", "집들이"]}, [], []),
    ("친구 케이크를 만들 거야. 설탕은 집에 있고", {"dishes": ["케이크"], "excludes": ["설탕"]}, [], ["케이크"]),
    ("집에서 파티", {"dishes": ["홈파티", "홈 파티", "술안주", "기본 식재료", "크리스마스 이브"]}, [], []),
    ("보드게임 하면서 먹을 거", {"dishes": ["보드게임", "브라이덜 샤워", "글램핑"]}, [], []),
    ("속이 쓰려", {"dishes": ["자극 없는 음식", "간단하게 먹을 음식", "한식 상", "따뜻한 먹을 거"]}, [], []),
    ("맛있는 거", {"dishes": ["국물 요리", "호박 디저트", "전 요리", "냉이된장국", "마라샹궈", "붕어빵", "해장국"]}, [],
     ["국물 요리", "호박 디저트", "전 요리", "냉이된장국", "마라샹궈", "붕어빵", "해장국"]),
    ("캠핑 가서 먹을래", {"dishes": ["캠핑 바베큐", "김장 수육", "크리스마스 홈파티", "브라이덜 샤워", "생신상"]}, [], ["캠핑 바베큐", "김장 수육"]),
    ("기름진 건 좀 그래", {"excludes": ["기름진 거"]}, ["기름진 음식"], []),
    ("도시락으로 김밥", {"dishes": ["도시락", "김밥"]}, [], ["김밥"]),
    ("김밥 만들 수 있어?", {"dishes": ["김밥"]}, [], ["김밥"]),
    ("떡볶이 맛있어 보여", {"dishes": ["떡볶이"]}, [], ["떡볶이"]),
    ("갈비찜 할 시간이 있어", {"dishes": ["갈비찜"]}, [], ["갈비찜"]),
    ("파스타 면은 집에 있어. 파스타 만들어 줘", {"dishes": ["파스타"]}, [], ["파스타"]),
    ("김밥은 집에 있어", {"dishes": ["김밥"]}, [], []),
    ("김밥은 냉장고 안에 있어", {"dishes": ["김밥"]}, [], []),
    ("김밥하고 라면은 집에 있어", {"dishes": ["김밥", "라면"]}, [], []),
    ("김밥은 집에 있어. 김밥 두 줄이야", {"dishes": ["김밥"]}, [], []),
    ("파스타 면은 집에 있어. 파스타가 먹고 싶어", {"dishes": ["파스타"]}, [], ["파스타"]),
    ("파스타 면은 집에 있어. 파스타 좀 만들어 줘", {"dishes": ["파스타"]}, [], ["파스타"]),
    ("오이는 안 좋아하고 라면은 집에 있어", {"excludes": ["오이", "라면"]}, ["오이"], []),
    ("김치찌개 재미있네", {"dishes": ["김치찌개"]}, [], ["김치찌개"]),
    ("양파는 넣고 버섯은 넣지 마", {"excludes": ["양파", "버섯"]}, ["버섯"], []),
    ("양파는 넣고 싶지 않아", {"excludes": ["양파"]}, ["양파"], []),
    ("양파는 넣을 필요 없어", {"excludes": ["양파"]}, ["양파"], []),
])
def test_model_answer_keeps_only_unwanted_foods_and_real_dishes(text, answer, excludes, dishes):
    merged = merge_conditions(text, extract_rules(text, TODAY), json.dumps(answer), today=TODAY)
    assert (merged.excludes, merged.dishes) == (excludes, dishes)


@pytest.mark.parametrize(("text", "guess", "count"), [
    ("부모님 모시고 집들이", 4, None),
    ("아이랑 쿠키 만들래", 2, None),
    ("추석에 부모님이랑 오빠네 부부가 와", 5, None),
    ("부모님이랑 셋이 저녁", 3, 3),
])
def test_model_does_not_guess_how_many_people(text, guess, count):
    answer = json.dumps({"headcount": guess})
    assert merge_conditions(text, extract_rules(text, TODAY), answer, today=TODAY).headcount == count


@pytest.mark.parametrize("text, allergens", [
    ("한 명이 새우 알러지, 아 새우는 괜찮고 게 알러지랬어", ["게"]),
    ("새우 알러지인데, 아 새우는 괜찮고 게 알러지", ["게"]),
    ("새우 알러지야 아 새우는 괜찮고 게 알러지야", ["게"]),
    ("새우 알러지예요, 아 새우는 괜찮고 게 알러지예요", ["게"]),
    ("새우 알러지, 아 새우는 괜찮고 대신 게 알러지", ["게"]),
    ("새우 알러지인데 새우는 괜찮고 대신 게 알러지야", ["게"]),
    ("새우 알러지인데 새우는 괜찮고 게 알러지도 있어", ["새우", "게"]),  # "too": not taken back
    ("새우 알러지인데 익힌 새우는 괜찮고 게 알러지야", ["새우", "게"]),  # only when cooked
    ("친구는 새우 알러지고 나는 새우 괜찮고 게 알러지야", ["새우", "게"]),  # two people
    ("친구는 새우 알러지인데 나는 새우 괜찮고 게 알러지야", ["새우", "게"]),
    ("새우 알러지 있어. 새우는 괜찮은 줄 알았어", ["새우"]),
    ("넷이서 먹는데 한 명이 땅콩 알레르지가 있대", ["땅콩"]),
    ("넷이서 먹는데 한 명이 땅콩알로지가 있대", ["땅콩"]),
    ("땅콩 알로지는 없어", []),
])
def test_an_allergy_said_aloud_is_read(text, allergens):
    rules = extract_rules(text, TODAY)
    assert rules.allergens == allergens
    # A model that still names the food taken back does not bring it in again.
    model = json.dumps({"allergens": ["새우", *allergens] if allergens == ["게"] else allergens}, ensure_ascii=False)
    assert merge_conditions(text, rules, model, today=TODAY).allergens == allergens


@pytest.mark.parametrize("text, allergens", [
    ("새우 알러지인데 새우는 괜찮을까요? 게 알러지는 없어요", ["새우"]),
    ("새우 알러지인데 새우는 괜찮겠죠? 게 알러지는 없어요.", ["새우"]),
    ("새우 알러지인데 새우는 괜찮아요. 게 알러지는 없어요", ["새우"]),  # nothing instead
    ("새우 알러지예요. 새우 아니면 게 알러지예요", ["새우", "게"]),
    ("새우 알러지 아니면 게 알러지예요", ["새우", "게"]),
    ("새우 알러지인데 새우는 괜찮나요? 게 알러지예요", ["새우", "게"]),
    ("새우 알러지인데 새우는 괜찮아요? 게 알러지예요", ["새우", "게"]),
    ("새우 알러지인데 새우는 괜찮으면 게 알러지야", ["새우", "게"]),
    ("새우 알러지인데 새우는 괜찮다면 게 알러지야", ["새우", "게"]),
    ("새우 알러지인데 새우는 괜찮고 게 알러지일까요?", ["새우", "게"]),
])
def test_a_question_or_condition_never_takes_an_allergy_back(text, allergens):
    rules = extract_rules(text, TODAY)
    assert rules.allergens == allergens
    # Nor does a model that leaves it out.
    model = json.dumps({"allergens": []})
    assert merge_conditions(text, rules, model, today=TODAY).allergens == allergens


@pytest.mark.parametrize("text", [
    "새우 알러지, 새우 아니고 게 알러지야", "새우 알러지, 아 새우 아니야 게 알러지야",
    "새우 알러지, 아 새우는 괜찮아요. 게 알러지예요", "새우 알러지, 새우는 괜찮은데 게 알러지야",
    "새우 알러지, 아니 새우는 괜찮대 게 알러지래",
])
def test_a_clear_correction_takes_an_allergy_back(text):
    assert extract_rules(text, TODAY).allergens == ["게"]


@pytest.mark.parametrize("text, excludes", [
    ("오징어 좀 빼줘", ["오징어"]), ("고수는 꼭 빼줘", ["고수"]), ("고수도 배 줘", ["고수"]),
    ("소스는 매운 거 베어줘", ["매운 음식"]), ("오징어 좀 베줘", ["오징어"]), ("사과랑 배 줘", []),
])
def test_an_exclusion_said_aloud_is_read(text, excludes):
    assert extract_rules(text, TODAY).excludes == excludes


@pytest.mark.parametrize("text, situation", [
    ("서울 숲 갈 건데 아이돌 포함해서 여섯 명이야", "피크닉"), ("아이돌잔치 준비해", "돌·백일상"), ("아이 돌이야", "돌·백일상"),
    ("퇴근하고 혼자 알리오 올리오 해 먹을래", "일상 식사"), ("퇴근하고 동료랑 한강에서 먹을 거야", "피크닉"),
])
def test_an_occasion_said_aloud_is_read(text, situation):
    assert find_situation(text).label == situation
