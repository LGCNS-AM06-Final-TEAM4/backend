import json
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
        ("3만원 말고 5만원", "budget", 50000),
        ("집들이 스무 명", "headcount", 20),
        ("스물두 명", "headcount", 22),
        ("스물 두 명", "headcount", 22),
        ("월요일 말고 수요일 집들이 4명", "date", "2026-12-23"),
        ("2월 30일 집들이 4명", "date", None),
        ("4명 말고 6명", "headcount", 6),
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
            json={"onboarding": {"answers": {"householdSize": "THREE_FOUR"}}},
            headers={"Preference-Profile-Version": "5"},
            request=httpx.Request("GET", url),
        )

    def patch(url, headers, json, timeout):
        assert headers == {
            "X-Internal-Key": "test",
            "Idempotency-Key": key,
            "If-Preference-Profile-Version": "5",
        }
        assert json == body
        return httpx.Response(
            204, headers={"Preference-Profile-Version": "6"}, request=httpx.Request("PATCH", url)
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


@pytest.mark.parametrize("still_down", [False, True])
def test_preference_recovery(shopping, monkeypatch, still_down):
    client, _ = shopping
    cfg = client.app.state.settings
    cfg.internal_key = "test"
    cfg.household_read_url = "https://pref/{userId}"
    cfg.household_write_url = "https://pref/{userId}/household-size"
    reads = MagicMock(
        side_effect=[
            httpx.ReadTimeout("unavailable"),
            *([httpx.ReadTimeout("still unavailable")] if still_down else []),
            httpx.Response(
                200,
                json={"onboarding": {"answers": {"householdSize": "TWO"}}},
                headers={"Preference-Profile-Version": "v7"},
                request=httpx.Request("GET", "https://pref/"),
            ),
        ]
    )
    writes = MagicMock(
        return_value=httpx.Response(
            204,
            headers={"Preference-Profile-Version": "v8"},
            request=httpx.Request("PATCH", "https://pref/"),
        )
    )
    monkeypatch.setattr(household.httpx, "get", reads)
    monkeypatch.setattr(household.httpx, "patch", writes)
    data = client.post(URL, json={"inputType": "TEXT", "utterance": "집들이 4명"}).json()["data"]
    assert data["defaultHeadcount"] is None
    path = f"{URL}/{data['requestId']}"
    key = str(uuid4())

    def confirm():
        return client.patch(
            path + "/conditions",
            headers={"Idempotency-Key": key},
            json={"confirm": True, "saveHeadcountAsDefault": True},
        )

    if still_down:
        failed = confirm()
        assert failed.status_code == 503
        assert failed.json()["error"]["code"] == "SAVE_RESULT_UNKNOWN"
        writes.assert_not_called()
    saved = confirm()
    assert saved.status_code == 200
    assert saved.json()["data"]["status"] == "CONFIRMED"
    assert client.get(path).json()["data"]["defaultHeadcount"] == 4
    assert confirm().json() == saved.json()
    assert reads.call_count == (3 if still_down else 2)
    writes.assert_called_once()
    assert writes.call_args.kwargs["headers"]["If-Preference-Profile-Version"] == "v7"
    assert writes.call_args.kwargs["headers"]["Idempotency-Key"] == key
    assert writes.call_args.kwargs["json"] == {"headcount": 4}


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


def test_live_revisions_and_invalid_date(shopping, monkeypatch):
    create = live(shopping, monkeypatch)
    client, _ = shopping
    create.return_value.choices[
        0
    ].message.content = '{"date":"2027-03-02","headcount":"4","place":"PARK"}'
    response = client.post(
        URL, json={"inputType": "TEXT", "utterance": "2월 30일 집들이 4명 말고 6명"}
    )
    assert response.status_code == 201
    conditions = response.json()["data"]["conditions"]
    assert conditions["date"] is None and conditions["headcount"] == 6
    assert conditions["place"] == "PARK"
    assert (
        client.post(URL, json={"inputType": "TEXT", "utterance": "집들이 스물두 명"}).json()[
            "error"
        ]["code"]
        == "HEADCOUNT_OUT_OF_RANGE"
    )


def test_model_terms_and_correction():
    text = "집에서 말고 공원에서 우유 알레르기"
    rules = shopping_extract.extract_rules(text, date(2026, 12, 23))
    conditions = shopping_extract.merge_conditions(
        text, rules, json.dumps({"place": "PARK", "allergens": [str(i) for i in range(40)]})
    )
    assert conditions.place == "PARK"
    assert conditions.allergens == ["우유"]


def test_default_omission(shopping, monkeypatch):
    client, _ = shopping
    monkeypatch.setattr(household, "defaults", lambda *_: (4, "5"))
    monkeypatch.setattr(household, "update_default", lambda *_: pytest.fail("unexpected reset"))
    data = client.post(URL, json={"inputType": "TEXT", "utterance": "집들이 3명"}).json()["data"]
    res = client.patch(
        URL + "/" + data["requestId"] + "/conditions",
        json={"confirm": True, "headcount": 6},
        headers={"Idempotency-Key": str(uuid4())},
    )
    assert res.json()["data"]["defaultHeadcount"] == 4


def test_db_error_redaction(shopping, caplog):
    from sqlalchemy.exc import OperationalError

    client, _ = shopping

    @client.app.get("/test-db-error")
    def fail():
        raise OperationalError("private-query", {}, RuntimeError("private-value"))

    assert client.get("/test-db-error").status_code == 503
    assert "OperationalError" in caplog.text and "RuntimeError" in caplog.text
    assert "private-query" not in caplog.text and "private-value" not in caplog.text


def test_internal_key(monkeypatch):
    from app.core.config import Settings

    monkeypatch.setenv("INTERNAL_API_KEY", "fake-test")
    assert Settings(_env_file=None, db_password="test").internal_key == "fake-test"


def test_no_silent_explicit_constraint_loss(shopping, monkeypatch):
    create = live(shopping, monkeypatch)
    terms = [f"재료{i}번" for i in range(40)]
    create.return_value.choices[0].message.content = json.dumps({"allergens": terms})
    client, _ = shopping
    response = client.post(
        URL, json={"inputType": "TEXT", "utterance": "우유 알레르기 " + " ".join(terms)}
    )
    assert response.status_code == 400 and response.json()["error"]["code"] == "VALIDATION_ERROR"


@pytest.mark.parametrize("status,expected", [(412, 409), (409, 409), (422, 422), (204, 503)])
def test_preference_rejected_or_missing_ack(shopping, monkeypatch, status, expected):
    from app.api.common import Problem

    client, _ = shopping
    cfg = client.app.state.settings
    cfg.internal_key = "fake-test"
    cfg.household_write_url = "https://pref/{userId}"
    monkeypatch.setattr(
        household.httpx,
        "patch",
        lambda url, **kwargs: httpx.Response(status, request=httpx.Request("PATCH", url)),
    )
    with pytest.raises(Problem) as exc:
        household.update_default(cfg, "owner", str(uuid4()), 2, "7")
    assert exc.value.status == expected


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("우유와아몬드 알레르기", ["우유", "아몬드"]),
        ("우유와 아몬드 알레르기", ["우유", "아몬드"]),
        ("땅콩과우유랑아몬드 알러기", ["땅콩", "우유", "아몬드"]),
        ("알레르기: 사과와우유", ["사과", "우유"]),
        ("사과 알레르기", ["사과"]),
        ("사과즙 알레르기", ["사과즙"]),
        ("밀과자 알레르기", ["밀과자"]),
        ("우유 알레르기 없고, 사과와 아몬드 알레르기 있어", ["사과", "아몬드"]),
        ("땅콩 알레르기 없어", []),
        ("우유 알레르기 없어요", []),
        ("알레르기 없어", []),
        ("알레르기는 없어요", []),
        ("우유 알레르기가 없고, 땅콩 알레르기 있어", ["땅콩"]),
        ("땅콩 알레르기 있고 우유 알레르기 없어요", ["땅콩"]),
        ("우유와아몬드 알레르기 없고 사과 알레르기 있어", ["사과"]),
    ],
)
def test_allergy_rules(text, expected):
    assert shopping_extract.extract_rules(text, date(2026, 12, 24)).allergens == expected


def test_allergy_live_merge(shopping, monkeypatch):
    create = live(shopping, monkeypatch)
    create.return_value.choices[
        0
    ].message.content = '{"allergens":["우유와아몬드","땅콩","없어요"]}'
    client, _ = shopping
    text = "집들이 4명 파스타 3만원, 우유와아몬드 알레르기 있고 땅콩 알레르기 없어요. 땅콩 제외"
    response = client.post(URL, json={"inputType": "TEXT", "utterance": text})
    assert response.status_code == 201
    data = response.json()["data"]
    assert data["utterance"] == text
    c = data["conditions"]
    assert c["allergens"] == ["우유", "아몬드"]
    assert c["excludes"] == ["땅콩"]
    assert c["situation"] == "집들이" and c["headcount"] == 4
    assert c["budget"]["amountKrw"] == 30000 and c["dishes"] == ["파스타"]


@pytest.mark.parametrize(
    ("text", "allergens", "excludes"),
    [
        ("알레르기는 없어요 집들이 4명", [], []),
        ("땅콩이랑 우유 알레르기 있어요", ["땅콩", "우유"], []),
        ("두부 알레르기 있고 매운 건 못 먹어요", ["두부"], ["매운 음식"]),
        ("땅콩 알러지 있어요", ["땅콩"], []),
        ("우유 계란 알레르기 있어요", ["우유", "계란"], []),
        ("땅콩은 안 먹어요", [], ["땅콩"]),
        ("땅콩이 들어간 건 빼줘", [], ["땅콩"]),
        ("땅콩 알레르기 없어요", [], []),
        ("오이랑 우유 알레르기 있어요", ["오이", "우유"], []),
    ],
)
@pytest.mark.parametrize("source", ["TEXT", "VOICE"])
def test_review_allergy_storage(shopping, monkeypatch, text, allergens, excludes, source):
    create = live(shopping, monkeypatch)
    create.return_value.choices[0].message.content = '{"allergens":[]}'
    client, _ = shopping
    response = client.post(URL, json={"inputType": source, "utterance": text})
    assert response.status_code == 201
    data = response.json()["data"]
    saved = client.get(f"{URL}/{data['requestId']}")
    assert saved.status_code == 200
    assert saved.json()["data"]["utterance"] == text
    create.assert_awaited_once()
    rules = shopping_extract.extract_rules(text, date(2026, 12, 24))
    for c in (saved.json()["data"]["conditions"], data["conditions"], rules.model_dump()):
        assert c["allergens"] == allergens
        assert c["excludes"] == excludes
        if "집들이" in text:
            assert c["situation"] == "집들이" and c["headcount"] == 4


@pytest.mark.parametrize("source", ["TEXT", "VOICE"])
@pytest.mark.parametrize(
    "text, count, amount",
    [
        ("4명이 아니라 6명", 6, None),
        ("3만원이 아니라 5만원", None, 50000),
        ("어른 2명 아이 3명", 5, None),
        ("어른 2명 아이 3명 총 5명", 5, None),
        ("집들이 여섯이서", 6, None),
    ],
)
def test_review_quantities(shopping, monkeypatch, source, text, count, amount):
    rules = shopping_extract.extract_rules(text, date(2026, 12, 24))
    assert rules.headcount == count
    assert rules.budget.amountKrw == amount
    create = live(shopping, monkeypatch)
    result = {"headcount": count} if count else {"budget": {"type": "UNDER_50000"}}
    create.return_value.choices[0].message.content = json.dumps(result)
    client, _ = shopping
    response = client.post(URL, json={"inputType": source, "utterance": text})
    assert response.status_code == 201
    create.assert_awaited_once()
    data = response.json()["data"]
    saved = client.get(f"{URL}/{data['requestId']}").json()["data"]
    for item in (data, saved):
        assert item["utterance"] == text
        assert item["conditions"]["headcount"] == count
        assert item["conditions"]["budget"]["amountKrw"] == amount


def test_live_context_disambiguates_candidates():
    text = "지난번 2명 3만원 월요일, 이번 6명 5만원 수요일"
    rules = shopping_extract.extract_rules(text, date(2026, 12, 21))
    result = shopping_extract.merge_conditions(
        text,
        rules,
        '{"headcount":6,"budget":{"type":"UNDER_50000"},"date":"2026-12-23"}',
        today=date(2026, 12, 21),
    )
    assert result.headcount == 6
    assert result.budget.amountKrw == 50000
    assert result.date == date(2026, 12, 23)


@pytest.mark.parametrize(
    "text", ["땅콩 알레르기 전혀 없어", "알레르기는 전혀 없어요", "우유 알레르기 아니고"]
)
def test_negated_allergies(text):
    rules = shopping_extract.extract_rules(text, date(2026, 12, 24))
    assert rules.allergens == []
    assert shopping_extract.merge_conditions(text, rules, '{"allergens":[]}').allergens == []


def test_model_cannot_choose_an_unmentioned_week():
    today = date(2026, 12, 21)
    text = "지난번 월요일 이번 수요일"
    rules = shopping_extract.extract_rules(text, today)
    result = shopping_extract.merge_conditions(text, rules, '{"date":"2030-01-02"}', today=today)
    assert result.date is None


def test_explicit_no_allergy_keeps_exclusion():
    text = "알레르기는 없어요 땅콩은 안 먹어요"
    rules = shopping_extract.extract_rules(text, date(2026, 12, 24))
    result = shopping_extract.merge_conditions(text, rules, '{"allergens":["땅콩"]}')
    assert result.allergens == []
    assert result.excludes == ["땅콩"]
