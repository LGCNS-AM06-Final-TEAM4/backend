from datetime import date
from time import perf_counter

import pytest

from app.services.shopping_extract import (
    MONEY_CHANGE,
    MONEY_CORRECTION,
    MONEY_TOKEN,
    MONEY_TOKEN_RE,
    amount_krw,
    corrected_text,
    extract_rules,
    merge_conditions,
)

TODAY = date(2026, 12, 23)


@pytest.mark.parametrize(
    ("text", "expected_amount"),
    [
        ("500원", 500),
        ("1000원", 1000),
        ("1,500원", 1500),
        ("30,500원", 30500),
        ("35,000원", 35000),
        ("35,000 원", 35000),
        ("100,000원", 100000),
        ("1,000,000원", 1000000),
        ("3만원", 30000),
        ("3만 원", 30000),
        ("3.5만원", 35000),
        ("3만5천원", 35000),
        ("3만 5천 원", 35000),
        ("3만 500원", 30500),
        ("3만 5,000원", 35000),
        ("3만 5천 500원", 35500),
        ("5천원", 5000),
        ("5천 원", 5000),
        ("5천 500원", 5500),
        ("1.5천원", 1500),
        ("예산3만원", 30000),
        ("만 원 안쪽으로", 10000),
        ("만오천 원", 15000),
        ("이십만 원", 200000),
        ("십오만원", 150000),
        ("3만원 말고 5만원", 50000),
        ("3만원이 아니라 5만원", 50000),
        ("35,000원 말고 50,000원", 50000),
        ("3만 500원 말고 4만원", 40000),
        ("500원 말고 1,500원", 1500),
        ("5천원 말고 1만원", 10000),
        ("10만원에서 7만원으로 줄일게", 70000),
        ("5만원에서 8만원 정도로 올려줘", 80000),
        ("십만원에서 칠만원으로 바꿔줘", 70000),
        ("그것만 원해", None),
        ("1" * 15 + "원", None),
    ],
)
def test_money_extraction_preserves_valid_korean_formats_and_corrections(
    text: str, expected_amount: int | None
) -> None:
    rules = extract_rules(text, TODAY)
    assert rules.budget.amountKrw == expected_amount


def test_money_range_and_multiple_amounts_preserved_for_model_choice() -> None:
    for text in ("3만원~5만원", "5만원에서 7만원 사이", "3만원,5만원"):
        tokens = MONEY_TOKEN_RE.findall(text)
        assert len(tokens) == 2

    range_text = "5만원에서 7만원 사이 집들이 4명"
    rules = extract_rules(range_text, TODAY)
    assert rules.budget.amountKrw == 50000
    merged = merge_conditions(
        range_text,
        rules,
        '{"budget":{"type":"CUSTOM","amountKrw":70000}}',
        today=TODAY,
    )
    assert merged.budget.amountKrw == 70000


def test_money_token_has_finite_repetition_bounds() -> None:
    assert r"[\d,.]*" not in MONEY_TOKEN
    assert r"\d+" not in MONEY_TOKEN
    assert r"\s*" not in MONEY_TOKEN


@pytest.mark.parametrize(
    "payload",
    [
        "1" * 2000,
        "1" * 5000,
        "1" * 5000 + "원",
        "1," * 2000,
        "1." * 2000,
        "1 " * 2000,
        "1만" * 2000,
        "1만 " * 1500,
        "1천" * 2000,
        "1,234.56만 7천 " * 400,
        "3만원 " + " " * 3000,
        "3만원에서 5만원" + " " * 3000,
        "3만원 말고 " * 500,
        "3만원에서 " * 500,
    ],
)
def test_money_regexes_terminate_without_backtracking_delay(payload: str) -> None:
    started = perf_counter()
    MONEY_TOKEN_RE.findall(payload)
    MONEY_CORRECTION.sub("", payload)
    MONEY_CHANGE.sub("", payload)
    amount_krw(payload)
    elapsed = perf_counter() - started
    assert elapsed < 0.1, f"Money regex matching took {elapsed:.3f}s on repeated input"


@pytest.mark.parametrize(
    "payload",
    [
        "1" * 2000,
        "1,234.56만 7천 " * 150,
        "3만원 " + " " * 1900,
        "3만원 말고 " * 250 + "5만원",
    ],
)
def test_extract_rules_handles_long_money_like_utterances_without_money_redos(payload: str) -> None:
    started = perf_counter()
    corrected_text(payload)
    rules = extract_rules(payload, TODAY)
    elapsed = perf_counter() - started
    assert elapsed < 2.0, f"extract_rules took {elapsed:.3f}s on long input"
    if payload.endswith("5만원"):
        assert rules.budget.amountKrw == 50000
    else:
        assert rules.budget.amountKrw in (None, 30000)


@pytest.mark.parametrize(("money", "amount"), [("3만천원", 31000), ("5천만원", 50000000)])
def test_compound_amount_is_not_an_excluded_ingredient(money, amount):
    rules = extract_rules(f"{money}, 새우 빼고 4명", TODAY)
    assert rules.excludes == ["새우"]
    assert rules.headcount == 4
    assert rules.budget.amountKrw == amount
