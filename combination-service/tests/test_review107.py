from datetime import date
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock
from uuid import uuid4

import httpx
import pytest

from app.models.shopping import AiCallLog
from app.services import household, shopping_extract

URL = "/api/v1/ai-shopping/requests"


@pytest.mark.parametrize(
    "text,key,expected",
    [
        ("집들이 열두 명", "headcount", 12),
        ("집들이 열아홉 명", "headcount", 19),
        ("3만5천원", "budget", 35000),
        ("3만 5천 원", "budget", 35000),
        ("35,000원", "budget", 35000),
        ("3-4명", "headcount", None),
        ("3-4명", "date", None),
        ("1월 3일", "date", "2027-01-03"),
        ("2026년 1월 3일", "date", "2026-01-03"),
        ("우유가 들어간 건 못 먹어요", "excludes", ["우유"]),
        ("예산 5만원, 땅콩 알레르기", "allergens", ["땅콩"]),
    ],
)
def test_review_examples(text, key, expected):
    rules = shopping_extract.extract_rules(text, date(2026, 12, 23))
    merged = shopping_extract.merge_conditions(
        text, rules, '{"headcount":4,"unknown":1,"place":null,"timeOfDay":"INVALID"}'
    )
    for result in [rules, merged]:
        value = result.model_dump(mode="json")[key]
        assert (value["amountKrw"] if key == "budget" else value) == expected


def live(shopping, monkeypatch):
    client, _ = shopping
    cfg = client.app.state.settings
    cfg.llm_mode = "live"
    cfg.extract_input_usd_per_million = 1
    cfg.extract_output_usd_per_million = 2
    sdk = MagicMock()
    monkeypatch.setattr(shopping_extract, "AsyncOpenAI", sdk)
    create = AsyncMock(
        return_value=SimpleNamespace(
            choices=[
                SimpleNamespace(
                    message=SimpleNamespace(
                        content='{"situation":"모임","extra":true,"budget":null,"allergens":[null,"밀"],"headcount":45,"timeOfDay":"??"}'
                    )
                )
            ],
            usage=SimpleNamespace(prompt_tokens=100, completion_tokens=20),
        )
    )
    sdk.return_value.__aenter__.return_value.chat.completions.create = create
    return create


def test_partial_and_log(shopping, monkeypatch):
    live(shopping, monkeypatch)
    client, sessions = shopping
    response = client.post(URL, json={"inputType": "TEXT", "utterance": "모임 밀 알레르기"})
    assert response.status_code == 201
    data = response.json()["data"]
    c = data["conditions"]
    assert c["situation"] == "모임" and c["allergens"] == ["밀"]
    assert c["headcount"] is None and c["timeOfDay"] == "ANY"
    with sessions() as db:
        log = db.get(AiCallLog, data["requestId"])
        assert log.status == "SUCCESS" and log.latency_ms >= 0
        assert log.model == client.app.state.settings.resolved_extract_model
        assert (log.input_tokens, log.output_tokens) == (100, 20)
        assert log.cost_usd == pytest.approx(0.00014)


@pytest.mark.parametrize(
    "error,code,state", [(TimeoutError, 504, "TIMEOUT"), (ValueError, 502, "FAILED")]
)
def test_failed_log(shopping, monkeypatch, error, code, state):
    live(shopping, monkeypatch).side_effect = error
    client, sessions = shopping
    r = client.post(URL, json={"inputType": "TEXT", "utterance": "모임"})
    assert r.status_code == code
    with sessions() as db:
        log = db.get(AiCallLog, r.json()["error"]["requestId"])
        assert log.status == state and log.cost_usd is None


def test_log_failure(shopping, monkeypatch):
    live(shopping, monkeypatch)
    client, sessions = shopping
    with sessions() as db:
        AiCallLog.__table__.drop(db.get_bind())
    assert client.post(URL, json={"inputType": "TEXT", "utterance": "모임"}).status_code == 201


@pytest.mark.parametrize(
    "save,body", [(True, {"headcount": 3}), (False, {"useOnboardingDefault": True})]
)
def test_pref_command(shopping, monkeypatch, save, body):
    client, _ = shopping
    cfg = client.app.state.settings
    cfg.internal_key = "test"
    cfg.household_read_url = "https://pref/{userId}"
    cfg.household_write_url = "https://pref/{userId}/household-size"
    key = str(uuid4())

    def get(url, headers, timeout):
        assert headers["X-Internal-Key"] == "test"
        return httpx.Response(
            200,
            json={"data": {"householdSize": "THREE_FOUR", "version": 5}},
            request=httpx.Request("GET", url),
        )

    def patch(url, headers, json, timeout):
        assert headers == {"X-Internal-Key": "test", "Idempotency-Key": key}
        assert json == {"expectedVersion": 5, **body}
        return httpx.Response(
            200, json={"success": True, "data": {"version": 6}}, request=httpx.Request("PATCH", url)
        )

    monkeypatch.setattr(household.httpx, "get", get)
    monkeypatch.setattr(household.httpx, "patch", patch)
    data = client.post(URL, json={"inputType": "TEXT", "utterance": "집들이 3명"}).json()["data"]
    assert data["defaultHeadcount"] == 3
    res = client.patch(
        URL + "/" + data["requestId"] + "/conditions",
        headers={"Idempotency-Key": key},
        json={"confirm": True, "saveHeadcountAsDefault": save},
    )
    assert res.status_code == 200
    assert res.json()["data"]["defaultHeadcount"] == (3 if save else None)


def test_unconfigured_unchecked(shopping):
    client, _ = shopping
    data = client.post(URL, json={"inputType": "TEXT", "utterance": "집들이 3명"}).json()["data"]
    res = client.patch(
        URL + "/" + data["requestId"] + "/conditions",
        headers={"Idempotency-Key": str(uuid4())},
        json={"confirm": True, "saveHeadcountAsDefault": False},
    )
    assert res.status_code == 200


def test_live_corrections(shopping, monkeypatch):
    create = live(shopping, monkeypatch)
    create.return_value.choices[
        0
    ].message.content = '{"headcount":2,"budget":{"type":"CUSTOM","amountKrw":5000},"allergens":["만원"],"excludes":["건"]}'
    client, _ = shopping
    response = client.post(
        URL,
        json={
            "inputType": "TEXT",
            "utterance": "집들이 열두 명 3만5천원, 땅콩 알레르기 우유가 들어간 건 못 먹어요",
        },
    )
    assert response.status_code == 201
    data = response.json()["data"]["conditions"]
    assert data["headcount"] == 12 and data["budget"]["amountKrw"] == 35000
    assert data["allergens"] == ["땅콩"] and data["excludes"] == ["우유"]


def test_range_requires_confirmation(shopping, monkeypatch):
    create = live(shopping, monkeypatch)
    create.return_value.choices[0].message.content = '{"headcount":4}'
    client, _ = shopping
    result = client.post(URL, json={"inputType": "TEXT", "utterance": "집들이 3-4명"})
    assert result.status_code == 201
    assert result.json()["data"]["missingFields"] == ["HEADCOUNT"]
