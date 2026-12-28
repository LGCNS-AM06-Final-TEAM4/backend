"""What a user's allergy or exclusion covers, and which allergens a food name gives away.

Recipe generation and item editing share these rules, so both judge a condition the same way.
"""

from functools import lru_cache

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
    # Product decision (goldenset S061): vegans may have honey but no anchovy stock or fish sauce.
    "비건": (*MEAT, *SEAFOOD, "EGG", "MILK"),
    "채식": (*MEAT, *SEAFOOD),
}
# Ways of eating, not foods. Names that have these words ("비건 빵") are the ones to keep.
DIET_WORDS = frozenset({"글루텐", "비건", "채식"})
# Product decision (goldenset S061-B): someone who does not eat fish gets no shrimp or shellfish
# either. A fish allergy stays a fish allergy.
EXCLUDED_AS = {"생선": "해산물", "생선류": "해산물"}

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


def exclusion_codes(terms) -> set[str]:
    """Codes for foods the user does not eat, which can be wider than the same word as an allergy."""
    return normalize_allergy_codes(
        EXCLUDED_AS.get(compact(term), term) for term in terms if isinstance(term, str)
    )


# Shared by unrelated foods ("생크림" and "아이스크림"): only an exact match excludes them.
GENERIC_WORDS = frozenset({"고기", "크림", "가루", "소스"})
# "파" means scallion, never onion. Other one-letter names match the end of a name ("무", "김").
ONE_LETTER_EXCEPTIONS = {"파": ("양파",), "배": ("담배",)}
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
        "쯔유", "유부", "데리야키", "돈가스소스", "굴소스",
    ),
    "SESAME": ("참기름", "깨", "흑임자"),
    "WHEAT": (
        "간장", "고추장", "쌈장", "춘장", "쯔유", "파스타", "스파게티", "국수", "소면", "중면",
        "우동", "라면", "만두", "수제비", "빵", "바게트", "또띠아", "부침가루", "튀김가루", "어묵",
        "카스텔라", "크래커", "케이크", "박력분", "강력분", "중력분", "전립분", "푸실리",
        "데리야키", "돈가스소스", "굴소스", "토스트", "핫도그",
    ),
    # Gluten without wheat. Only the word "글루텐" asks for it.
    "BARLEY": ("보리", "호밀", "맥아", "엿기름", "식혜", "미숫가루"),
    "EGG": ("마요네즈", "메추리알", "카스텔라", "머랭", "케이크"),
    "MILK": ("요거트", "요구르트", "크림", "카스텔라", "초콜릿", "케이크", "페스토", "식빵", "연유"),
    "PORK": ("베이컨", "소시지", "햄", "살라미", "프로슈토", "삼겹", "족발", "순대", "스팸", "젤라틴"),
    "BEEF": ("사골", "차돌", "양지", "우둔", "우삼겹", "육포", "A갈비", "찜갈비", "부챗"),
    "CHICKEN": ("치킨", "닭"),
    # Only the words "고기", "채식" and "비건" ask for it. Instant noodles come with a meat broth powder.
    "OTHER_MEAT": (
        "오리고기", "훈제오리", "오리훈제", "오리불고기", "양고기", "양갈비", "칠면조", "곱창", "막창", "대창", "선지",
        "라면",
    ),
    "SQUID": ("한치", "꼴뚜기", "진미채", "해물"),
    "SHRIMP": ("대하", "젓갈", "김치", "해물", "다시팩"),
    "CRAB": ("꽃게", "대게", "게살", "맛살", "크래미", "해물"),
    "CRUSTACEAN": ("랍스터", "로브스터", "가재"),
    "SHELLFISH": (
        "바지락", "홍합", "꼬막", "가리비", "관자", "모시조개", "소라", "골뱅이", "재첩", "우렁", "굴소스", "해물",
        "다시팩",
    ),
    "OYSTER": ("굴소스",),
    "MUSSEL": ("홍합",),
    "NUTS": ("피칸", "브라질너트"),
    "PEACH": ("황도", "백도"),
    "TOMATO": ("케첩",),
    # Not in FISH_WORDS: product names also use them for a city, "early" and a beef cut ("치맛살").
    "OTHER_FISH": (*FISH_WORDS, "대구", "조기", "맛살"),
    "OTHER_SEAFOOD": ("문어", "낙지", "주꾸미", "쭈꾸미", "멍게", "미더덕", "해삼", "성게", "해물"),
}
# "돼지호박" is a zucchini and "치맛살" is beef.
NOT_ALLERGENS = ("호박", "치맛살")
# What a name promises to leave out: a "비건 케이크" has no egg or milk, unlike other cakes. The
# ingredients are still judged by their own names.
FREE_FROM = {
    "비건": frozenset(with_allergen_groups(set(GROUP_TERM_TO_CODES["비건"]))),
    "글루텐프리": frozenset(GROUP_TERM_TO_CODES["글루텐"]),
}
# In a product name these mean something else: "곱창김" is seaweed, "보리새우" a shrimp and
# "파스타소스" goes with pasta. One-letter words are left out as well ("홍두깨", "행복한콩").
UNCLEAR_IN_PRODUCT_NAMES = frozenset(
    {"곱창", "대구", "돼지", "맛살", "보리", "스파게티", "조기", "파스타"}
)


def compact(text):
    return "".join(text.split())


def term_in(term, names):
    if len(term) == 1:
        safe = ONE_LETTER_EXCEPTIONS.get(term, ())
        return any(name.endswith(term) and not name.endswith(safe) for name in names)
    return any(
        term in name or (len(name) > 1 and name not in GENERIC_WORDS and term.endswith(name))
        for name in names
    )


def name_allergen_codes(names) -> set[str]:
    """Allergens an ingredient or dish has going by its names. No code does not mean it is safe."""
    return set().union(*(_codes_in_name(compact(name)) for name in names))


@lru_cache(maxsize=10_000)  # Words from users come here too, so it has a limit.
def _codes_in_name(name) -> frozenset[str]:
    if name.endswith(NOT_ALLERGENS):
        return frozenset()
    promised = frozenset().union(*(codes for label, codes in FREE_FROM.items() if label in name))
    # Perilla ("들깨") is not sesame, as in ALLERGEN_TERM_TO_CODES.
    name = name.replace("들깨", "")
    codes = {code for code, words in NAME_ALLERGENS.items() if any(word in name for word in words)}
    for term, values in ALLERGEN_TERM_TO_CODES.items():
        if not term.isascii() and term_in(term, {name}):
            codes.update(values)
    return frozenset(codes - promised)


def _product_words() -> dict[str, set[str]]:
    """{allergen: words for it that are safe to look for in a product name}"""
    words = {code: set(names) for code, names in NAME_ALLERGENS.items()}
    for term, codes in ALLERGEN_TERM_TO_CODES.items():
        for code in codes:
            words.setdefault(code, set()).add(term)
    return {
        code: {word for word in found if len(word) > 1 and not word.isascii()}
        - UNCLEAR_IN_PRODUCT_NAMES
        for code, found in words.items()
    }


PRODUCT_WORDS = _product_words()


def in_product_name(name, terms, codes) -> bool:
    """Whether a product name has a word the user said or names a food with one of the codes.

    Few products carry a label, so a group also looks for its members: "갑각류" finds "새우소스".
    A promise covers its own allergens only: "글루텐프리 어묵" is still fish. The user's own words
    always count, so "치즈" also rules out "비건 치즈".
    """
    name = compact(name)
    promised = frozenset().union(*(free for label, free in FREE_FROM.items() if label in name))
    return any(term in name for term in terms) or any(
        word in name for code in codes if code not in promised for word in PRODUCT_WORDS.get(code, ())
    )
