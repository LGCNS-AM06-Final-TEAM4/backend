"""Situations the service knows: the words that mean them and the dishes their four cards offer.

Extraction and recipe selection share this table, so a situation that is understood also has dishes.
"""

import re
from typing import NamedTuple

BAKING = (
    r"베이킹|(?:케이크|케익)로|(?:케이크|케익|쿠키|빵|머핀|타르트|스콘|마들렌)[^.!?]{0,15}?(?:만들|만드|굽|구울|구워|구우)"
)
PARENTS = r"부모님|어머님|아버님|장모|장인|시댁|친정|한식"


class Situation(NamedTuple):
    label: str
    pattern: str
    # Endings of recipe names, one entry per card and best first. Entries after the fourth are
    # spares for conditions that rule an earlier one out. Empty: any popular dish.
    menus: tuple[tuple[str, ...], ...] = ()
    dishes_per_card: int = 1

    @property
    def baking(self) -> bool:
        return "베이킹" in self.label


def both(first, second):
    return rf"(?s)(?=.*(?:{first}))(?=.*(?:{second}))"


CAKE = ("케이크", "케익")
PANCAKE = ("동그랑땡", "전")
# Sweets that can do without milk, egg and flour, for conditions that leave no cake.
NO_OVEN = (("빵",), ("화채",), ("양갱", "젤리"))
# Some sources forget the food a dish is made of ("토마토파스타" without pasta). The cart would miss it
# too, so such a recipe is not offered for a situation.
MADE_OF = {
    "미역국": "미역",
    "잡채": "당면",
    "파스타": r"파스타|스파게티|푸실리|펜네|마카로니|링귀네|페투치네",
    "김밥": r"김$",
    "샌드위치": r"빵$|바게트|치아바타|베이글",
    "토스트": r"빵$|바게트",
    "떡국": "떡",
    "떡볶이": "떡",
    "치킨": "닭",
    "닭강정": "닭",
    "주먹밥": "밥|쌀|백미|현미",
    "볶음밥": "밥|쌀|백미|현미",
    "참치": "참치",
    "팝콘": "옥수수",
    "칼국수": "면$|국수|밀가루",
    "비빔국수": "면|국수",
    "짜장면": "면",
    "수육": "돼지|삼겹|목살|앞다리",
}
# Kinds of dishes a user turns down with one word, as endings of recipe names.
DISH_KINDS = {
    "전": ("전", "부침개", "동그랑땡"),
    "부침개": ("전", "부침개", "동그랑땡"),
    "국": ("국",),
    "탕": ("탕",),
    "찜": ("찜",),
    "죽": ("죽",),
    "밥": ("밥",),
    "면": ("면", "국수", "우동", "파스타", "스파게티"),
    "빵": ("빵",),
    "떡": ("떡",),
    "회": ("회",),
    "케이크": CAKE,
    "케익": CAKE,
    "파스타": ("파스타", "스파게티"),
    "스파게티": ("파스타", "스파게티"),
}
# A word that ends like this names a cooked dish, not something to buy.
DISH_ENDING = re.compile(
    r".(?:국|(?<!설)탕|찌개|전골|찜|볶음|구이|조림|무침|전|밥|죽|파스타|스파게티|피자|샐러드|샌드위치|스테이크|"
    r"불고기|떡볶이|잡채|케이크|케익|쿠키|치킨|리조또|카레)$|^(?:불고기|떡갈비|닭갈비|잡채|피자|샐러드|샌드위치|"
    r"스테이크|떡볶이|케이크|케익|쿠키|치킨|리조또)$"
)
HANGOVER = (("콩나물국",), ("북엇국", "북어국", "황태해장국"), ("해장국",), ("짬뽕", "순두부찌개"))
LUNCH_BOX = (("주먹밥",), ("샌드위치",), ("김밥",), ("유부초밥", "토스트"))
RAINY = (("부추전", "파전"), ("김치전",), ("수제비", "칼국수"), ("감자전",))
BIRTHDAY = "생일|생신"
CHRISTMAS = "크리스마스|성탄"
HALLOWEEN = "할로윈|핼러윈|핼로윈|할러윈"
TEACHERS_DAY = r"스승의\s*날"

# The first match wins. "생일" comes before "홈파티", and a drink "at a birthday yesterday" is a hangover.
SITUATIONS = (
    Situation(
        "속 편한 해장",
        both(r"해장|숙취|과음|술병", r"속\s*편|속이?\s*(?:쓰|안\s*좋)|자극|(?<![가-힣])죽(?![가-힣])"),
        (("죽",), ("계란찜", "달걀찜"), ("스프", "수프"), ("누룽지", "콩나물국")),
    ),
    # "아침은 해장국" on a camping trip names a dish, not a hangover.
    Situation("해장", r"해장(?!국)|숙취|과음|술병|너무\s*마셨|술\s*마신\s*다음", HANGOVER),
    Situation(
        "생일 홈베이킹", both(BIRTHDAY, BAKING),
        (CAKE, ("쿠키",), ("타르트",), ("머핀", "스콘"), *NO_OVEN),
    ),
    Situation(
        "생일상", both(BIRTHDAY, rf"생신|생일상|미역국|{PARENTS}"),
        (("미역국",), ("불고기",), ("잡채",), ("갈비찜", *PANCAKE)),
    ),
    # The birthday comes first, and Christmas keeps its place on the table.
    Situation(
        "크리스마스 생일", both(BIRTHDAY, CHRISTMAS),
        (("미역국",), CAKE, ("스테이크",), ("파스타",), ("샐러드",)),
    ),
    Situation(
        "생일", BIRTHDAY,
        (("미역국",), CAKE, ("불고기",), ("파스타",), ("잡채",), ("샐러드",)),
    ),
    Situation(
        "크리스마스 홈베이킹", both(CHRISTMAS, BAKING),
        (("쿠키",), CAKE, ("머핀", "스콘"), ("타르트",), *NO_OVEN),
    ),
    Situation(
        "크리스마스", CHRISTMAS, (("스테이크",), ("파스타",), ("리조또", "감바스"), ("샐러드",))
    ),
    Situation(
        "할로윈 홈베이킹", both(HALLOWEEN, rf"{BAKING}|디저트"),
        (("쿠키",), CAKE, ("푸딩",), ("머핀",), *NO_OVEN),
    ),
    Situation(
        "할로윈", HALLOWEEN,
        (("단호박에그슬럿", "에그슬럿"), ("파스타",), ("피자", "치킨"), ("단호박스프", "단호박죽")),
    ),
    Situation(
        "스승의 날 홈베이킹", both(TEACHERS_DAY, rf"{BAKING}|선물"),
        (("쿠키",), ("스콘", "머핀"), ("타르트",), ("강정",), *NO_OVEN),
    ),
    Situation("스승의 날", TEACHERS_DAY, (("불고기",), ("잡채",), ("샐러드",), PANCAKE)),
    Situation(
        "빼빼로데이 홈베이킹", r"빼빼로\s*데이", (("빼빼로",), ("쿠키",), ("강정",), ("푸딩",), *NO_OVEN),
    ),
    Situation(
        "어린이날", r"어린이\s*날",
        (("돈까스",), ("꼬마김밥", "유부초밥"), ("함박스테이크",), ("떡갈비",), ("오므라이스",)),
    ),
    Situation(
        "돌·백일상",
        r"돌잔치|돌상|첫\s*돌|(?:아기|아이|조카|아들|딸)\s*돌(?!보|아|봐|려|이켜)|백일\s*(?:상|잔치)|아기\s*(?:100일|백일)",
        (("미역국",), ("잡채",), ("불고기",), PANCAKE, ("갈비찜",)),
    ),
    # Food for the car, not the holiday table.
    Situation(
        "귀성길", both(r"귀성|귀경|명절|추석|설날|설에|설\s*연휴", r"귀성|귀경|차\s*안|차에서|차\s*타고|휴게소"),
        LUNCH_BOX,
    ),
    Situation(
        "정월대보름", r"대보름|오곡밥", (("오곡밥", "찰밥", "비빔밥"), ("나물",), ("된장국",), ("된장무침",)),
    ),
    # 떡국 is for 설날, never for 추석.
    # No recipe makes 송편 yet, so 나물 takes its card. The other 추석 dishes are spares.
    Situation(
        "추석", r"추석|한가위",
        (("잡채",), ("갈비찜",), PANCAKE, ("송편", "나물"), ("탕국",), ("산적", "육전"), ("불고기",)),
    ),
    Situation(
        "설날", r"설날|구정|새해|설\s*(?:명절|연휴|음식|상차림)",
        (("떡국", "만둣국"), ("갈비찜",), PANCAKE, ("잡채",)),
    ),
    Situation(
        "연말 모임", r"연말(?!\s*정산)|송년|망년|카운트다운|해넘이",
        (("스테이크",), ("밀푀유나베", "전골"), ("카나페",), ("샐러드",), ("파스타",)),
    ),
    Situation("명절", r"명절|차례상", (("갈비찜",), ("잡채",), PANCAKE, ("나물",))),
    Situation(
        "부모님 집들이", both("집들이", PARENTS),
        (("불고기",), ("잡채",), ("전골", "갈비찜"), PANCAKE),
    ),
    Situation(
        "집들이", "집들이",
        (("스테이크",), ("파스타",), ("샐러드",), ("밀푀유나베", "월남쌈")),
    ),
    # Beginners buy basics that go into several easy dishes, so each card holds two of them.
    Situation(
        "자취 시작", both("자취", r"처음|시작|첫|기본\s*(?:식재료|재료|양념)"),
        (
            ("계란볶음밥", "달걀볶음밥"), ("참치김치볶음밥", "참치두부주먹밥", "김치볶음밥"), ("카레라이스",), ("간장계란밥", "계란밥"),
            ("참치계란말이", "계란말이"), ("감자조림",), ("두부조림",), ("계란국",),
        ),
        dishes_per_card=2,
    ),
    Situation("백패킹", "백패킹|비박", LUNCH_BOX),
    Situation(
        "캠핑 국물 요리", both("캠핑|차박|글램핑", "국물|찌개|전골"),
        (("부대찌개",), ("김치찌개",), ("전골",), ("된장찌개",)),
    ),
    Situation(
        "캠핑", "캠핑|차박|글램핑",
        (("삼겹살", "삼겹살구이", "목살구이"), ("꼬치",), ("새우구이",), ("버섯구이",)),
    ),
    Situation(
        "하산 후 술상", both(r"하산|등산|산에서", r"막걸리|안주|한\s*잔|술상"),
        (("파전", "부추전"), ("두부김치",), ("김치전",), ("골뱅이무침", "감자전")),
    ),
    Situation("갯벌 체험", r"갯벌|조개\s*캐", (("칼국수",), ("수제비",), ("바지락국",), ("파전",))),
    Situation("계곡 물놀이", "계곡|물놀이", (("닭죽",), ("수제비",), ("칼국수",), ("부대찌개",))),
    Situation(
        "스키장", r"스키|스노보드|스노우보드", (("전골",), ("부대찌개",), ("불고기",), ("김치찌개",)),
    ),
    Situation(
        "여름휴가", r"휴가|펜션",
        (("삼겹살", "삼겹살구이"), ("부대찌개",), ("떡볶이",), ("꼬치",), ("볶음밥",)),
    ),
    Situation("자전거 라이딩", "자전거|라이딩", LUNCH_BOX),
    Situation("콘서트", "콘서트|공연(?!히)|페스티벌", LUNCH_BOX),
    Situation(
        "서핑", "서핑", (("닭가슴살스테이크", "닭가슴살구이"), ("연어샐러드",), ("덮밥",), ("두부샐러드",)),
    ),
    Situation(
        "운동 후",
        r"(?:운동|헬스|필라테스|요가|러닝|조깅|크로스핏)장?(?:을|를)?\s*(?:끝|마치|마친|하고\s*(?:나|와|먹)|갔다|다녀|직후|후(?!식))",
        (("닭가슴살샐러드", "닭가슴살스테이크", "닭가슴살구이"), ("두부샐러드",), ("연어샐러드",), ("덮밥",)),
    ),
    Situation(
        "템플스테이", "템플", (("두부조림",), ("나물",), ("비빔밥",), ("된장국",)),
    ),
    Situation(
        "귀국", r"귀국|해외\s*(?:여행|출장)[^.!?]{0,12}?(?:돌아|다녀|갔다)",
        (("김치찌개",), ("된장찌개",), ("제육볶음",), ("비빔밥",)),
    ),
    Situation(
        "김장", r"김장|겉절이|김치\s*담[그가]", (("고기수육", "보쌈"), ("겉절이",), ("배추된장국",), ("두부김치",)),
    ),
    Situation(
        "삼겹살데이", r"삼겹살\s*데이",
        (("삼겹살",), ("삼겹살구이",), ("숙주볶음",), ("제육볶음",), ("비빔국수",)),
    ),
    Situation(
        "복날", r"초복|중복(?:날|에|이라|인데)|말복|복날|삼복",
        (("삼계탕", "닭곰탕", "닭죽"), ("장어구이", "전복죽"), ("닭볶음탕", "닭도리탕"), ("전복밥", "육개장")),
    ),
    Situation("블랙데이", r"블랙\s*데이", (("짜장면",), ("탕수육",), ("볶음밥",), ("마파두부",))),
    Situation(
        "봄나물 밥상", r"봄\s*나물|냉이|두릅|달래(?:무침|장|된장)",
        (("달래무침",), ("나물",), ("된장국",), ("비빔밥",)),
    ),
    Situation(
        "감기", r"감기(?=\s*(?:기운|걸|올|몸살|에|때|야|라|$))|몸살|목이?\s*(?:칼칼|아프|아파|부었)",
        (("배숙",), ("소고기죽", "죽"), ("콩나물국",), ("계란국", "달걀국")),
    ),
    Situation(
        "사랑니 발치", r"사랑니|발치|치과|(?:못|안)\s*씹",
        (("계란찜", "달걀찜"), ("스프", "수프"), ("죽",), ("푸딩",)),
    ),
    Situation(
        "아이 도시락",
        r"(?s)(?!.*(?:피크닉|소풍|나들이|한강))(?:(?=.*(?<![가-힣])(?:애|아이|아들|딸|유치원))(?=.*도시락)|.*캐릭터\s*도시락)",
        (("주먹밥",), ("유부초밥", "꼬마김밥"), ("볶음밥",), ("떡갈비",)),
    ),
    Situation(
        "밀프렙", r"밀프렙|(?:일주일|한\s*주|며칠|사흘)\s*(?:치|분)",
        (("장조림",), ("볶음밥",), ("닭가슴살구이",), ("멸치볶음",)),
    ),
    Situation(
        "방학 점심", "방학", (("볶음밥",), ("카레라이스",), ("주먹밥",), ("오므라이스",)),
    ),
    Situation("시험기간", r"시험\s*기간|밤샘|밤새(?:야|워)|야근", (*LUNCH_BOX[:3], ("강정",))),
    # Nothing here has to be reheated, for when the power is out.
    Situation("태풍 대비", r"태풍|폭설|정전|비상\s*식량", (*LUNCH_BOX[:3], ("샐러드",))),
    Situation("장마", "장마", RAINY),
    Situation("비 오는 날", r"(?<![가-힣])비\s*(?:가\s*)?(?:오|와|내리)|빗소리", RAINY),
    Situation(
        "피크닉", r"피크닉|소풍|나들이|한강|도시락",
        (("김밥",), ("샌드위치",), ("주먹밥", "유부초밥"), ("샐러드",)),
    ),
    Situation("브런치", "브런치", (("샌드위치",), ("샐러드",), ("스프", "수프"), ("오믈렛", "토스트"))),
    Situation(
        "로즈데이", r"로즈\s*데이", (("파스타",), ("스테이크",), ("리조또",), ("샐러드",)),
    ),
    # "100일" is an anniversary, "100일 동안" is not.
    Situation(
        "데이트", r"(?<!업)데이트|기념일|프로포즈|프러포즈|(?<!\d)[1-9]00일(?!\s*(?:동안|치|간|된|분))",
        (("스테이크",), ("파스타",), ("리조또",), ("샐러드",)),
    ),
    Situation(
        "영화 보기", r"영화[^.!?]{0,8}?(?:보면서|보려|몰아|정주행|볼\s|보기|틀)|무비|시네마",
        (("팝콘",), ("감자튀김", "핫도그"), ("피자",), ("떡볶이", "치킨")),
    ),
    Situation(
        "보드게임 모임", r"보드\s*게임", (("꼬마김밥", "김밥"), ("주먹밥",), ("꼬치",), ("카나페",)),
    ),
    Situation("야식", "야식", (("떡볶이",), ("치킨", "닭강정"), ("김치전", "파전"), ("볶음밥",))),
    Situation(
        "가족모임", r"가족\s*모임|환갑|칠순",
        (("불고기",), ("잡채",), ("전골", "갈비찜"), PANCAKE),
    ),
    Situation(
        "손님맞이", r"손님", (("불고기",), ("잡채",), ("스테이크",), ("샐러드",)),
    ),
    Situation(
        "술안주", r"안주|혼술|한잔\s*(?:하|할)|(?:맥주|소주|와인|막걸리)\s*한\s*잔",
        (("두부김치",), ("골뱅이무침", "오징어볶음"), ("치킨", "감자튀김"), ("계란말이",)),
    ),
    Situation("홈파티", "파티", (("스테이크",), ("파스타",), ("피자", "치킨"), ("샐러드",))),
    Situation("홈베이킹", BAKING, (("쿠키",), CAKE, ("머핀", "스콘"), ("타르트",), *NO_OVEN)),
    Situation("해장", "해장국", HANGOVER),
    Situation("일상 식사", r"아침|점심|저녁|혼밥|집밥|끼니|일상\s*식사"),
)
# Said about almost any occasion, so a more exact word in the same sentence is kept instead.
GENERIC = frozenset({"일상 식사", "홈파티", "손님맞이", "술안주"})
# Days said by their date. 추석, 설날 and 복날 move every year, so they need a calendar (WBS 3.9.6).
DAYS = {
    (1, 1): "새해", (3, 3): "삼겹살데이", (4, 14): "블랙데이", (5, 5): "어린이날", (5, 14): "로즈데이",
    (5, 15): "스승의 날", (10, 31): "할로윈", (11, 11): "빼빼로데이", (12, 24): "크리스마스",
    (12, 25): "크리스마스", (12, 31): "연말",
}
SAID_DATE = re.compile(r"(?<!\d)(\d{1,2})(?:월\s*(?:(\d{1,2})\s*일|마지막\s*날)|/(\d{1,2})(?![\d/]|\s*(?:인분|명|컵|큰술)))")
# We have no food for pets, and a person's birthday cake is not safe for them.
PET = re.compile(
    r"(?:강아지|반려견|반려묘|고양이|댕댕이|멍멍이|반려동물)(?:들)?(?:의|가|이|한테|에게|도|용)?\s*"
    r"(?:생일|생신|파티|케이크|케익|간식|밥|먹|줄|주려)"
)


SITUATION_LABELS = ", ".join(row.label for row in SITUATIONS)


def find_situation(text: str | None) -> Situation | None:
    text = text or ""
    if PET.search(text):
        return None
    found = _first(text)
    vague = found is None or found.label in GENERIC or found.label == "홈베이킹"
    if vague and (day := said_day(text)):  # "12월 25일에 쿠키" is baking for Christmas.
        return _first(f"{day} {text}")
    return found


def _first(text):
    return next((row for row in SITUATIONS if re.search(row.pattern, text)), None)


def said_day(text: str) -> str | None:
    for match in SAID_DATE.finditer(text):
        month = int(match[1])
        last = 31 if month in (10, 12) else 0
        if day := DAYS.get((month, int(match[2] or match[3] or last))):
            return day
    return None


def choose_situation(text: str, model: str | None) -> str | None:
    """The model reads context better, but the table knows the exact kinds of an occasion."""
    if PET.search(text):
        return None
    ruled, read = find_situation(text), find_situation(model)
    if ruled and (
        not model
        or read and read != ruled and read.label in ruled.label
        or ruled.label not in GENERIC and (read is None or read.label in GENERIC)
    ):
        return ruled.label
    return model
