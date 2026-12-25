from datetime import date

import pytest

from app.models.shopping import Shopping
from app.services.shopping_extract import extract_rules

URL = "/api/v1/ai-shopping/requests"


@pytest.mark.parametrize(
    "text", ["우유 알레르기", "알레르기: 우유", "알레르기는 우유예요", "우유 알러기"]
)
def test_conditions(shopping, text):
    client, _ = shopping
    r = client.post(
        URL,
        json={
            "utterance": f"집들이 4명 3만원 파스타, {text}",
            "inputType": "VOICE",
            "cookMode": "PREPARED",
        },
    )
    assert r.status_code == 201
    data = r.json()["data"]
    assert data["missingFields"] == [] and data["cookMode"] == "PREPARED"
    c = data["conditions"]
    assert c["headcount"] == 4 and c["allergens"] == ["우유"]
    assert c["dishes"] == ["파스타"] and c["budget"]["amountKrw"] == 30000


def test_korean():
    c = extract_rules("이번 주 토요일 저녁 집에서 두 명 새우 빼고 30분", date(2026, 12, 22))
    assert (c.date, c.headcount, c.place, c.timeOfDay, c.cookingTime, c.excludes) == (
        date(2026, 12, 26),
        2,
        "HOME",
        "DINNER",
        "WITHIN_30M",
        ["새우"],
    )


def test_missing(shopping):
    c, _ = shopping
    assert c.post(URL, json={"inputType": "TEXT", "utterance": " "}).status_code == 400
    assert c.post(URL, json={"inputType": "TEXT", "utterance": "피자"}).json()["data"][
        "missingFields"
    ] == ["SITUATION", "HEADCOUNT"]
    for n in [0, 21]:
        assert (
            c.post(URL, json={"inputType": "TEXT", "utterance": f"{n}명"}).json()["error"]["code"]
            == "HEADCOUNT_OUT_OF_RANGE"
        )


@pytest.mark.parametrize("error,status", [(TimeoutError, 504), (ValueError, 502)])
def test_failure(shopping, monkeypatch, error, status):
    async def fail(*args):
        raise error

    monkeypatch.setattr("app.services.shopping_extract.extract", fail)
    c, sessions = shopping
    r = c.post(URL, json={"inputType": "TEXT", "utterance": "파티"})
    assert r.status_code == status
    with sessions() as db:
        row = db.get(Shopping, r.json()["error"]["requestId"])
        assert row.payload["status"] == "FAILED" and row.payload["utterance"] == "파티"


def test_voice(shopping, monkeypatch):
    c, _ = shopping
    monkeypatch.setattr("app.api.voice.transcribe", lambda audio, cfg: "생일 3명")
    url = "/api/v1/ai-shopping/transcriptions"
    assert c.post(url, content=b"data").status_code == 415
    r = c.post(url, headers={"Content-Type": "audio/wav"}, content=b"data")
    assert c.post(URL, json=r.json()["data"]).json()["data"]["conditions"]["headcount"] == 3
