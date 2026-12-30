"""Reviewed other spellings and names of a seasoning, for the pantry only (WBS 3.4.3).

A pantry item carries one semanticId, but recipes can use another ID for the same seasoning. Only names
are kept here: the IDs come from the private recipe file. Add a group only when owning one means not
buying the other, not when the names merely look alike.
"""

SAME_SEASONING = (
    ("소금", "고운소금", "굵은소금"),
    ("후추", "후춧가루"),
    ("참깨", "깨", "통깨"),
    ("깨소금", "부순참깨"),
    ("들깨가루", "들깻가루", "거피들깨가루"),
    ("식용유", "식물성기름"),
    ("올리브오일", "올리브유"),
    ("콩기름", "대두유"),
    ("매실청", "매실엑기스"),
    ("레몬즙", "레몬주스"),
    ("머스터드", "머스타드"),
    ("와사비", "고추냉이"),
    ("어간장", "간편어간장"),
    ("미소된장", "일본된장"),
    ("가다랑어포", "가쓰오부시"),
    ("야채육수", "채소육수"),
    ("건고추", "마른고추"),
    ("로즈마리", "로즈메리"),
    ("넛맥", "넉맥"),
)
_GROUPS = {name: frozenset(group) for group in SAME_SEASONING for name in group}


def seasoning_names(name: str) -> frozenset[str]:
    """Every name of the seasoning, or only the given one."""
    return _GROUPS.get(name, frozenset({name}))
