"""The 기획전 card and the days it is made for (WBS 3.9.6)."""

from datetime import date
from types import SimpleNamespace

import pytest

from app.services.card_jobs import TYPES, Card
from app.services.event_runtime import generate_cards, with_menus
from app.services.shopping_extract import extract_rules, merge_conditions
from app.services.situations import DAYS, MOVING_DAYS, campaign_near, find_situation
from tests.test_situations import kitchen, snapshot

TODAY = date(2026, 12, 29)
KITCHEN = kitchen(
    ("미역국", ["미역", "마늘"], {}),
    ("케이크", ["박력분", "달걀"], {"auto": False}),
    ("불고기", ["돼지고기", "양파"], {}),
    ("크림파스타", ["스파게티", "크림"], {}),
    ("떡국", ["떡", "달걀"], {}),
    ("잡채", ["당면", "양파"], {}),
    ("버섯전골", ["버섯"], {}),
)


@pytest.mark.parametrize(("day", "expected"), [
    (date(2027, 1, 29), ("설날", date(2027, 2, 7))),
    (date(2027, 1, 23), None),
    (date(2027, 1, 24), ("설날", date(2027, 2, 7))),
    (date(2027, 2, 7), ("설날", date(2027, 2, 7))),
    (date(2027, 2, 8), ("발렌타인데이", date(2027, 2, 14))),
    (date(2027, 2, 15), ("정월대보름", date(2027, 2, 21))),
    (date(2027, 3, 4), ("화이트데이", date(2027, 3, 14))),
    (date(2027, 9, 10), ("추석", date(2027, 9, 15))),
    (date(2027, 12, 21), ("동지", date(2027, 12, 22))),
    (date(2026, 12, 29), ("연말", date(2026, 12, 31))),
    (date(2027, 11, 5), ("가래떡데이", date(2027, 11, 11))),  # not 빼빼로데이
    (date(2027, 11, 12), None),
    (date(2035, 9, 15), None),  # the table has ended
])
def test_the_campaign_is_the_next_occasion_within_two_weeks(day, expected):
    assert campaign_near(day) == expected


@pytest.mark.parametrize("name", sorted({*DAYS.values(), *MOVING_DAYS.values()}))
def test_every_occasion_has_dishes(name):
    assert find_situation(name).menus


def test_a_day_without_a_situation_is_passed_over(monkeypatch):
    monkeypatch.setitem(DAYS, (12, 30), "없는 날")
    assert campaign_near(date(2026, 12, 29)) == ("연말", date(2026, 12, 31))


def test_a_date_that_moves_is_read_as_its_occasion():
    text = "2월 7일에 저녁 네 명"
    assert extract_rules(text, TODAY).situation == "설날"
    assert merge_conditions(text, extract_rules(text, TODAY), "{}", today=TODAY).situation == "설날"
    assert extract_rules(text, date(2027, 3, 1)).situation == "일상 식사"  # 27 January in 2028


def cards(situation, campaign="설날", **conditions):
    snap = snapshot()
    snap.conditions.update({"situation": situation, "date": "2027-01-29", **conditions})
    made = generate_cards(snap, (campaign, date(2027, 2, 7)))
    return snap.conditions, with_menus(
        made, lambda kind: KITCHEN.menu(kind, snap.conditions, "COOK", campaign)
    )


def test_one_card_is_the_campaign_and_the_others_keep_the_first_dishes():
    _, shown = cards("생일")
    assert [card.type for card in shown] == list(TYPES)
    dish = {card.type: card.title.split(" · ")[-1] for card in shown}
    assert [dish[kind] for kind in ("DUDU_PICK", "PERSONAL", "DEFAULT")] == ["미역국", "케이크", "불고기"]
    season = shown[1]
    assert season.title.startswith("설날 기획전 · ")
    assert "2월 7일 설날" in season.description
    assert dish["SEASON"] == "떡국"


def test_the_campaign_offers_another_dish_when_a_condition_or_a_card_takes_the_first():
    _, shown = cards("생일", excludes=["떡"])
    assert shown[1].title == "설날 기획전 · 잡채"
    _, shown = cards("가족모임")  # its cards are 불고기, 잡채 and 버섯전골
    titles = [card.title.split(" · ")[-1] for card in shown]
    assert len(set(titles)) == len(titles)
    assert titles[1] == "떡국"


def test_the_combination_has_the_dish_of_its_card():
    conditions, shown = cards("생일")
    for card in shown:
        kept = Card.model_validate(card.stored())
        assert kept.campaign == "설날"
        built = KITCHEN.build(kept, conditions, "COOK")
        assert card.title.endswith(built["recipe"]["recipeId"])
        assert "campaign" not in card.model_dump(mode="json")


@pytest.mark.parametrize("conditions", [
    {"situation": "장염 회복"}, {"situation": "캠핑"}, {"situation": "크리스마스"}, {"situation": "동창회"},
    {"situation": "생일", "dishes": ["불고기"]},
])
def test_no_campaign_where_a_holiday_meal_does_not_fit(conditions):
    asked = snapshot().conditions | conditions
    assert KITCHEN.menu("SEASON", asked, "COOK", "설날") is None


def test_a_day_for_sweets_gives_one_sweet_card():
    asked = snapshot().conditions | {"situation": "가족모임"}
    shown = [KITCHEN.menu(kind, asked, "COOK", "발렌타인데이") for kind in TYPES]
    assert shown == ["불고기", "케이크", "잡채", "버섯전골"]


def test_cards_without_a_campaign_are_as_before():
    plain = generate_cards(snapshot())
    assert all(card.campaign is None and "campaign" not in card.stored() for card in plain)
    card = SimpleNamespace(type="SEASON")
    assert KITCHEN.build(card, snapshot().conditions, "COOK")["recipe"]["recipeId"] == "케이크"
