"""Days counted from today, like "한 달 뒤" (WBS 3.9.6)."""

from datetime import date

import pytest

from app.services.shopping_extract import corrected_text, parse_date

TODAY = date(2026, 12, 29)


@pytest.mark.parametrize(("text", "expected"), [
    ("한 달 뒤에 집들이 해", date(2027, 1, 29)),
    ("두달 후 가족모임", date(2027, 2, 28)),  # there is no 29 February in 2027
    ("3개월 뒤", date(2027, 3, 29)),
    ("2주 뒤 생일파티", date(2027, 1, 12)),
    ("일주일 뒤에 손님 와", date(2027, 1, 5)),
    ("열흘 뒤", date(2027, 1, 8)),
    ("3일 후에 먹을 거야", date(2027, 1, 1)),
    ("다음 달 5일에 집들이", date(2027, 1, 5)),
    ("오늘 장 봐서 이틀 뒤에 먹을 거야", date(2026, 12, 31)),
    ("2주 뒤 말고 한 달 뒤", date(2027, 1, 29)),
    ("다음 달 32일", None),
    ("3일 치 반찬", None),
    ("한 시간 뒤에 먹을 거야", None),
    ("사랑니 뽑고 3일 뒤에 먹을 죽", None),
    ("수술 2주 후 회복식", None),
    ("고기 2주일 후식", None),
    ("내일 저녁", date(2026, 12, 30)),
])
def test_a_day_counted_from_today_is_read(text, expected):
    assert parse_date(corrected_text(text), TODAY) == expected
