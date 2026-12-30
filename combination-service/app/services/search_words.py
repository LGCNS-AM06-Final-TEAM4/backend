"""Other ways to write a food, for the add-product search only (CMB-015).

Catalog compares the letters of names, so "모차렐라" does not find "모짜렐라 치즈". The lists come from the
spellings in our product names, checked against the standard spelling. The dictionary of recipe
ingredients (ingredient_synonyms.json) is not used: there "흰밥" is "밥", which would also find "김밥".
"""

import re
import unicodedata
from itertools import chain, islice, product

MAX_TERMS = 6  # searches of Catalog for one keyword
_MAX_LENGTH = 255  # Catalog refuses a longer one
_MAX_MIXES = 50  # mixes looked at for one keyword; every known word in it multiplies them

# (words in product names, words only understood when typed).
# A typed-only word has no product of ours, or finds other food: "포도주" is in "포도주스".
# Only words for the same food. Not "스파게티" and "파스타", nor "명태" and "코다리". "요구르트" is mostly a
# drink and "요거트" mostly eaten with a spoon, so only their Greek and drinking kinds are together.
_WORDS = (
    # Meat, fish and eggs
    ("달걀 계란", ""), ("소고기 쇠고기", ""), ("돼지고기", "돈육"), ("갈비살 갈빗살", ""), ("la갈비", "엘에이갈비"),
    ("돈까스 돈카츠 돈가스", "돈까츠"), ("멘치카츠", "멘치까스 멘치가스"), ("소시지 소세지", "쏘세지"),
    ("함박스테이크 함바그", "햄버그스테이크 함박스텍"), ("너겟", "너깃"), ("닭볶음탕 닭도리탕", ""),
    ("구운란", "맥반석계란 맥반석달걀"), ("어묵 오뎅", ""), ("주꾸미", "쭈꾸미 쭈구미"), ("아귀", "아구"), ("홍합", "담치"),
    ("랍스터", "로브스터 바닷가재"), ("조개살", "조갯살"), ("창난젓", "창란젓"), ("앤초비 엔초비 엔쵸비", "안초비"),
    ("가쓰오부시 가스오부시", "가츠오부시 가쯔오부시 가다랑어포"),
    # Vegetables, fruit, nuts and grain
    ("양상추", "양상치"), ("상추", "상치"), ("부추", "정구지"), ("쪽파", "실파"), ("고수", "샹차이 코리앤더"),
    ("루꼴라", "루콜라 아루굴라"), ("콜리플라워 컬리플라워", ""), ("셀러리", "샐러리"), ("쥬키니", "주키니"),
    ("적양배추", "적채 자색양배추"), ("마늘쫑", "마늘종"), ("다진마늘 다진~마늘", "간마늘"), ("알타리", "총각무"), ("옥수수", "강냉이"),
    ("로즈마리", "로즈메리"), ("캐모마일 카모마일", ""), ("와사비", "고추냉이"), ("샤인머스캣 샤인머스켓", "샤인머스킷"),
    ("크랜베리", "크렌베리"), ("후르츠 후루츠", "프루트"), ("캐슈넛", "캐슈너트"), ("곶감 건시", ""), ("쌀밥", "흰밥"),
    ("햇반", "즉석밥"),
    # Bread, sweets and breakfast
    ("케이크 케익", ""), ("팬케이크 핫케익 핫케이크 팬케익", ""), ("카스테라 카스텔라", ""), ("비스킷 비스켓", ""),
    ("초콜릿 초콜렛", "초코렛 쵸콜릿"), ("카라멜 캬라멜", "캐러멜"), ("크루아상 크로와상", "크로아상"), ("바게트", "바게뜨"),
    ("마들렌 마들렝", ""), ("휘낭시에 피낭시에", ""), ("깜빠뉴 깜파뉴", "캉파뉴 캄파뉴"), ("데니쉬 대니쉬", "데니시"),
    ("도넛 도너츠", "도넛츠"), ("소보로 소보루", "곰보빵"), ("츄러스", "추로스"), ("티라미수 티라미슈", ""),
    ("사탕 캔디", ""), ("샤베트", "셔벗 셔베트"), ("잼", "쨈"), ("시리얼 씨리얼", ""), ("그래놀라", "그라놀라"),
    ("뮤즐리", "뮤슬리"), ("콘푸레이크 콘후레이크", "콘플레이크 콘프레이크"),
    # Dairy and drinks
    ("그릭요거트 그릭~요거트 그릭~요구르트", ""),
    ("드링킹~요구르트 드링킹~요거트 드링크~요거트 마시는~요거트", "마시는~요구르트 드링크~요구르트"),
    ("치즈~슬라이스 슬라이스~치즈", ""), ("모짜렐라", "모차렐라"), ("체다", "체더"), ("까망베르", "카망베르"),
    ("파르미지아노 파마산", "파르메산"), ("마스카포네", "마스카르포네"), ("쉐이크", "셰이크"), ("라떼", "라테"),
    ("주스 쥬스", ""), ("탄산수", "스파클링~워터 소다~워터 셀처~워터"), ("레몬에이드", "레모네이드"),
    ("콤부차", "콤부챠 꼼부차"), ("커피믹스 믹스커피", ""), ("콜드브루 더치커피", "콜드브류"), ("와인", "포도주"),
    # Sauces and seasonings
    ("케첩", "케찹 케챱"), ("머스타드 머스터드", ""), ("마요네즈", "마요네스"), ("쯔유", "츠유"), ("비니거 비네거 비네가", ""),
    ("애사비 애플사이다비니거 애플~사이다~비니거", "애플사이다식초 사과초모식초"), ("글레이즈 그레이즈", ""),
    ("올리브오일 올리브유", ""), ("포도씨유", "포도씨오일"), ("카놀라유", "카놀라오일"), ("아보카도오일 아보카도유", ""),
    ("고춧가루 고추가루", ""), ("들깨가루", "들깻가루"), ("후추", "후춧가루"), ("전분", "녹말"), ("슈가 슈거", ""),
    ("미숫가루", "미수가루"), ("땅콩버터 피넛버터", ""), ("할라피뇨 할라페뇨", ""),
    ("페페론치노 페퍼론치노 페페로치노", ""), ("바베큐 바비큐", ""),
    # Dishes
    ("떡볶이 떡볶기", "떡복이 떡뽁이"), ("찌개", "찌게"), ("육개장", "육계장"), ("순대국 순댓국", ""), ("북엇국", "북어국"),
    ("황태국", "황탯국"), ("짜장면 자장면", ""), ("짬뽕", "짬봉"), ("냉모밀 냉메밀", ""), ("메밀", "모밀"), ("사발면", "컵라면"),
    ("섞박지 석박지", ""), ("볶음김치 볶은김치", ""), ("모둠 모듬", ""), ("오므라이스 오무라이스", ""), ("감자튀김", "프렌치프라이 감튀"),
    ("크림스프 크림수프", ""), ("해쉬브라운", "해시브라운"), ("샤브샤브", "샤부샤부"), ("스키야키 스키야끼", "스끼야끼"),
    ("타코야끼", "타코야키 다코야끼 다코야키"), ("오꼬노미야끼", "오코노미야키"), ("사누끼 사누키", ""),
    ("후리카케 후리가케", ""), ("나또 낫또", "낫토 나토"), ("또띠아", "토르티야 또띠야 토르티아"), ("브리또 부리또", "부리토"),
    ("리조또", "리소토 리조토"), ("뇨끼", "뇨키"), ("까르보나라", "카르보나라"), ("볼로네제", "볼로네즈"),
    ("마르게리따 마르게리타", ""), ("뽀모도로 포모도로", ""), ("페투치네 페튜치네", ""), ("똠얌", "똠양 톰얌"),
    ("나시고랭", "나시고렝"), ("단백질 프로틴", ""),
)
# Last words that our product names write both with and without a space ("리코타치즈", "리코타 치즈").
_LAST_WORDS = (
    "가루 가슴살 간장 갈비 감귤 강정 고추장 골뱅이 곰탕 구미 구이 그릭요거트 김치 나또 나물 다리 다리살 단무지 "
    "닭갈비 닭죽 당면 덮밥 돈까스 두부 두유 떡볶이 또띠아 라떼 마늘 막창 만두 말랭이 메추리알 멸치 무침 물만두 "
    "미역 믹스 밀가루 밀크 배추김치 버섯 버터 볶음 볶음밥 불고기 비니거 사골곰탕 사이다 삼겹살 새우 샐러드 선물세트 "
    "설렁탕 세트 소금 소스 소시지 수제비 순대 쉐이크 스테이크 스톡 스틱 스프 시럽 식빵 식혜 쌀국수 쌈장 아몬드 "
    "안심살 액젓 어묵 오리 오일 오징어 올리고당 올리브 와인 왕만두 요거트 요구르트 우동 우유 워터 유부초밥 유산균 육수 음료 "
    "잡채 장아찌 장조림 젤리 주스 진액 짬뽕 찌개 참치 초콜릿 치즈 치즈케이크 치킨 카레 칼국수 캔디 커피 케이크 "
    "콜라 콩가루 콩물 쿠키 크래커 크림 타르트 토마토 트러플 파스타 페스토 프로틴 피자"
)
_SHORT_LAST_WORDS = "면 햄 홀"  # only after three letters or more
# May also follow a typed-only word ("아구찜", "모밀국수"). No space is put before these.
_ENDINGS = "국밥 국수 떡 라면 맛 바 빵 소바 찜 채 칩 탕 포"
# Names in our products that hold one of the words above but are other food.
_OTHER_FOODS = ("사탕수수", "고수례", "맛의고수", "주스티")


def search_text(value: str | None) -> str:
    """Written as Catalog compares names (its SearchText.normalize)."""
    return re.sub(r"\s+", " ", unicodedata.normalize("NFKC", value or "")).strip().lower()


_NAMES = {}  # word -> the words to search instead of it
_USUAL = {}  # word -> the first of its group, the most common one
_TYPED = set()  # words that are only understood when typed
for _named, _typed in _WORDS:
    _found = [word.replace("~", " ") for word in _named.split()]
    _all = [*_found, *(word.replace("~", " ") for word in _typed.split())]
    _all += [word.replace(" ", "") for word in _all if word.replace(" ", "") not in _all]  # "마시는요거트"
    _TYPED.update(_all[len(_found):])
    for _word in _all:
        _NAMES[_word] = tuple(name for name in _found if name != _word)
        _USUAL[_word] = _found[0]
# A word is recognised at the start or the end of a written word: "딸기쨈", not "복숭아구미". After a
# typed-only word only a last word or an ending may follow: "모차렐라치즈", not "포도주" in "포도주스".
_REST = rf"(?=(?:{'|'.join(f'{_LAST_WORDS} {_SHORT_LAST_WORDS} {_ENDINGS}'.split())})?(?!\S))"
_ANY = "|".join(
    re.escape(word) + (_REST if word in _TYPED else "") for word in sorted(_NAMES, key=len, reverse=True)
)
_PATTERN = re.compile(rf"(?<!\S)(?:{_ANY})|(?:{_ANY})(?!\S)")
_LAST = "|".join(sorted(_LAST_WORDS.split(), key=len, reverse=True))
_SPLIT = re.compile(rf"^(\S{{2,}}?|닭)({_LAST})$|^(\S{{3,}})({'|'.join(_SHORT_LAST_WORDS.split())})$")


def _spellings(text: str) -> list[str]:
    """The text, the text in our usual words, then the other mixes of the ways to write each word."""
    parts, end = [], 0
    for match in _PATTERN.finditer(text):
        parts += [(text[end:match.start()],), (match[0], *_NAMES[match[0]])]
        end = match.end()
    parts.append((text[end:],))
    usual = [_USUAL.get(words[0], words[0]) for words in parts]
    typed = [words[0] for words in parts]
    # One word changed first, so that the limit does not leave out the first words of a long keyword.
    one = ([*typed[:i], word, *typed[i + 1:]] for i, words in enumerate(parts) for word in words[1:])
    mixes = ("".join(choice) for choice in islice(chain(one, product(*parts)), _MAX_MIXES))
    return list(dict.fromkeys([text, "".join(usual), *mixes]))


def _spacings(text: str) -> list[str]:
    """Without its spaces, or with one before a common last word."""
    if " " in text:
        return [text.replace(" ", "")]
    match = _SPLIT.match(text)
    return [" ".join(part for part in match.groups() if part)] if match else []


def search_terms(keyword: str) -> list[str]:
    """The keyword, then the other ways to write it, at most MAX_TERMS.

    A term that holds an earlier one ("다진마늘" after "마늘") would find nothing new and is left out.
    """
    spellings = _spellings(search_text(keyword))
    terms = [keyword]
    for term in [*spellings, *(spaced for text in spellings for spaced in _spacings(text))]:
        if len(term) <= _MAX_LENGTH and not any(search_text(earlier) in term for earlier in terms):
            terms.append(term)
        if len(terms) == MAX_TERMS:
            break
    return terms


def finds_food(term: str, *texts: str) -> bool:
    """Whether the texts hold the term as the food it means: not "사탕" only inside "사탕수수"."""
    word = search_text(term)
    for text in map(search_text, texts):
        for other in _OTHER_FOODS:
            if other not in word:
                text = text.replace(other, " ")
        if word in text:
            return True
    return False
