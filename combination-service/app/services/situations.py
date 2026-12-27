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
    "주먹밥": "밥|쌀",
    "볶음밥": "밥|쌀",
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
BIRTHDAY = "생일|생신"
CHRISTMAS = "크리스마스|성탄"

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
    Situation("명절", r"명절|차례상", (("갈비찜",), ("잡채",), PANCAKE, ("나물",))),
    Situation(
        "부모님 집들이", both("집들이", PARENTS),
        (("불고기",), ("잡채",), ("전골", "갈비찜"), PANCAKE),
    ),
    Situation(
        "집들이", "집들이",
        (("스테이크",), ("파스타",), ("샐러드",), ("밀푀유나베", "월남쌈")),
    ),
    Situation(
        "캠핑 국물 요리", both("캠핑|차박|글램핑", "국물|찌개|전골"),
        (("부대찌개",), ("김치찌개",), ("전골",), ("된장찌개",)),
    ),
    Situation(
        "캠핑", "캠핑|차박|글램핑",
        (("삼겹살", "삼겹살구이", "목살구이"), ("꼬치",), ("새우구이",), ("버섯구이",)),
    ),
    Situation(
        "피크닉", r"피크닉|소풍|나들이|한강|도시락",
        (("김밥",), ("샌드위치",), ("주먹밥", "유부초밥"), ("샐러드",)),
    ),
    Situation("브런치", "브런치", (("샌드위치",), ("샐러드",), ("스프", "수프"), ("오믈렛", "토스트"))),
    Situation(
        "데이트", r"(?<!업)데이트|기념일|프로포즈",
        (("스테이크",), ("파스타",), ("리조또",), ("샐러드",)),
    ),
    Situation("야식", "야식", (("떡볶이",), ("치킨", "닭강정"), ("김치전", "파전"), ("볶음밥",))),
    Situation(
        "가족모임", r"가족\s*모임|환갑|칠순",
        (("불고기",), ("잡채",), ("전골", "갈비찜"), PANCAKE),
    ),
    Situation(
        "손님맞이", r"손님", (("불고기",), ("잡채",), ("스테이크",), ("샐러드",)),
    ),
    Situation("홈파티", "파티", (("스테이크",), ("파스타",), ("피자", "치킨"), ("샐러드",))),
    Situation("홈베이킹", BAKING, (("쿠키",), CAKE, ("머핀", "스콘"), ("타르트",), *NO_OVEN)),
    Situation("해장", "해장국", HANGOVER),
    Situation("일상 식사", r"아침|점심|저녁|혼밥|집밥|끼니|일상\s*식사"),
)
# Said about almost any occasion, so a more exact word in the same sentence is kept instead.
GENERIC = frozenset({"일상 식사", "홈파티", "손님맞이"})


SITUATION_LABELS = ", ".join(row.label for row in SITUATIONS)


def find_situation(text: str | None) -> Situation | None:
    return next((row for row in SITUATIONS if re.search(row.pattern, text or "")), None)


def choose_situation(text: str, model: str | None) -> str | None:
    """The model reads context better, but the table knows the exact kinds of an occasion."""
    ruled, read = find_situation(text), find_situation(model)
    if ruled and (
        not model
        or read and read != ruled and read.label in ruled.label
        or ruled.label not in GENERIC and (read is None or read.label in GENERIC)
    ):
        return ruled.label
    return model
