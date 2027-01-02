"""Situations the service knows: the words that mean them and the dishes their four cards offer.

Extraction and recipe selection share this table, so a situation that is understood also has dishes.
"""

import re
from datetime import date, timedelta
from typing import NamedTuple

BAKING = (
    r"베이킹|(?:케이크|케익)로|(?:케이크|케익|쿠키|빵|머핀|타르트|스콘|마들렌)"
    r"(?:(?!(?<![가-힣])(?:안|못)\s*(?:만|굽|구))[^.!?]){0,15}?"  # "쿠키는 안 만들고" is no baking.
    r"(?:만들|만드|굽|구울|구워|구우)(?!지\s*(?:말|마|않|못))"
)
PARENTS = r"부모님|어머님|아버님|장모|장인|시댁|친정|한식"


class Situation(NamedTuple):
    label: str
    pattern: str
    # Endings of recipe names, one entry per card and best first. Entries after the fourth are
    # spares for conditions that rule an earlier one out. Empty: any popular dish.
    menus: tuple[tuple[str, ...], ...] = ()
    dishes_per_card: int = 1
    # A day for sweets: a meal is no answer to it, as for the baking rows.
    sweets: bool = False

    @property
    def baking(self) -> bool:
        return self.sweets or "베이킹" in self.label

    def menus_for(self, mode, said=""):
        """`said`: the user's own words, which tell 글램핑 from any other 캠핑."""
        if mode != "PREPARED":
            return self.menus
        first = next(
            (menus for label, pattern, menus in READY_SAID
             if label == self.label and re.search(rf"(?:{pattern})(?!\s*말고)", said)),
            READY_FIRST.get(self.label, ()),
        )
        named = {word for menu in first for word in menu}
        rest = (tuple(word for word in menu if word not in named) for menu in self.menus)
        return (*first, *filter(None, rest))


def both(first, second):
    return rf"(?s)(?=.*(?:{first}))(?=.*(?:{second}))"


def not_baking(pattern):
    """The occasion, unless the user wants to bake for it: "어버이날 쿠키 구워 드릴래"."""
    return rf"(?s)^(?!.*(?:{BAKING})).*(?:{pattern})"


def sweet_day(day):
    """The day of a sweet gift. "화이트데이에 둘이 저녁" is a date instead."""
    return (
        rf"(?s)^(?=.*(?:{day}))(?:(?=.*(?:{BAKING}|초콜[릿렛]|초코|사탕|쿠키|디저트|간식|선물))"
        r"|(?!.*(?:저녁|점심|식사|디너|코스|와인|스테이크|파스타)))"
    )


CAKE = ("케이크", "케익")
PANCAKE = ("동그랑땡", "전")
# The plain one first. Many pasta recipes are unusual ones.
PASTA = ("토마토스파게티", "파스타")
# Sweets that can do without milk, egg and flour, for conditions that leave no cake.
NO_OVEN = (("빵",), ("화채",), ("양갱", "젤리"))
# Some sources forget the food a dish is made of ("토마토파스타" without pasta). The cart would miss it
# too, so such a recipe is not offered for a situation.
PASTA_NOODLES = r"파스타|스파게티|푸실리|펜네|마카로니|링귀네|페투치네"
MADE_OF = {
    "미역국": "미역",
    "잡채": "당면",
    "파스타": PASTA_NOODLES,
    "스파게티": PASTA_NOODLES,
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
# Requests wider than one dish: no recipe is called that, so each card gets another dish of the kind.
GRILLED_MEAT = (("삼겹살", "삼겹살구이"), ("목살구이",), ("스테이크",), ("닭꼬치", "닭구이"))
BARBECUE = (("삼겹살", "삼겹살구이"), ("목살구이",), ("닭꼬치", "꼬치"), ("새우구이",))
WARM_SOUP = (("김치찌개",), ("된장찌개",), ("부대찌개",), ("어묵탕", "전골"))
MEAT_DISH = (("불고기",), ("제육볶음",), ("스테이크",), ("갈비찜", "수육"))
DISH_GROUPS = {
    "바베큐": BARBECUE, "바비큐": BARBECUE, "고기구이": GRILLED_MEAT, "국물": WARM_SOUP, "국물요리": WARM_SOUP,
    "고기": MEAT_DISH, "고기요리": MEAT_DISH,
    "호박디저트": (("단호박푸딩", "호박푸딩"), ("단호박양갱",), ("단호박머핀",), ("단호박케이크",)),
}
# A word that ends like this names a cooked dish, not something to buy.
DISH_ENDING = re.compile(
    r".(?:국|(?<!설)탕|찌개|전골|찜|볶음|구이|조림|무침|전|밥|죽|파스타|스파게티|피자|샐러드|샌드위치|스테이크|"
    r"불고기|떡볶이|잡채|케이크|케익|쿠키|치킨|리조또|카레)$|^(?:불고기|떡갈비|닭갈비|잡채|피자|샐러드|샌드위치|"
    r"스테이크|떡볶이|케이크|케익|쿠키|치킨|리조또)$"
)
HANGOVER = (("콩나물국",), ("북엇국", "북어국", "황태해장국"), ("해장국",), ("짬뽕", "순두부찌개"))
PICNIC = (("김밥",), ("주먹밥",), ("샌드위치",), ("유부초밥",), ("샐러드",))
LUNCH_BOX = (("주먹밥",), ("샌드위치",), ("김밥",), ("유부초밥", "토스트"))
RAINY = (("부추전", "파전"), ("김치전",), ("수제비", "칼국수"), ("감자전",))
BIRTHDAY = "생일|생신"
CHRISTMAS = "크리스마스|성탄"
HALLOWEEN = "할로윈|핼러윈|핼로윈|할러윈"
TEACHERS_DAY = r"스승의\s*날"
# "간식 말고 식사" and "간식은 빼고 식사" ask for no snack.
SNACK = r"간식(?!(?:은|는|을|이|도|류는?)?\s*(?:말고|대신|빼고|빼\s*줘|제외|없이|아니))"
TEACHERS_GIFT = (("쿠키",), ("스콘", "머핀"), ("타르트",), ("강정",), *NO_OVEN)
# Without one of these the day is about a gift for the teacher, not a meal.
TEACHERS_MEAL = (
    r"식사|아침|점심|저녁|(?<!김)밥|대접|한\s*상|상차림|코스|도시락|회식|모임|파티|손님|안주|집밥|끼니|퇴근|한식"
    r"|갈비|불고기|잡채|고기|스테이크|파스타"
)
VALENTINE = "[발밸][렌런]타인"
WHITE_DAY = r"화이트\s*데이"
SWEET_GIFT = (("쿠키",), CAKE, ("타르트",), ("스콘", "머핀"), *(menu for menu in NO_OVEN if "빵" not in menu))

# Ready meals that go before the dishes above them in the table, as endings of product names. From the
# expected ready meals of the situation review (prepared_menu_hints), where a product is on sale.
RIBS = ("바베큐폭립", "바베큐백립", "폭립")
# For a special day: a cut of beef before 함박스테이크, which ends the same.
STEAK = ("큐브스테이크", "살치살스테이크", "스테이크")
BEEF_BULGOGI = ("뚝배기불고기", "소불고기", "한우불고기", "양념불고기", "불고기")
MARINATED_RIBS = ("양념갈비", "양념LA갈비", "LA갈비", "양념돼지갈비", "쪽갈비", *RIBS)
SAUSAGE = ("모듬소시지", "비엔나소시지", "소시지", "프랑크")
SKEWERS = ("모듬꼬치", "닭꼬치", "파꼬치")
READY_BARBECUE = (
    MARINATED_RIBS, SAUSAGE, ("새우소금구이", "양념장어구이"), SKEWERS, ("삼겹살", "통삼겹"), ("구워먹는치즈",),
)
READY_GRILLED_MEAT = (MARINATED_RIBS, ("삼겹살", "통삼겹"), SAUSAGE, SKEWERS, ("구워먹는치즈",))
# DISH_GROUPS for ready meals: what is sold seasoned, to be put on a grill as it is.
READY_GROUPS = {
    "바베큐": READY_BARBECUE, "바비큐": READY_BARBECUE, "고기구이": READY_GRILLED_MEAT,
}
READY_FIRST = {
    # Two kinds of the sweet of the day, then a cookie and a cake.
    "발렌타인데이": (("초콜릿컬렉션",), ("생초콜릿", "초콜릿", "초콜렛"), ("쿠키",), (*CAKE, "타르트")),
    "화이트데이": (("사탕",), ("캔디틴케이스", "캔디"), ("쿠키",), (*CAKE, "타르트")),
    "생일상": (("미역국",), BEEF_BULGOGI, ("갈비찜",), ("잡채",)),
    "부모님 집들이": (BEEF_BULGOGI, ("갈비찜",), ("잡채",), ("전골",)),
    "삼겹살데이": (("삼겹살",), ("통삼겹",), ("통삼겹보쌈",)),
    # The power may be out: food that is mostly sold to be kept at room temperature.
    "태풍 대비": (("죽",), ("약과",), ("호두과자",), ("누룽지",)),
    "크리스마스": (STEAK, ("감바스",)),
    "데이트": (STEAK,),
    "생일 홈베이킹": (CAKE, ("크로플",)),
    "빼빼로데이 홈베이킹": (("초코스틱만들기",), ("가래떡",)),
    "어린이날": (("돈까스",), ("유부초밥",)),
    "어버이날": (("갈비찜",), ("삼계탕",)),
    "가정의 달": (("갈비찜",), RIBS, ("삼계탕",)),
    "수능": (("전복죽",), ("장조림",)),
    "신학기": (("돈까스",), ("핫도그",)),
    "추석": (("송편",),),
    "설날": (("떡국",), ("떡만두국",), ("왕만두",)),
    "연말 모임": (("감바스",), RIBS),
    "집들이": (RIBS, ("밀푀유나베", "밀푀유나베&칼국수")),
    "캠핑": (RIBS, ("삼겹살",), ("모듬꼬치",), ("부대찌개",)),
    "백패킹": (("비빔밥",),),
    "등산": (("김밥",), ("주먹밥",), ("약과",)),
    "자전거 라이딩": (("주먹밥",), ("약과",), ("찰떡",)),
    "귀성길": (("김밥",), ("호두과자",), ("약과",)),
    "피크닉": (("유부초밥",), ("샌드위치",), ("샐러드",)),
    "하산 후 술상": (("파전",), ("두부김치",), ("김치전",), ("초무침",)),
    "주말농장": (("삼겹살",), ("비빔국수",), ("쌈밥",)),
    "제철 해산물": (("새우소금구이",), ("조개찜",), ("해물칼국수",), ("파전",), ("칠리새우",)),
    "무더위": (("냉면",), ("막국수",), ("메밀소바",)),
    "야식": (("떡볶이",), ("닭발",), ("족발", "보쌈")),
    "별 보기": (("호빵", "찐빵"),),
    "계곡 물놀이": (("삼계탕",),),
    "스키장": (("어묵탕",), ("돈까스",)),
    "서핑": (("스테이크",),),
    "복날": (("삼계탕",), ("장어구이", "양념장어", "민물장어"), ("추어탕",), ("갈비탕",)),
    "감기": (("전복죽",), ("야채죽",)),
    "장염 회복": (("야채죽",),),
    "아이 도시락": (("유부초밥",), ("돈까스",)),
    "시험기간": (("핫도그",),),
    "영화 보기": (("핫도그",),),
    "보드게임 모임": (("닭강정", "치킨"), ("떡볶이",), ("핫도그",), ("붕어빵",)),
    "경기 응원": (("닭강정", "치킨"),),
    "독서모임": (("마들렌",),),
    "겨울 간식": (("붕어빵",), ("호빵", "찐빵"), ("어묵탕",)),
    "저염식": (("샐러드",),),
    "가족모임": (("동태전",),),
}

# Kinds of an occasion that want other ready meals: (label, what the user says, menus). They are read from
# the user's own words, so 요리모드 and the name of the situation stay as they are.
READY_SAID = (
    ("캠핑", "글램핑", (STEAK, PASTA, ("감바스",), RIBS)),
    ("캠핑", r"차박|원\s*팬", (("볶음밥",), ("부대찌개",), ("떡볶이",), ("삼겹살",))),
    ("피크닉", r"바다|바닷가|해수욕|해변", (("핫도그",), ("유부초밥",), ("샌드위치",), ("치킨", "닭강정"))),
    ("집들이", r"자취|원룸|가성비|간편", (("떡볶이",), ("어묵탕",), ("닭강정", "치킨"), ("피자",))),
    ("손님맞이", r"안주|술|맥주|소주|와인|막걸리", (("어묵탕",), ("모듬꼬치",), ("두부김치",), ("감자튀김",))),
    ("데이트", "프로포즈|프러포즈", (STEAK, PASTA, ("랍스터볶음밥",), ("샐러드",))),
    ("보드게임 모임", r"한입|손에|안\s*묻", (("꼬마김밥",), ("모듬꼬치",), ("핫도그",), ("붕어빵",))),
    ("연말 모임", r"(?s:^(?!.*날(?:생선|음식|것|회)).*)(?:안주|해넘이|카운트다운)", (("감바스",), RIBS, ("과메기초무침",))),
    ("콘서트", "야식|열대야", (("떡볶이",), ("닭발",), ("족발", "보쌈"), ("치킨",))),
)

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
        (("미역국",), CAKE, ("스테이크",), PASTA, ("샐러드",)),
    ),
    Situation(
        "생일", BIRTHDAY,
        (("미역국",), CAKE, ("불고기",), PASTA, ("잡채",), ("샐러드",)),
    ),
    Situation(
        "크리스마스 홈베이킹", both(CHRISTMAS, BAKING),
        (("쿠키",), CAKE, ("머핀", "스콘"), ("타르트",), *NO_OVEN),
    ),
    Situation(
        "크리스마스", CHRISTMAS, (("스테이크",), PASTA, ("리조또", "감바스"), ("샐러드",))
    ),
    Situation(
        "할로윈 홈베이킹", both(HALLOWEEN, rf"{BAKING}|디저트"),
        (("쿠키",), CAKE, ("푸딩",), ("머핀",), *NO_OVEN),
    ),
    Situation(
        "할로윈", HALLOWEEN,
        (("단호박에그슬럿", "에그슬럿"), PASTA, ("피자", "치킨"), ("단호박스프", "단호박죽")),
    ),
    Situation(
        "스승의 날 홈베이킹", both(TEACHERS_DAY, rf"{BAKING}|선물|{SNACK}"),
        TEACHERS_GIFT,
    ),
    Situation(
        "스승의 날 식사", both(TEACHERS_DAY, TEACHERS_MEAL), (("불고기",), ("잡채",), ("샐러드",)),
    ),
    Situation("스승의 날", TEACHERS_DAY, TEACHERS_GIFT, sweets=True),
    # The same day as 빼빼로데이. 떡볶이 is made of 가래떡, which has no recipe of its own yet.
    Situation(
        "가래떡데이", r"가래떡\s*데이", (("가래떡", "가래떡구이"), ("떡볶이",), ("떡꼬치",), ("떡국",)),
    ),
    Situation(
        "빼빼로데이 홈베이킹", r"빼빼로\s*데이", (("빼빼로",), ("쿠키",), ("강정",), ("푸딩",), *NO_OVEN),
    ),
    Situation(
        "어린이날", r"어린이\s*날",
        (("돈까스",), ("꼬마김밥", "유부초밥"), ("함박스테이크",), ("떡갈비",), ("오므라이스",)),
    ),
    Situation(
        "돌·백일상",
        r"돌잔치|돌상|첫\s*돌|(?:아기|아이(?!돌)|조카|아들|딸)\s*돌(?!보|아|봐|려|이켜)|백일\s*(?:상|잔치)|아기\s*(?:100일|백일)",
        (("미역국",), ("잡채",), ("불고기",), PANCAKE, ("갈비찜",)),
    ),
    Situation(
        "어버이날", not_baking(r"어버이\s*날"),
        (("갈비찜",), ("잡채",), ("전복죽", "삼계탕"), ("불고기",)),
    ),
    Situation(
        "가정의 달", not_baking(r"가정의\s*달"),
        (("갈비찜",), ("불고기",), ("잡채",), ("장어구이", "전복구이")),
    ),
    Situation("발렌타인데이", sweet_day(VALENTINE), (("초콜릿",), *SWEET_GIFT), sweets=True),
    Situation("화이트데이", sweet_day(WHITE_DAY), (("수제사탕", "사탕"), *SWEET_GIFT), sweets=True),
    # Exam food comes before "도시락" and "합격", which are said of the same day.
    Situation(
        "수능", not_baking(r"수능(?![^.!?]{0,6}?(?:끝|마치|마친|봤))|수험생"),
        (("소고기죽",), ("계란말이", "달걀말이"), ("볶음밥",), ("된장국",)),
    ),
    Situation(
        "신학기", not_baking(r"신학기|새\s*학기|개학"),
        (("주먹밥",), ("샌드위치",), ("떡갈비",), ("볶음밥",)),
    ),
    Situation(
        "동지", r"(?<![가-힣])동지(?=\s|팥|에|날|라|니|인|[,.!?]|$)",
        (("팥죽",), ("팥칼국수",), ("호박죽",), ("칼국수",)),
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
    # 송편 comes first, also as the 기획전 dish. 나물 is the first spare when it does not fit.
    Situation(
        "추석", r"추석|한가위",
        (("송편",), ("잡채",), ("갈비찜",), PANCAKE, ("나물",), ("탕국",), ("산적", "육전"), ("불고기",)),
    ),
    Situation(
        "설날", r"설날|구정|새해|설\s*(?:명절|연휴|음식|상차림)",
        (("떡국", "만둣국"), ("갈비찜",), PANCAKE, ("잡채",)),
    ),
    Situation(
        "연말 모임", r"연말(?!\s*정산)|송년|망년|카운트다운|해넘이",
        (("스테이크",), ("밀푀유나베", "전골"), ("카나페",), ("샐러드",), PASTA),
    ),
    Situation("명절", r"명절|차례상", (("갈비찜",), ("잡채",), PANCAKE, ("나물",))),
    Situation(
        "부모님 집들이", both("집들이", PARENTS),
        (("불고기",), ("잡채",), ("전골", "갈비찜"), PANCAKE),
    ),
    Situation(
        "집들이", "집들이",
        (("스테이크",), PASTA, ("샐러드",), ("밀푀유나베", "월남쌈")),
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
    Situation(
        "등산", r"등산|산행|하이킹|트레킹",
        PICNIC,
    ),
    Situation(
        "골프", r"골프|라운딩",
        PICNIC,
    ),
    # Before "밤샘", which here means a night at the water.
    Situation(
        "낚시", r"낚시|출조",
        (("어묵탕",), ("스프", "수프"), ("주먹밥",), ("김밥",)),
    ),
    Situation(
        "별 보기", r"(?<![가-힣])별\s*(?:을\s*)?(?:보|볼|봐|구경|관측)|은하수|별자리",
        (("어묵탕",), ("스프", "수프"), ("주먹밥",), ("샌드위치",)),
    ),
    Situation(
        "주말농장", r"주말\s*농장|텃밭|농촌\s*체험|농활",
        (("삼겹살", "삼겹살구이"), ("목살구이",), ("비빔국수",), ("겉절이",)),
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
        "장염 회복", r"장염|배탈|설사",
        (("소고기죽",), ("닭죽", "죽"), ("계란찜", "달걀찜"), ("콩나물국",)),
    ),
    Situation(
        "바디프로필", r"[바보]디\s*프로필|(?<![가-힣])바프(?![가-힣])",
        (("닭가슴살샐러드",), ("닭가슴살구이", "닭가슴살스테이크"), ("두부샐러드",), ("연어샐러드",)),
    ),
    Situation(
        "치팅데이", r"치팅",
        (("떡볶이",), ("치킨",), ("피자",), ("비빔국수",)),
    ),
    Situation(
        "아이 도시락",
        r"(?s)(?!.*(?:피크닉|소풍|나들이|한강))(?:(?=.*(?<![가-힣])(?:애|아이|아들|딸|유치원))(?=.*도시락)|.*캐릭터\s*도시락)",
        (("주먹밥",), ("유부초밥", "꼬마김밥"), ("볶음밥",), ("떡갈비",)),
    ),
    Situation(
        "밀프렙", r"밀프렙|(?:일주일|한\s*주|며칠|사흘)\s*(?:치|분)",
        (("소고기장조림", "장조림"), ("볶음밥",), ("닭가슴살구이",), ("멸치볶음",)),
    ),
    Situation(
        "밑반찬", r"밑반찬|반찬\s*(?:만들|세트|거리|몇|추천)",
        (("소고기장조림", "장조림"), ("멸치볶음",), ("감자조림",), ("두부조림",)),
    ),
    Situation(
        "냉장고 파먹기", r"냉장고\s*(?:를\s*)?(?:파먹|털|비우|비울|정리)|냉장고에[^.!?]{0,20}?남|냉파(?![가-힣])|남은\s*(?:식)?재료",
        (("볶음밥",), ("계란말이", "달걀말이"), ("된장찌개",), ("비빔밥",)),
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
        "벚꽃놀이", r"벚꽃|꽃\s*(?:놀이|구경)",
        (("유부초밥",), ("샌드위치",), ("김밥",), ("샐러드",)),
    ),
    Situation(
        "단풍놀이", r"단풍",
        PICNIC,
    ),
    Situation(
        "피크닉", r"피크닉|소풍|나들이|한강|서울\s*숲|도시락|(?<![가-힣])바다(?:에|로)?\s*(?:가|갈|간|보러|놀러)|해수욕|해변|수목원|식물원",
        (("김밥",), ("샌드위치",), ("주먹밥", "유부초밥"), ("샐러드",)),
    ),
    Situation("브런치", "브런치", (("샌드위치",), ("샐러드",), ("스프", "수프"), ("오믈렛", "토스트"))),
    Situation(
        "로즈데이", r"로즈\s*데이", (PASTA, ("스테이크",), ("리조또",), ("샐러드",)),
    ),
    # "100일" is an anniversary, "100일 동안" is not.
    Situation(
        "데이트", rf"(?<!업)데이트|{VALENTINE}|{WHITE_DAY}|기념일|프로포즈|프러포즈|(?<!\d)[1-9]00일(?!\s*(?:동안|치|간|된|분))",
        (("스테이크",), PASTA, ("리조또",), ("샐러드",)),
    ),
    Situation(
        "영화 보기", r"영화[^.!?]{0,8}?(?:보면서|보려|몰아|정주행|볼\s|보기|틀)|무비|시네마",
        (("팝콘",), ("감자튀김", "핫도그"), ("피자",), ("떡볶이", "치킨")),
    ),
    Situation(
        "보드게임 모임", r"보드\s*게임", (("꼬마김밥", "김밥"), ("주먹밥",), ("꼬치",), ("카나페",)),
    ),
    Situation(
        "경기 응원", r"월드컵|올림픽|(?:경기(?!도)|축구|야구|농구|배구|대표팀)[^.!?]{0,12}?(?:응원|보면서|보며|볼\s|보는|중계)",
        (("치킨",), ("떡볶이",), ("피자",), ("감자튀김",)),
    ),
    Situation(
        "독서모임", not_baking(r"독서\s*(?:모임|토론|클럽)|북\s*클럽|책\s*(?:읽는\s*)?모임"),
        (("쿠키",), ("스콘",), ("샌드위치",), ("카나페",)),
    ),
    Situation(
        "애프터눈 티", not_baking(r"애프터눈|(?<![가-힣])티\s*(?:타임|파티|세트)|다과"),
        (("스콘",), ("샌드위치",), ("쿠키",), ("타르트",)),
    ),
    Situation(
        "브라이덜 샤워", not_baking("브라이덜"),
        (("카나페",), ("샌드위치",), ("샐러드",), ("꼬치",)),
    ),
    Situation(
        "베이비 샤워", not_baking(r"베이비\s*샤워"),
        (("샌드위치",), ("닭가슴살샐러드",), ("단호박스프", "단호박죽"), PASTA),
    ),
    Situation(
        "합격 축하", not_baking(r"(?<!불)합격(?!\s*(?:기원|하길|하게|하라))|승진|취업\s*(?:축하|했|성공|턱)"),
        (("스테이크",), ("갈비찜",), PASTA, ("샐러드",)),
    ),
    Situation(
        "퇴사 기념", not_baking("퇴사|퇴직"),
        (("마라샹궈",), ("스테이크",), ("치킨",), ("떡볶이",)),
    ),
    Situation(
        "이사", r"(?<![가-힣])이사(?:한|하|했|온|왔|갔|를|날|\s*(?:후|끝|첫|가[는서면]|간|갔|온|왔|와서|오[는면]|짐|기념)|$)",
        (("김치찌개",), ("짜장면",), ("계란말이", "달걀말이"), ("볶음밥",)),
    ),
    # Nobody bakes 붕어빵 at home without the mould, so only ready meals have it.
    Situation(
        "겨울 간식", r"겨울\s*간식|붕어빵|호빵|군고구마",
        (("어묵탕",), ("호떡",), ("고구마맛탕",), ("팥죽",)),
    ),
    Situation(
        "제철 해산물", r"제철\s*(?:해산물|수산물|생선)|전어|(?<![가-힣])대하(?=\s*(?:구이|철|축제|를|랑|$))",
        (("새우구이",), ("바지락찜", "조개찜"), ("꽃게탕",), ("해물칼국수", "해물파전")),
    ),
    # Heat is often said along with a place or a day, which tells more.
    Situation(
        "무더위", r"더위|폭염|찜통|(?:날씨?[이가]?|너무|벌써)\s*(?:더[워운]|덥)",
        (("냉면",), ("콩국수",), ("비빔국수",), ("오이냉국", "냉국")),
    ),
    # The food only suits these. No product data proves it low in salt or sugar, so nothing claims that.
    Situation(
        "혈당 관리", r"혈당|당뇨",
        (("두부샐러드",), ("닭가슴살샐러드",), ("버섯볶음",), ("나물",)),
    ),
    Situation(
        "저염식", r"저염|고혈압|싱겁게",
        (("두부구이",), ("생선찜",), ("버섯볶음",), ("나물",)),
    ),
    # "새벽에 출근하면서 먹을 아침" is breakfast.
    Situation(
        "야식", r"(?s)야식|열대야|한밤중|^(?!.*(?:아침|출근|일찍)).*새벽(?!\s*배송)",
        (("떡볶이",), ("치킨", "닭강정"), ("김치전", "파전"), ("볶음밥",)),
    ),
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
    Situation("홈파티", "파티", (("스테이크",), PASTA, ("피자", "치킨"), ("샐러드",))),
    Situation("홈베이킹", BAKING, (("쿠키",), CAKE, ("머핀", "스콘"), ("타르트",), *NO_OVEN)),
    Situation("해장", "해장국", HANGOVER),
    Situation("일상 식사", r"아침|점심|저녁|퇴근(?:하고|하면|해서|길|\s*후)|혼밥|집밥|끼니|일상\s*식사"),
)
# Said about almost any occasion, so a more exact word in the same sentence is kept instead.
GENERIC = frozenset({"일상 식사", "홈파티", "손님맞이", "술안주"})
# Days said by their date.
DAYS = {
    (1, 1): "새해", (2, 14): "발렌타인데이", (3, 3): "삼겹살데이", (3, 14): "화이트데이", (4, 14): "블랙데이",
    (5, 5): "어린이날", (5, 8): "어버이날", (5, 14): "로즈데이",
    (5, 15): "스승의 날", (10, 31): "할로윈", (11, 11): "빼빼로데이", (12, 22): "동지", (12, 24): "크리스마스",
    (12, 25): "크리스마스", (12, 31): "연말",
}
# Days that move every year, in Korean time. Add the next years before 2030 ends.
MOVING_DAYS = {
    date(year, month, day): name
    for name, days in {
        "설날": ((2027, 2, 7), (2028, 1, 27), (2029, 2, 13), (2030, 2, 3)),
        "정월대보름": ((2027, 2, 21), (2028, 2, 10), (2029, 2, 27), (2030, 2, 17)),
        "복날": (
            (2027, 7, 20), (2027, 7, 30), (2027, 8, 9), (2028, 7, 14), (2028, 7, 24), (2028, 8, 13),
            (2029, 7, 19), (2029, 7, 29), (2029, 8, 8), (2030, 7, 14), (2030, 7, 24), (2030, 8, 13),
        ),
        "추석": ((2027, 9, 15), (2028, 10, 3), (2029, 9, 22), (2030, 9, 12)),
        "동지": ((2028, 12, 21), (2029, 12, 21)),
    }.items()
    for year, month, day in days
}
# Days for sweets that still get the one 기획전 card. The other days for baking get none.
CAMPAIGN_SWEETS = frozenset({"발렌타인데이", "화이트데이"})
# What the 기획전 calls a day with two names: 떡볶이 goes with a meal, 빼빼로 does not.
CAMPAIGN_NAMES = {"빼빼로데이": "가래떡데이"}
CAMPAIGN_DAYS = 14  # A promotion starts this many days before its day.
# Meals at home that can also be a holiday meal. Food for a camp, a lunch box or an upset stomach cannot,
# and a day the user names is already what all the cards are about.
CAMPAIGN_FITS = frozenset({
    "생일상", "생일", "가정의 달", "부모님 집들이", "집들이", "이사", "귀국", "합격 축하", "퇴사 기념",
    "가족모임", "손님맞이", "홈파티", "일상 식사",
})
SAID_DATE = re.compile(r"(?<!\d)(\d{1,2})(?:월\s*(?:(\d{1,2})\s*일|마지막\s*날)|/(\d{1,2})(?![\d/]|\s*(?:인분|명|컵|큰술)))")
# We have no food for pets, and a person's birthday cake is not safe for them.
PET = re.compile(
    r"(?:강아지|반려견|반려묘|고양이|댕댕이|멍멍이|반려동물)(?:들)?(?:의|가|이|한테|에게|도|용)?\s*"
    r"(?:생일|생신|파티|케이크|케익|간식|밥|먹|줄|주려)"
)


SITUATION_LABELS = ", ".join(row.label for row in SITUATIONS)


def _occasion(day: date) -> str | None:
    return MOVING_DAYS.get(day) or DAYS.get((day.month, day.day))


def campaign_near(day: date) -> tuple[str, date] | None:
    """The next occasion for the 기획전 card. Days for baking are left out, except CAMPAIGN_SWEETS."""
    for ahead in range(CAMPAIGN_DAYS + 1):
        name = _occasion(on := day + timedelta(days=ahead))
        name = CAMPAIGN_NAMES.get(name, name)
        found = _first(name) if name else None
        if found and (name in CAMPAIGN_SWEETS or not found.baking):
            return name, on
    return None


def find_situation(text: str | None, today: date | None = None) -> Situation | None:
    """`today` tells which year a said date is in, for the days that move."""
    text = text or ""
    if PET.search(text):
        return None
    found = _first(text)
    vague = found is None or found.label in GENERIC or found.label == "홈베이킹"
    if vague and (day := said_day(text, today)):  # "12월 25일에 쿠키" is baking for Christmas.
        return _first(f"{day} {text}")
    return found


def _first(text):
    return next((row for row in SITUATIONS if re.search(row.pattern, text)), None)


def said_day(text: str, today: date | None = None) -> str | None:
    for match in SAID_DATE.finditer(text):
        month = int(match[1])
        last = 31 if month in (10, 12) else 0
        number = int(match[2] or match[3] or last)
        if day := DAYS.get((month, number)):
            return day
        if today and (moving := min(
            (day for day in MOVING_DAYS if day >= today and (day.month, day.day) == (month, number)
             and day < today + timedelta(days=365)),
            default=None,
        )):
            return MOVING_DAYS[moving]
    return None


def choose_situation(text: str, model: str | None, today: date | None = None) -> str | None:
    """The model reads context better, but the table knows the exact kinds of an occasion."""
    if PET.search(text):
        return None
    ruled, read = find_situation(text, today), find_situation(model)
    if ruled and (
        not model
        or read and read != ruled and read.label in ruled.label
        or ruled.label not in GENERIC and (read is None or read.label in GENERIC)
    ):
        return ruled.label
    return model
