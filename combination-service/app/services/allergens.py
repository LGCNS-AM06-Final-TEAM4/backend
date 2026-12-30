"""What a user's allergy or exclusion covers, and which allergens a food name gives away.

Recipe generation and item editing share these rules, so both judge a condition the same way.
"""

import re
import unicodedata
from collections.abc import Iterable, Mapping, Sequence
from functools import lru_cache
from typing import Any, Literal

WarningCode = Literal["ALLERGY", "CANNOT_EAT"]

# Aligns with preference-service OnboardingCatalog.java (ADR-0001-2026-12-18-FINAL)
# plus common Korean synonyms extracted by shopping_extract.py.
# 들깨 is intentionally not mapped to SESAME (kept as direct text matching only).
ALLERGEN_TERM_TO_CODES: dict[str, tuple[str, ...]] = {
    "달걀": ("EGG",),
    "계란": ("EGG",),
    "난류": ("EGG",),
    "알류": ("EGG",),
    "우유": ("MILK",),
    "유제품": ("MILK",),
    "치즈": ("MILK",),
    "버터": ("MILK",),
    "밀": ("WHEAT",),
    "밀가루": ("WHEAT",),
    "소맥": ("WHEAT",),
    "메밀": ("BUCKWHEAT",),
    "대두": ("SOY", "SOYBEAN"),
    "콩": ("SOY", "SOYBEAN"),
    "두부": ("SOY", "SOYBEAN"),
    "두유": ("SOY", "SOYBEAN"),
    "땅콩": ("PEANUT",),
    "호두": ("WALNUT",),
    "잣": ("PINE_NUT",),
    "새우": ("SHRIMP",),
    "게": ("CRAB",),
    "갑각류": ("SHRIMP", "CRAB"),
    "고등어": ("MACKEREL",),
    "복숭아": ("PEACH",),
    "토마토": ("TOMATO",),
    "참깨": ("SESAME",),
    "아몬드": ("ALMOND",),
    "캐슈너트": ("CASHEW",),
    "캐슈넛": ("CASHEW",),
    "피스타치오": ("PISTACHIO",),
    "헤이즐넛": ("HAZELNUT",),
    "마카다미아": ("MACADAMIA",),
    "견과류": ("NUTS", "PEANUT", "WALNUT", "PINE_NUT", "ALMOND", "CASHEW"),
    "닭고기": ("CHICKEN",),
    "닭": ("CHICKEN",),
    "돼지고기": ("PORK",),
    "돼지": ("PORK",),
    "쇠고기": ("BEEF",),
    "소고기": ("BEEF",),
    "오징어": ("SQUID",),
    "조개류전체": ("SHELLFISH", "OYSTER", "ABALONE", "MUSSEL"),
    "조개류": ("SHELLFISH", "OYSTER", "ABALONE", "MUSSEL"),
    "조개": ("SHELLFISH", "OYSTER", "ABALONE", "MUSSEL"),
    "패류": ("SHELLFISH", "OYSTER", "ABALONE", "MUSSEL"),
    "굴": ("SHELLFISH", "OYSTER"),
    "전복": ("SHELLFISH", "ABALONE"),
    "홍합": ("SHELLFISH", "MUSSEL"),
    "아황산류": ("SULFITE",),
    "아황산": ("SULFITE",),
    "아황산염": ("SULFITE",),
    "egg": ("EGG",),
    "eggs": ("EGG",),
    "milk": ("MILK",),
    "wheat": ("WHEAT",),
    "buckwheat": ("BUCKWHEAT",),
    "soy": ("SOY", "SOYBEAN"),
    "soybean": ("SOY", "SOYBEAN"),
    "peanut": ("PEANUT",),
    "peanuts": ("PEANUT",),
    "walnut": ("WALNUT",),
    "pine_nut": ("PINE_NUT",),
    "pinenut": ("PINE_NUT",),
    "shrimp": ("SHRIMP",),
    "crab": ("CRAB",),
    "mackerel": ("MACKEREL",),
    "peach": ("PEACH",),
    "tomato": ("TOMATO",),
    "sesame": ("SESAME",),
    "almond": ("ALMOND",),
    "cashew": ("CASHEW",),
    "chicken": ("CHICKEN",),
    "pork": ("PORK",),
    "beef": ("BEEF",),
    "squid": ("SQUID",),
    "shellfish": ("SHELLFISH", "OYSTER", "ABALONE", "MUSSEL"),
    "oyster": ("SHELLFISH", "OYSTER"),
    "abalone": ("SHELLFISH", "ABALONE"),
    "mussel": ("SHELLFISH", "MUSSEL"),
    "sulfite": ("SULFITE",),
    "sulfites": ("SULFITE",),
}

# Words for a whole kind of food. Only user wording is read this way: "해산물" on an ingredient
# does not say which allergen is in it.
SEAFOOD = ("FISH", "CRUSTACEAN", "MOLLUSC", "OTHER_SEAFOOD")
MEAT = ("PORK", "BEEF", "CHICKEN", "OTHER_MEAT")
GROUP_TERM_TO_CODES: dict[str, tuple[str, ...]] = {
    "견과": ALLERGEN_TERM_TO_CODES["견과류"],
    "생선": ("FISH",),
    "생선류": ("FISH",),
    "어류": ("FISH",),
    "해산물": SEAFOOD,
    "해물": SEAFOOD,
    "수산물": SEAFOOD,
    "어패류": SEAFOOD,
    "글루텐": ("WHEAT", "BARLEY"),
    "고기": MEAT,
    "육류": MEAT,
    # Product decision (goldenset S061): no honey, anchovy stock or fish sauce for vegans.
    "비건": (*MEAT, *SEAFOOD, "EGG", "MILK", "HONEY"),
    "채식": (*MEAT, *SEAFOOD),
    # shopping_extract stores "매운 거" as "매운 음식"; the model may keep other wordings.
    **dict.fromkeys(("매운음식", "매운요리", "매운메뉴", "매운맛", "매운것", "매운거", "매운",
                     "매콤한음식", "매콤한요리", "매콤한것", "매콤한맛"), ("SPICY",)),
}
# Ways of eating, not foods. Names that have these words ("비건 빵") are the ones to keep.
DIET_WORDS = frozenset({"글루텐", "비건", "채식"})
# Product decision (goldenset S061-B): someone who does not eat fish gets no shrimp or shellfish
# either. A fish allergy stays a fish allergy.
EXCLUDED_AS = {"생선": "해산물", "생선류": "해산물"}

# Foods an exclusion covers although their names do not have its word.
COVERED_FOODS = {
    "젓갈": ("새우젓", "명란", "창난", "오징어젓", "낙지젓", "어리굴젓"),
    "햄": ("스팸", "리챔", "런천미트"),
    "초콜릿": ("초코", "코코아"),
    "초콜렛": ("초콜릿", "초코", "코코아"),
    "멸치육수": ("멸치", "다시팩"),
}


def with_covered_foods(excludes) -> set[str]:
    return {compact(term) for term in excludes}.union(*(COVERED_FOODS.get(compact(term), ()) for term in excludes))


# Catalog may label a product with only the group ("CRUSTACEAN") or only a member ("SHRIMP").
ALLERGEN_GROUPS: dict[str, frozenset[str]] = {
    "CRUSTACEAN": frozenset({"SHRIMP", "CRAB"}),
    "MOLLUSC": frozenset({"SQUID", "SHELLFISH", "OYSTER", "ABALONE", "MUSSEL"}),
    "FISH": frozenset({"MACKEREL", "OTHER_FISH"}),
    "NUTS": frozenset(
        {"ALMOND", "WALNUT", "CASHEW", "PISTACHIO", "HAZELNUT", "MACADAMIA", "PINE_NUT"}
    ),
    "MILK": frozenset({
        "GOAT_MILK", "GOAT_MILK_POWDER", "SHEEP_MILK", "SKIM_MILK_POWDER", "RAW_MILK_UNSPECIFIED",
    }),
    "SOY": frozenset({"SOY_MILK"}),
}


def with_allergen_groups(codes: set[str]) -> set[str]:
    """A group adds its members and a member adds its group, but never the other members."""
    return codes.union(
        *(members for group, members in ALLERGEN_GROUPS.items() if group in codes),
        {group for group, members in ALLERGEN_GROUPS.items() if members & codes},
    )


# Factories that also handle meat or fish print them on flour, nuts and konjac. That matters to an
# allergy, but it does not make those foods meat: for an exclusion only the name counts.
NAME_ONLY_EXCLUSIONS = frozenset(with_allergen_groups({*MEAT, *SEAFOOD}))


def normalize_allergy_codes(terms) -> set[str]:
    codes: set[str] = set()
    for raw in terms:
        if not isinstance(raw, str):
            continue
        cleaned = raw.strip()
        if not cleaned:
            continue
        key = compact(cleaned).casefold()
        mapped = ALLERGEN_TERM_TO_CODES.get(key) or GROUP_TERM_TO_CODES.get(key)
        if mapped:
            codes.update(mapped)
        elif cleaned.isascii():
            codes.add(cleaned.upper())
    return with_allergen_groups(codes)


def label_codes(excludes, allergens) -> set[str]:
    """Codes that rule out a product by its label alone: every allergy, and gluten for "글루텐 프리"."""
    gluten = {"글루텐"} & {compact(term) for term in excludes if isinstance(term, str)}
    return normalize_allergy_codes([*allergens, *gluten])


# What Korean labels must declare. Sesame, almonds and any fish but mackerel need not be.
DECLARED_CODES = frozenset({
    "EGG", "MILK", "BUCKWHEAT", "PEANUT", "SOY", "SOYBEAN", "WHEAT", "PINE_NUT", "WALNUT", "CRAB",
    "SHRIMP", "SQUID", "MACKEREL", "SHELLFISH", "OYSTER", "ABALONE", "MUSSEL", "PEACH", "TOMATO",
    "CHICKEN", "PORK", "BEEF", "SULFITE",
})


def labels_tell(term) -> bool:
    """Whether a label that does not name this food means that it is not in the product."""
    key = compact(term).casefold()
    codes = ALLERGEN_TERM_TO_CODES.get(key) or GROUP_TERM_TO_CODES.get(key) or (key.upper(),)
    return DECLARED_CODES.issuperset(codes)


def exclusion_codes(terms) -> set[str]:
    """Codes for foods the user does not eat, which can be wider than the same word as an allergy."""
    return normalize_allergy_codes(
        EXCLUDED_AS.get(compact(term), term) for term in terms if isinstance(term, str)
    )


# Shared by unrelated foods ("생크림" and "아이스크림"): only an exact match excludes them.
GENERIC_WORDS = frozenset({"고기", "크림", "가루", "소스"})
# "파" means scallion, never onion. Other one-letter names match the end of a name ("무", "김").
ONE_LETTER_EXCEPTIONS = {
    "파": ("양파",), "배": ("담배",), "밀": ("메밀", "오트밀"), "게": ("멍게", "성게"),
}
# Search words attached to unrelated ingredients, e.g. "해물" to shrimp, salmon and seaweed. They
# exclude a food the user named but prove no allergen.
BROAD_WORDS = frozenset({"고기", "육류", "수산물", "해물", "해산물"})
# Only mackerel must be declared by law, so nearly all fish is sold without a fish label. These words
# are safe to look for in product names too.
FISH_WORDS = (
    "연어", "참치", "다랑어", "가쓰오", "멸치", "액젓", "까나리", "디포리", "어간장", "쯔유", "다시팩",
    "명태", "동태", "황태", "북어", "먹태", "코다리", "노가리", "명란", "창난", "날치", "갈치", "삼치",
    "꽁치", "과메기", "청어", "정어리", "앤초비", "안초비", "엔초비", "장어", "추어탕", "가자미", "광어",
    "우럭", "아귀", "홍어", "민어", "병어", "굴비", "임연수", "열빙어", "쥐포", "어포", "명엽채",
    "생선", "피쉬", "어묵", "오뎅", "게맛살", "크래미", "해물", "젓갈", "김치", "묵은지", "깍두기",
)
# Names that hide an allergen: neither the word a user would say nor a reliable product label.
NAME_ALLERGENS = {
    "SOY": (
        "간장", "된장", "청국장", "고추장", "쌈장", "춘장", "콩", "백태", "서리태", "낫토", "두반장",
        "쯔유", "유부", "데리야키", "돈가스소스", "돈까스소스", "돈카츠소스", "굴소스",
    ),
    "SESAME": ("참기름", "깨", "흑임자"),
    # Shops sell 냉면 noodles made of wheat, most with buckwheat too.
    "BUCKWHEAT": ("냉면",),
    # Only the word "비건" asks for it. "꿀고구마" and "꿀밤" are sweet, not made with honey.
    "HONEY": ("꿀", "벌꿀", "아카시아꿀", "야생화꿀", "마누카꿀", "허니"),
    "WHEAT": (
        "냉면", "간장", "고추장", "쌈장", "춘장", "쯔유", "파스타", "스파게티", "국수", "소면", "중면",
        "우동", "라면", "만두", "수제비", "빵", "바게트", "또띠아", "부침가루", "튀김가루", "어묵",
        "카스텔라", "크래커", "케이크", "박력분", "강력분", "중력분", "전립분", "푸실리",
        "데리야키", "돈가스소스", "돈까스소스", "돈카츠소스", "굴소스", "토스트", "핫도그",
    ),
    # Gluten without wheat. Only the word "글루텐" asks for it.
    "BARLEY": ("보리", "호밀", "맥아", "엿기름", "식혜", "미숫가루"),
    "EGG": (
        "마요네즈", "메추리알", "카스텔라", "머랭", "케이크", "에그", "난백", "유정란", "등급란", "특란", "대란",
        "구운란", "반숙란", "훈제란", "요리란",
    ),
    "MILK": (
        "요거트", "요구르트", "크림", "카스텔라", "초콜릿", "케이크", "페스토", "식빵", "연유", "분유", "라떼", "카페라테",
        "모짜렐라", "모차렐라", "체다", "리코타", "부라타", "까망베르", "카망베르", "파마산", "파르메산", "그라나파다노",
        "고르곤졸라", "그뤼에르",
    ),
    "PEANUT": ("피넛",),
    # Only "매운 음식" asks for it. Someone who cannot eat spicy food gets no chili at all, however little.
    "SPICY": (
        "고추", "고춧가루", "청양", "매운", "매콤", "얼큰", "김치", "깍두기", "묵은지", "겉절이", "쌈장", "두반장",
        "마라", "칠리", "핫소스", "핫윙", "스리라차", "타바스코", "할라피뇨", "페페론치노", "페퍼론치노", "카옌",
        "불닭", "떡볶이", "라면", "짬뽕", "육개장", "닭볶음탕", "닭갈비", "제육", "비빔면", "비빔냉면", "쫄면",
        "순두부찌개", "부대찌개",
    ),
    "PORK": ("베이컨", "소시지", "햄", "살라미", "프로슈토", "삼겹", "족발", "순대", "스팸", "젤라틴", "한돈",
             "돈육", "돈등심", "돈안심", "돈민찌", "등갈비", "돈까스", "돈가스", "돈카츠", "하몽", "탕수육",
             "잠봉", "페퍼로니", "이베리코", "흑돼지", "암퇘지", "항정살"),
    "BEEF": ("사골", "차돌", "양지", "우둔", "우삼겹", "육포", "A갈비", "찜갈비", "부챗", "한우", "치마살",
             "홍두깨", "소등심", "소안심", "우목심", "비프", "갈비탕", "채끝", "부채살",
             "살치살", "토시살", "안창살", "업진살", "냉면육수"),
    "CHICKEN": (
        "치킨", "닭", "삼계탕", "통닭", "토종닭", "닭가슴", "닭다리", "닭안심", "닭날개", "닭봉", "닭발", "닭볶음", "닭갈비",
        "닭강정",
    ),
    # Only the words "고기", "채식" and "비건" ask for it. Instant noodles come with a meat broth powder.
    "OTHER_MEAT": (
        "오리고기", "훈제오리", "오리훈제", "오리불고기", "양고기", "양갈비", "칠면조", "곱창", "막창", "대창", "선지",
        "라면",
    ),
    "SQUID": ("한치", "꼴뚜기", "진미채", "해물"),
    "SHRIMP": ("대하", "쉬림프", "슈림프", "감바스", "젓갈", "김치", "해물", "다시팩"),
    "CRAB": ("꽃게", "대게", "홍게", "참게", "크랩", "게장", "게딱지", "게다리", "게살", "맛살", "크래미", "해물"),
    "CRUSTACEAN": ("랍스터", "로브스터", "가재"),
    "SHELLFISH": (
        "바지락", "홍합", "꼬막", "가리비", "관자", "모시조개", "소라", "골뱅이", "재첩", "우렁", "굴소스", "해물",
        "다시팩", "조갯살",
    ),
    "OYSTER": ("굴소스",),
    "MUSSEL": ("홍합",),
    "NUTS": ("피칸", "브라질너트"),
    "PEACH": ("황도", "백도"),
    "TOMATO": ("케첩",),
    # Not in FISH_WORDS: product names also use them for a city, "early" and other foods.
    "OTHER_FISH": (*FISH_WORDS, "대구", "조기", "맛살"),
    "OTHER_SEAFOOD": ("문어", "낙지", "주꾸미", "쭈꾸미", "멍게", "미더덕", "해삼", "성게", "해물"),
}
# Other foods in which a word above turns up. Names are searched without spaces, so "베이비 프로틴" has
# "비프" in it. "돈까스소스" is a sauce for pork, but "돈까스 소스포함" is pork sold with a sauce.
LOOKALIKES = {
    "HONEY": re.compile("꿀밤?고구마|꿀밤|꿀맛|허니팟|허니블루베리|허니버터"),
    "SPICY": re.compile(
        # A brand, mild peppers, Maras salt, and food sold for a spicy dish without its sauce. Spaces are
        # gone here, so each one says what follows: "마라 스낵" is no Maras salt, "오이 고추장" no mild pepper.
        r"\[[^\]]*김치\]|안매운|맵지않은|고추냉이|꽈리고추|(?:오이맛?|아삭이?)고추(?!장(?!아찌)|가루)|(?:백|명이)김치|"
        "마라스(?:소금|솔트)|고구마라|"
        "(?:궁중|간장|짜장|크림)떡볶이|(?:간장|소금)닭갈비|간장(?:제육|닭볶음탕)|(?:라면|쫄면)사리|짜장라면|백짬뽕|"
        "떡볶이떡|(?:떡볶이|닭볶음탕|닭갈비|제육(?:볶음)?|김치찌개|부대찌개)(?:전용|용)(?!.*(?:소스|양념))"
    ),
    "EGG": re.compile("에그레히오|에그플랜트|(?:품절|가격|구매|주문)대란"),
    "MILK": re.compile("성분유"),
    # A shrimp, a brand, young leaves without gluten, and meat of animals fed barley.
    "BARLEY": re.compile("보리새우|우치보리|새싹보리|보리먹"),
    "BEEF": re.compile("베이비프|돼지갈비탕"),
    "PORK": re.compile(
        r"만두피|햄프|돈(?:까스|가스|카츠)소스(?!\W*(?:포함|동봉|증정|세트))"
        "|(?:두부|버섯|가지|고구마|연근|가슴살|닭|닭고기|치킨|소고기|쇠고기|새우|생선|황태|북어|동태|명태|오징어)탕수육"
        "|(?:소고기|쇠고기|한우|소)등갈비"
    ),
}
# Cuts and dishes that do not say which animal they are from. A name with no animal in it gets the usual
# one: "목살" is pork, "닭목살" is not. OTHER_MEAT means "some meat", for people who eat none.
USUAL_MEAT = {
    "PORK": re.compile("목살|앞다리|뒷다리"),
    "BEEF": re.compile(
        "(?<!미역)(?<!시래기)(?<!우거지)(?<!배추)(?<!나물)(?<!채소)(?<!야채)(?<!버섯)국거리"
        "(?!용?(?:미역|시래기|우거지|배추|나물|콩나물|채소|야채|버섯))"
    ),
    "OTHER_MEAT": re.compile(
        "등심|갈비살|다진고기|다짐육|고기완자|"
        "(?<!두부)(?<!콩)(?<!버섯)(?:함박|함바그|미트볼|떡갈비|동그랑땡)"
    ),
}
# Dumplings have pork in them even when the name says shrimp or kimchi.
DUMPLING = re.compile("만두(?!피)")
PLANT_DUMPLING = re.compile("식물성[가-힣]*?만두")  # only this one, not another in the same set
# Meat labels also stand on flour and on beef cut in the same factory, so an exclusion reads them only
# where they tell something the name does not: on a cut without an animal, and on mixed meat.
UNNAMED_CUT = re.compile(
    "고기|목살|등심|안심|앞다리|뒷다리|갈비|사태|국거리|채끝|스테이크|정육|수육|보쌈|다짐육|다진육"
)
MIXED_MEAT = re.compile(
    "만두(?!피)|교자|햄(?!프)|소시지|비엔나|잠봉|페퍼로니|살라미|미트(?:볼|소스|파스타|피자|로프)|런천미트|"
    "떡갈비|함박|함바그|패티|핫도그|완자|동그랑땡|너겟|카츠|까스|가스|탕수육|베이컨|스팸|순대"
)
NOT_ALLERGENS = ("호박",)  # "돼지호박" is a zucchini.
# What a name promises to leave out: a "비건 케이크" has no egg or milk, unlike other cakes. The
# ingredients are still judged by their own names.
FREE_FROM = {
    "비건": frozenset(with_allergen_groups(set(GROUP_TERM_TO_CODES["비건"]))),
    "글루텐프리": frozenset(GROUP_TERM_TO_CODES["글루텐"]),
}
# In a product name these mean something else: "곱창김" is seaweed and "파스타소스" goes with
# pasta.
UNCLEAR_IN_PRODUCT_NAMES = frozenset(
    {"곱창", "대구", "돼지", "맛살", "스파게티", "조기", "파스타"}
)


# "게 소스" and "게소스" are crab, but "맛있게", "멍게", "굴비" and "메밀" only share a letter with it.
# "*+" never tries another split of the same text ("추출액" is also "추출" + "액"), which would take
# exponential time on a long name.
LETTER_BEFORE = (
    r"(?:생|통|햇|참|국산|국내산|냉동|냉장|자숙|손질|볶은|볶음|우리|훈제|구운|말린|찐|삶은|유기농)*+"
)
LETTER_AFTER = (
    r"(?:소스|가루|분말|파우더|기름|오일|죽|살|고기|육수|국물|찜|탕|튀김|구이|볶음|무침|조림|전|칩|스낵|즙|잼|"
    r"페이스트|스프레드|떡|면|칼국수|만두|빵|크림|버터|드레싱|쿠키|맛|향|추출물|추출액|추출|농축액|농축|엑기스|진액|액|"
    r"시즈닝|베이스|스톡|플레이크|스프|수프|볼|까스|가스|너겟|완자|패티|포|팩|알|내장|껍질|껍데기|와|과|으로)*+"
)
SCALLIONS = ("대파", "쪽파", "실파")

# One name can sell several foods: "비건면 + 새우소스". Only the food next to a promise has it.
FOOD_BREAK = re.compile(r"[+&/,·・、|]|(?:와|과|랑|및)\s")
# Several foods, often without a border: "비건면 새우소스 1+1 세트", "비건면 (새우소스 동봉)". The name
# does not say which of them a promise is about, so it counts for none.
BUNDLE = re.compile(r"세트|묶음|모음|패키지|구성|동봉|증정|(?<!배송비)(?<!배송비 )포함")
NOT_VEGAN = re.compile(r"[논넌]비건|비건(?:이)?아[님닌니]")


def compact(text):
    # The beef cut is written both ways, and "치맛살" would look like "맛살" (crab stick).
    return "".join(text.split()).replace("치맛살", "치마살")


def _promised(part) -> frozenset[str]:
    """Allergens one part of a name promises to leave out."""
    text = NOT_VEGAN.sub("", compact(part))
    return frozenset().union(*(codes for label, codes in FREE_FROM.items() if label in text))


def _promises(text) -> list[tuple[str, frozenset[str]]]:
    """[(part of a name, allergens that part promises to leave out)]"""
    if BUNDLE.search(text) or not any(label in compact(text) for label in FREE_FROM):
        return [(text, frozenset())]
    # NFKC turns the wide "＋" and "＆" into the usual ones.
    parts = FOOD_BREAK.split(unicodedata.normalize("NFKC", text))
    return [(part, _promised(part)) for part in parts if part.strip()]


@lru_cache(maxsize=1_000)
def _letter_pattern(letter):
    return re.compile(LETTER_BEFORE + re.escape(letter) + LETTER_AFTER)


def _letter_in(letter, name) -> bool:
    """Whether a one-letter food stands on its own in a product name."""
    if letter == "파" and any(word in name for word in SCALLIONS):
        return True
    return any(_letter_pattern(letter).fullmatch(word) for word in re.findall("[가-힣]+", name))


def _word_in(word, name, joined) -> bool:
    return _letter_in(word, name) if len(word) == 1 else word in joined


def _without_lookalikes(code, joined) -> str:
    # The space keeps the text around a removed word from forming a new one.
    return LOOKALIKES[code].sub(" ", joined) if code in LOOKALIKES else joined


def term_in(term, names):
    if len(term) == 1:
        safe = ONE_LETTER_EXCEPTIONS.get(term, ())
        return any(name.endswith(term) and not name.endswith(safe) for name in names)
    return any(
        term in name or (len(name) > 1 and name not in GENERIC_WORDS and term.endswith(name))
        for name in names
    )


def name_allergen_codes(names) -> set[str]:
    """Allergens an ingredient has going by its names. No code does not mean it is safe."""
    return set().union(*(
        _codes_in_name(compact(part)) - promised for name in names for part, promised in _promises(name)
    ))


def dish_allergen_codes(name) -> set[str]:
    """Allergens a dish name gives away. Its ingredients are listed, so the usual meat is not assumed:
    "호박만두" made at home has no pork."""
    return set().union(*(
        _named_codes(compact(part)) - promised for part, promised in _promises(name)
    ))


ANIMALS = frozenset(with_allergen_groups({*MEAT, *SEAFOOD}))


@lru_cache(maxsize=10_000)  # Words from users come here too, so it has a limit.
def _codes_in_name(name) -> frozenset[str]:
    return _named_codes(name) | _usual_meat(name)


def _usual_meat(name) -> frozenset[str]:
    """The meat a cut or a dumpling usually is, when the name has no animal in it."""
    known = _named_codes(name)
    codes = set()
    if known.isdisjoint(ANIMALS):
        codes = {code for code, words in USUAL_MEAT.items() if words.search(name)}
    if known.isdisjoint(MEAT) and DUMPLING.search(PLANT_DUMPLING.sub(" ", name)):
        codes.add("PORK")
    return frozenset(codes)


@lru_cache(maxsize=10_000)
def _named_codes(name) -> frozenset[str]:
    if name.endswith(NOT_ALLERGENS):
        return frozenset()
    name = name.replace("보리새우", "새우")  # a shrimp, not barley
    codes = {
        code for code, words in NAME_ALLERGENS.items()
        if any(word in _without_lookalikes(code, name) for word in words)
    }
    # Perilla ("들깨") is not sesame, as in ALLERGEN_TERM_TO_CODES. "홍두깨" is beef.
    plain = name.replace("들깨", "").replace("홍두깨", "")
    if not any(word in plain for word in NAME_ALLERGENS["SESAME"]):
        codes.discard("SESAME")
    name = plain
    for term, values in ALLERGEN_TERM_TO_CODES.items():
        if not term.isascii() and (
            term_in(term, {name}) or len(term) == 1 and _letter_in(term, name)
        ):
            codes.update(values)
    return frozenset(codes)


def _product_words() -> dict[str, set[str]]:
    """{allergen: words for it that are safe to look for in a product name}"""
    words = {code: set(names) for code, names in NAME_ALLERGENS.items()}
    for term, codes in ALLERGEN_TERM_TO_CODES.items():
        for code in codes:
            words.setdefault(code, set()).add(term)
    return {
        code: {word for word in found if not word.isascii()}
        - UNCLEAR_IN_PRODUCT_NAMES
        for code, found in words.items()
    }


PRODUCT_WORDS = _product_words()


@lru_cache(maxsize=10_000)
def _product_codes(name) -> frozenset[str]:
    """Allergens a product name gives away, without what it promises to leave out."""
    def names(code, words, part, joined):
        # Once for all words of the code: a server reads thousands of names for its first request.
        part, joined = _without_lookalikes(code, part), _without_lookalikes(code, joined)
        return any(_word_in(word, part, joined) for word in words)

    return frozenset(
        code for part, promised in _promises(name) for joined in (compact(part),)
        for code, words in PRODUCT_WORDS.items()
        if code not in promised and names(code, words, part, joined)
    ).union(*(_usual_meat(compact(part)) - promised for part, promised in _promises(name)))


def in_product_name(name, terms, codes) -> bool:
    """Whether a product name has a word the user said or names a food with one of the codes.

    Few products carry a label, so a group also looks for its members: "갑각류" finds "새우소스".
    A promise covers its own allergens only: "글루텐프리 어묵" is still fish. The user's own words
    always count, so "치즈" also rules out "비건 치즈".
    """
    joined = compact(name)
    return any(_word_in(compact(term), name, joined) for term in terms) or bool(
        codes and not _product_codes(name).isdisjoint(codes)
    )


@lru_cache(maxsize=10_000)
def _linked_codes(linked) -> frozenset[str]:
    return frozenset(name_allergen_codes(linked))


def names_animal(name) -> bool:
    return not _named_codes(compact(name)).isdisjoint(ANIMALS)


def is_unnamed_cut(names) -> bool:
    """Whether this is meat, but no name says from which animal."""
    return any(UNNAMED_CUT.search(compact(name)) for name in names) and not any(map(names_animal, names))


@lru_cache(maxsize=10_000)
def _reads_meat_label(names) -> bool:
    parts = [
        part for name in names for part, promised in _promises(name) if not promised.issuperset(MEAT)
    ]
    return is_unnamed_cut(parts) or any(
        MIXED_MEAT.search(_without_lookalikes("PORK", compact(part))) for part in parts
    )


# Values of the Catalog attributes "맛 표현" and "맵기 표기".
SPICY_LABELS = frozenset({"매콤", "매운맛"})


def labelled_spicy(values, codes) -> bool:
    """Few products carry the label, so this only adds to what the names say."""
    return "SPICY" in codes and not SPICY_LABELS.isdisjoint(values)


def product_has(name, linked, terms, codes, labels=()) -> bool:
    """Whether a product's name or an ingredient it is linked to is one of the foods to avoid.

    Recommendation, the worker and item editing all ask here, with names as they are written: the
    spaces show where one food ends ("비건면과 새우소스"). Of the labels only meat counts here, and only
    on food whose name leaves the animal open ("등심", "소시지"). Allergies check every label themselves.
    """
    linked = tuple(linked)
    if not codes.isdisjoint(set(labels or ()) & set(MEAT)) and _reads_meat_label((name, *linked)):
        return True
    return not _linked_codes(linked).isdisjoint(codes) or any(
        in_product_name(each, terms, codes) for each in (name, *linked)
    )


ALLERGEN_CODE_TO_NAME: dict[str, str] = {
    "EGG": "달걀",
    "MILK": "우유",
    "GOAT_MILK": "우유",
    "GOAT_MILK_POWDER": "우유",
    "SHEEP_MILK": "우유",
    "SKIM_MILK_POWDER": "우유",
    "RAW_MILK_UNSPECIFIED": "우유",
    "WHEAT": "밀",
    "BUCKWHEAT": "메밀",
    "SOY": "대두",
    "SOYBEAN": "대두",
    "SOY_MILK": "대두",
    "PEANUT": "땅콩",
    "WALNUT": "호두",
    "PINE_NUT": "잣",
    "SHRIMP": "새우",
    "CRAB": "게",
    "CRUSTACEAN": "갑각류",
    "MACKEREL": "고등어",
    "FISH": "생선",
    "OTHER_FISH": "생선",
    "PEACH": "복숭아",
    "TOMATO": "토마토",
    "SESAME": "참깨",
    "ALMOND": "아몬드",
    "CASHEW": "캐슈너트",
    "PISTACHIO": "피스타치오",
    "HAZELNUT": "헤이즐넛",
    "MACADAMIA": "마카다미아",
    "NUTS": "견과류",
    "CHICKEN": "닭고기",
    "PORK": "돼지고기",
    "BEEF": "쇠고기",
    "OTHER_MEAT": "육류",
    "SQUID": "오징어",
    "SHELLFISH": "조개류",
    "OYSTER": "굴",
    "ABALONE": "전복",
    "MUSSEL": "홍합",
    "MOLLUSC": "연체류",
    "OTHER_SEAFOOD": "해산물",
    "SULFITE": "아황산류",
    "BARLEY": "보리",
    "HONEY": "꿀",
    "SPICY": "매운 음식",
}

_ALLERGEN_CODE_ORDER: dict[str, int] = {
    code: idx for idx, code in enumerate(ALLERGEN_CODE_TO_NAME)
}
_NUTS_EXPANSION = frozenset(ALLERGEN_TERM_TO_CODES["견과류"])
_SPECIFIC_NUT_WORDS: dict[str, tuple[str, ...]] = {
    "PEANUT": ("땅콩", "피넛"),
    "WALNUT": ("호두",),
    "PINE_NUT": ("잣",),
    "ALMOND": ("아몬드",),
    "CASHEW": ("캐슈너트", "캐슈넛"),
}
_SHELLFISH_EXPANSION = frozenset(("SHELLFISH", "OYSTER", "ABALONE", "MUSSEL"))
_SHELLFISH_MEMBER_WORDS: dict[str, tuple[str, ...]] = {
    "OYSTER": ("굴",),
    "ABALONE": ("전복",),
    "MUSSEL": ("홍합",),
}
_GENERAL_SHELLFISH_WORDS = (
    "조개", "패류", "바지락", "꼬막", "가리비", "관자", "소라", "골뱅이", "재첩", "우렁",
    "해물", "다시팩",
)
_CRUSTACEAN_MEMBER_WORDS: dict[str, tuple[str, ...]] = {
    "SHRIMP": ("새우", "대하", "쉬림프", "슈림프", "감바스", "젓갈", "김치", "해물", "다시팩"),
    "CRAB": ("게", "크랩", "맛살", "크래미", "해물"),
}


def allergen_display_name(code: str, entry: Mapping[str, Any] | None = None) -> str:
    """Resolve a canonical Korean display name for an allergen code, with safe fallback."""
    normalized = code.strip().upper()
    known = ALLERGEN_CODE_TO_NAME.get(normalized)
    if known is not None:
        return known
    if isinstance(entry, Mapping):
        for key in ("allergenName", "name"):
            raw = entry.get(key)
            if isinstance(raw, str) and raw.strip():
                return raw.strip()
    return normalized


def normalize_warning_state(
    warnings: Iterable[str] | None,
    allergy_names: Iterable[str] | None,
) -> tuple[list[str], list[str]]:
    """Deduplicate warnings and allergyNames while keeping them mutually consistent."""
    clean_warnings = list(dict.fromkeys(warnings or ()))
    if "ALLERGY" not in clean_warnings:
        return clean_warnings, []
    return clean_warnings, list(dict.fromkeys(allergy_names or ()))


def _any_word_in_texts(words: Sequence[str], texts: Sequence[str]) -> bool:
    for text in texts:
        if not text:
            continue
        joined = compact(text)
        if any(_word_in(word, text, joined) for word in words):
            return True
    return False


def _collapse_detected_codes(detected: set[str], texts: Sequence[str]) -> set[str]:
    if not detected:
        return detected
    collapsed = set(detected)
    joined_texts = [compact(text) for text in texts if text]

    if _NUTS_EXPANSION <= collapsed and any("견과" in text for text in joined_texts):
        collapsed -= _NUTS_EXPANSION
        collapsed.add("NUTS")
        for code, words in _SPECIFIC_NUT_WORDS.items():
            if code in detected and _any_word_in_texts(words, texts):
                collapsed.add(code)

    if _SHELLFISH_EXPANSION <= collapsed:
        collapsed -= _SHELLFISH_EXPANSION
        collapsed.add("SHELLFISH")
        for code, words in _SHELLFISH_MEMBER_WORDS.items():
            if code in detected and _any_word_in_texts(words, texts):
                collapsed.add(code)
    elif "SHELLFISH" in collapsed and (set(_SHELLFISH_MEMBER_WORDS) & collapsed):
        has_general = _any_word_in_texts(_GENERAL_SHELLFISH_WORDS, texts)
        explicit_members = {
            code for code, words in _SHELLFISH_MEMBER_WORDS.items()
            if code in collapsed and _any_word_in_texts(words, texts)
        }
        if has_general:
            for code in set(_SHELLFISH_MEMBER_WORDS) & collapsed:
                if code not in explicit_members:
                    collapsed.discard(code)
        elif explicit_members:
            collapsed.discard("SHELLFISH")

    if {"SHRIMP", "CRAB"} <= collapsed and any("갑각류" in text for text in joined_texts):
        collapsed -= {"SHRIMP", "CRAB"}
        collapsed.add("CRUSTACEAN")
        for code, words in _CRUSTACEAN_MEMBER_WORDS.items():
            if code in detected and _any_word_in_texts(words, texts):
                collapsed.add(code)

    return collapsed or set(detected)


def evaluate_product_warnings(
    *,
    name: str,
    allergens: Sequence[Mapping[str, Any]] = (),
    linked_ingredients: Sequence[str] = (),
    semantic_id: str | None = None,
    allergies: Iterable[str] = (),
    exclusions: Iterable[str] = (),
    attribute_values: Iterable[str] = (),
) -> tuple[list[WarningCode], list[str]]:
    """Single source of truth for product warning codes and matched allergy names.

    Derives ``ALLERGY`` directly from ``allergy_names`` so the warning flag and display names can
    never diverge. Multiple matches are deduplicated in deterministic order.
    """
    linked = tuple(i for i in linked_ingredients if isinstance(i, str))
    active_allergens = [
        entry
        for entry in allergens
        if isinstance(entry, Mapping)
        and isinstance(entry.get("allergenCode"), str)
        and entry["allergenCode"].strip()
        and entry.get("relationType") in (None, "CONTAINS", "MAY_CONTAIN")
    ]
    label_code_set = {entry["allergenCode"].strip().upper() for entry in active_allergens}

    allergy_codes = normalize_allergy_codes(allergies)
    texts = (name, *linked, semantic_id or "")

    raw_names: list[str] = []
    matched_codes: set[str] = set()

    # 1. Explicit Catalog allergen labels (preserve product declaration order).
    for entry in active_allergens:
        code = entry["allergenCode"].strip().upper()
        if code in allergy_codes:
            raw_names.append(allergen_display_name(code, entry))
            matched_codes.add(code)

    # 2. Allergen codes inferred from linked ingredients, product name, or semanticId.
    detected_codes = _linked_codes(linked) & allergy_codes
    for text in texts:
        if text:
            detected_codes |= _product_codes(text) & allergy_codes
    detected_codes = _collapse_detected_codes(detected_codes, texts)
    for code in sorted(
        detected_codes, key=lambda c: (_ALLERGEN_CODE_ORDER.get(c, len(_ALLERGEN_CODE_ORDER)), c)
    ):
        raw_names.append(allergen_display_name(code))
        matched_codes.add(code)

    # 3. Direct user allergy terms (custom words or explicit terms not covered by codes above).
    raw_terms = sorted(
        {
            term.strip()
            for term in allergies
            if isinstance(term, str) and term.strip() and compact(term) not in DIET_WORDS
        }
    )
    for term in raw_terms:
        compacted = compact(term)
        if not any(_word_in(compacted, text, compact(text)) for text in texts if text):
            continue
        term_codes = normalize_allergy_codes([term])
        if term_codes and (term_codes & matched_codes):
            continue
        display = ALLERGEN_CODE_TO_NAME.get(term.upper(), term) if term.isascii() else term
        raw_names.append(display)
        matched_codes |= term_codes

    allergy_names = list(dict.fromkeys(raw_names))

    warnings: list[WarningCode] = []
    if allergy_names:
        warnings.append("ALLERGY")

    exclude_codes = exclusion_codes(exclusions)
    said_exclusions = {compact(term) for term in with_covered_foods(exclusions)} - DIET_WORDS - {""}
    if (
        label_code_set & label_codes(exclusions, ())
        or product_has(name, linked, said_exclusions, exclude_codes, label_code_set)
        or in_product_name(semantic_id or "", said_exclusions, exclude_codes)
        or labelled_spicy(attribute_values, exclude_codes)
    ):
        warnings.append("CANNOT_EAT")

    return warnings, allergy_names
