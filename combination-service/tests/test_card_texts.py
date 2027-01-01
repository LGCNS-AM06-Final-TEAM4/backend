"""Card texts by AI: what is told, what is kept and what falls back (WBS 3.9.1)."""

import json
from datetime import date
from types import SimpleNamespace

import pytest

from app.services import card_texts
from app.services.card_jobs import TYPES, Snapshot
from app.services.card_texts import SEPARATOR, CardTexts, allowed
from app.services.event_runtime import EventRuntime, card_facts, generate_cards, with_menus
from tests.test_card_images import settings
from tests.test_confirmation import create
from tests.test_event_cards import key
from tests.test_situations import KITCHEN

DISHES = dict(zip(TYPES, ("미역국", "잡채", "불고기", "크림파스타"), strict=True))
GOOD = [
    {"title": "축하를 담은 한 그릇", "sentence": "따뜻한 마음을 전하기 좋은 메뉴예요."},
    {"title": "계절을 담은 식탁", "sentence": "함께 나눠 먹기 좋은 메뉴예요."},
    {"title": "바라던 그 한 상", "sentence": "말씀하신 자리에 잘 어울려요."},
    {"title": "모두가 아는 그 맛", "sentence": "누구나 편하게 즐길 수 있어요."},
]


class Writer:
    def __init__(self, texts=GOOD, error=None):
        self.texts, self.error, self.calls = texts, error, []
        self.chat = SimpleNamespace(completions=self)

    def create(self, **call):
        self.calls.append(call)
        if self.error:
            raise self.error
        content = json.dumps({"texts": self.texts}, ensure_ascii=False)
        return SimpleNamespace(choices=[SimpleNamespace(message=SimpleNamespace(content=content))])


def snapshot(**changes):
    return Snapshot(
        "user",
        "request",
        1,
        {
            "situation": "생일",
            "headcount": 4,
            "date": "2027-11-01",
            "dishes": [],
            "excludes": [],
            "allergens": ["새우"],
            "budget": {"amountKrw": 30000},
            "cookingTime": "WITHIN_30M",
            **changes,
        },
        "공룡 테마로 생일상",
        "COOK",
    )


def write(writer, campaign=None, change=lambda cards: cards, conditions=None, **options):
    snap = snapshot(**(conditions or {}))
    fixed = change(with_menus(generate_cards(snap, campaign), DISHES.get))
    texts = CardTexts(settings(**options), openai=writer)
    return fixed, texts.write(fixed, snap, "가을", card_facts(snap, campaign))


def test_the_ai_writes_and_the_code_keeps_the_facts():
    writer = Writer()
    fixed, cards = write(writer)
    assert len(writer.calls) == 1
    for old, new, text in zip(fixed, cards, GOOD, strict=True):
        assert new.title == text["title"] + SEPARATOR + DISHES[new.type]
        assert new.description.startswith("4인분") and new.description.endswith(
            text["sentence"].rstrip(".")
        )
        assert new.eventCardId == old.eventCardId
    assert "예산 30,000원 참고" in cards[2].description


@pytest.mark.parametrize("cooking_time", ["ANY", "WITHIN_30M", "WITHIN_1H"])
@pytest.mark.parametrize(
    ("amount", "said", "fixed_said"),
    [
        (30000, "4인분 · 예산 30,000원 참고", "예산 30,000원 참고"),
        (None, "4인분", "4인분에 맞춘 분량"),
    ],
)
def test_the_time_and_the_budget_are_not_promised(cooking_time, amount, said, fixed_said):
    asked = {"cookingTime": cooking_time, "budget": {"amountKrw": amount}, "allergens": []}
    fixed, cards = write(Writer(), conditions=asked)
    assert fixed[2].description == fixed_said
    assert cards[2].description == said + SEPARATOR + GOOD[2]["sentence"].rstrip(".")
    for card in (*fixed, *cards):
        assert not any(word in card.title + card.description for word in ("이내", "30분", "1시간"))


def test_a_quick_meal_is_not_promised():
    text = {"title": "금방 차리는 한 상", "sentence": "짧은 시간에 뚝딱 차리기 좋아요."}
    fixed, cards = write(Writer([*GOOD[:2], text, GOOD[3]]))
    assert cards[2] == fixed[2]


def test_the_ai_is_not_told_what_it_does_not_need():
    writer = Writer()
    write(writer)
    told = writer.calls[0]["messages"][1]["content"]
    assert [item["dish"] for item in json.loads(told)["items"]] == list(DISHES.values())
    assert json.loads(told)["items"][0]["theme"] == "공룡"
    assert not any(word in told for word in ("새우", "30000", "30,000", "공룡 테마로"))


def test_a_campaign_keeps_its_name_and_day():
    fixed, cards = write(Writer(), campaign=("설날", date(2027, 2, 7)))
    assert cards[1].title == fixed[1].title and "설날" in cards[1].title
    assert cards[1].description.startswith("2월 7일 설날")
    assert cards[1].description.endswith(GOOD[1]["sentence"].rstrip("."))


@pytest.mark.parametrize(
    "title",
    [
        "",
        None,
        3,
        "30분 생일상",
        "Happy 생일",
        "미역국 한 그릇",
        "미역 국 한 그릇",
        "건강한 생일상",
        "오늘만 할인",
        "매콤한 저녁",
        "아주아주아주아주아주아주아주 긴 제목이에요",
        "생일🎂",
        "https://a.b",
    ],
)
def test_a_bad_title_leaves_only_that_title(title):
    fixed, cards = write(Writer([{**GOOD[0], "title": title}, *GOOD[1:]]))
    assert cards[0].title == fixed[0].title
    assert cards[0].description.endswith(GOOD[0]["sentence"].rstrip("."))
    assert cards[1].title.startswith(GOOD[1]["title"])


def test_the_same_text_is_not_used_twice():
    fixed, cards = write(Writer([GOOD[0]] * 4))
    assert cards[0].title.startswith(GOOD[0]["title"])
    assert [card.title for card in cards[1:]] == [card.title for card in fixed[1:]]
    assert [card.description for card in cards[1:]] == [card.description for card in fixed[1:]]


@pytest.mark.parametrize(
    "writer",
    [
        Writer(error=TimeoutError()),
        Writer(GOOD[:3]),
        Writer("text"),
        Writer(None),
        Writer(["text"] * 4),
    ],
)
def test_a_failure_keeps_the_fixed_texts(writer):
    fixed, cards = write(writer)
    assert cards == fixed


def test_mock_mode_asks_nothing():
    writer = Writer()
    fixed, cards = write(writer, llm_mode="mock")
    assert cards == fixed and not writer.calls


def test_a_ready_meal_keeps_its_description():
    def ready(cards):
        return (cards[0].model_copy(update={"meals": ("P1",)}), *cards[1:])

    fixed, cards = write(Writer(), change=ready)
    assert cards[0].description == fixed[0].description
    assert cards[0].title.startswith(GOOD[0]["title"]) and cards[0].meals == ("P1",)


def test_every_job_uses_the_same_client(monkeypatch):
    made = []

    def client(**options):
        made.append(options)
        return Writer()

    monkeypatch.setattr(card_texts, "OpenAI", client)
    card_texts.shared_client.cache_clear()
    try:
        for _ in range(3):
            fixed, cards = write(None)
            assert cards != fixed
    finally:
        card_texts.shared_client.cache_clear()
    assert len(made) == 1
    assert made[0]["timeout"] == card_texts.TIMEOUT_SECONDS and made[0]["max_retries"] == 0


def test_allowed():
    assert allowed("비 오는 날, 생각나는 맛!", 18)
    assert not allowed("삼만 원으로 차리는 상", 18)


@pytest.mark.parametrize("word", [
    "보장", "무조건", "숙취", "해독", "쿠폰", "적립", "금방", "뚝딱", "후다닥", "초간단", "순식간에",
    "단숨에", "재빨리", "빠르게", "빠른", "빨리", "빨라", "짧은 시간",
])
def test_an_unchecked_promise_is_not_allowed(word):
    assert not allowed(f"{word} 담은 한 상", 18)


def test_the_screen_gets_the_ai_texts(shopping):
    c, sessions = shopping
    c.app.state.engine = sessions.kw["bind"]
    texts = CardTexts(settings(), openai=Writer())
    c.app.state.shopping_jobs = EventRuntime(lambda: KITCHEN, texts=lambda: texts)
    path = create(c, "친구 생일파티 네 명")
    body = {"confirm": True, "date": "2027-11-01"}
    assert c.patch(path + "/conditions", json=body).status_code == 200
    assert c.post(path + "/event-cards", headers=key()).status_code == 202
    cards = c.get(path + "/event-cards").json()["data"]["cards"]
    assert [card["title"].split(SEPARATOR)[0] for card in cards] == [t["title"] for t in GOOD]
    assert all(card["description"].startswith("4인분") for card in cards)
