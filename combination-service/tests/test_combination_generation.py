import asyncio
import json
import os
from copy import deepcopy
from pathlib import Path
from uuid import uuid4

import httpx
import pytest
from openai import AsyncOpenAI
from pydantic import ValidationError
from sqlalchemy import create_engine
from sqlalchemy.orm import Session

from app.api.combination_details import current_products
from app.core.config import Settings
from app.core.database import Base, get_db
from app.main import create_app
from app.models.combination import Combination, CombinationGenerationCommand
from app.schemas.combination_generation import CombinationGenerationInput
from app.services import llm_client
from app.services.combination_editor import CombinationError
from app.services.combination_generation import generate_completed_combination
from app.services.side_recommendations import select_sides


@pytest.fixture
def generation_request():
    path = Path(__file__).parent / "fixtures/combination/generation_input.json"
    return CombinationGenerationInput.model_validate_json(path.read_text(encoding="utf-8"))


@pytest.mark.parametrize(("path", "limit"), [
    (("owner",), 64),
    (("context", "combinationId"), 64),
    (("context", "title"), 255),
    (("context", "situationKey"), 100),
    (("profile", "situation"), 100),
])
def test_generation_enforces_order_event_lengths(generation_request, path, limit):
    body = generation_request.model_dump()
    target = body if len(path) == 1 else body[path[0]]
    target[path[-1]] = "x" * limit
    CombinationGenerationInput.model_validate(body)
    target[path[-1]] += "x"
    with pytest.raises(ValidationError) as error:
        CombinationGenerationInput.model_validate(body)
    assert error.value.errors()[0]["loc"] == path


@pytest.fixture
async def live_generation(engine, generation_request, monkeypatch):
    calls = []
    control = {"case": "success"}

    async def openai_response(request):
        body = json.loads(request.content)
        calls.append(body)
        # Yield to exercise simultaneous retries while the reservation transaction is open.
        await asyncio.sleep(0.01)
        if control["case"] == "timeout":
            raise httpx.ReadTimeout("test timeout")
        if control["case"] == "server-error":
            return httpx.Response(500, json={"error": {"message": "private"}})
        selected = json.loads(body["input"])["selected"]
        reasons = [{
            "itemId": row["itemId"], "kind": row["kind"],
            "reasonMessage": f"{row['name']}은 " + (
                "선호하신 바삭한 식감에 맞아 추천했어요." if row["matchedPreferences"] else
                "주먹밥과 함께 소풍에서 마시기 좋아 추천했어요."),
            "basis": "PREFERENCE" if row["matchedPreferences"] else "PAIRING",
            "matchedPreferences": row["matchedPreferences"],
        } for row in selected]
        if control["case"] == "invented":
            reasons[0]["itemId"] = "invented-product"
        if control["case"] == "missing":
            reasons.pop()
        if control["case"] == "invented-preference":
            reasons[-1]["basis"] = "PREFERENCE"
            reasons[-1]["matchedPreferences"] = ["없는 취향"]
        content = [{"type": "output_text", "annotations": [],
                    "text": json.dumps({"reasons": reasons}, ensure_ascii=False)}]
        if control["case"] == "refusal":
            content = [{"type": "refusal", "refusal": "cannot generate"}]
        return httpx.Response(200, json={
            "id": "resp_test", "object": "response", "created_at": 0,
            "status": "incomplete" if control["case"] == "incomplete" else "completed",
            "model": body["model"], "output": [{
                "id": "msg_test", "type": "message", "status": "completed",
                "role": "assistant", "content": content,
            }],
        })

    clients = []

    def new_client(**kwargs):
        sdk = AsyncOpenAI(api_key="test-only", base_url="http://openai.test/v1",
                          http_client=httpx.AsyncClient(transport=httpx.MockTransport(openai_response)))
        clients.append(sdk)
        return sdk

    monkeypatch.setattr(llm_client, "AsyncOpenAI", new_client)
    settings = Settings(_env_file=None, db_password="test-only", llm_mode="live", trust_gateway=True,
                        openai_api_key="test-only", internal_key="internal-test",
                        openai_recommendation_model="gpt-5.4-mini")
    app = create_app(settings)

    def database():
        with Session(engine) as db:
            yield db

    class Products:
        async def current(self, context, owner, reviews):
            return generation_request.mainProducts + [
                c.product for c in generation_request.sideCandidates
            ]

    app.dependency_overrides[get_db] = database
    app.dependency_overrides[current_products] = Products
    yield app, calls, control, settings
    for sdk in clients:
        await sdk.close()


@pytest.mark.asyncio
async def test_public_result_rejects_headers_without_gateway_trust(live_generation, generation_request):
    app, calls, _, settings = live_generation
    app.state.settings = settings.model_copy(update={"trust_gateway": False})
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as c:
        generated = await c.post(
            "/internal/v1/combinations", json=generation_request.model_dump(mode="json"),
            headers={"X-Internal-Key": "internal-test"},
        )
        assert generated.status_code == 200
        path = f"/api/v1/combinations/{generation_request.context.combinationId}"
        headers = {"X-User-Id": "user-1", "If-Match": "1"}
        detail = await c.get(path, headers=headers)
        changed = await c.patch(path, headers=headers, json={"sliderLevel": 1})
        assert detail.status_code == changed.status_code == 401
        assert detail.json()["error"] == {
            "code": "UNAUTHORIZED", "message": "로그인이 필요합니다.",
        }
        assert changed.json()["error"]["code"] == "UNAUTHORIZED"
    assert len(calls) == 1


@pytest.mark.asyncio
async def test_real_sdk_batch_then_fe_slider_without_recalling_llm(live_generation, generation_request):
    app, calls, _, _ = live_generation
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as c:
        body = generation_request.model_dump(mode="json")
        first = await c.post("/internal/v1/combinations", json=body,
                             headers={"X-Internal-Key": "internal-test"})
        assert first.status_code == 200, first.text
        initial = first.json()["data"]
        assert initial["sliderLevel"] == 0 and initial["totalAmount"] == 7500
        assert len(initial["excludedItems"]) == 2 and initial["sideItems"] == []
        assert [r["kind"] for r in initial["sideRecommendations"]] == ["SNACK", "DRINK"]
        assert [r["addedAtLevel"] for r in initial["sideRecommendations"]] == [1, 2]
        assert [s["totalAmount"] for s in initial["sliderLevels"]] == [7500, 8000, 8800]
        assert initial["recommendationGeneration"]["provider"] == "OPENAI"
        assert initial["recommendationGeneration"]["model"] == "gpt-5.4-mini"
        assert len(calls) == 1
        assert calls[0]["model"] == "gpt-5.4-mini" and calls[0]["store"] is False
        assert calls[0]["text"]["format"]["strict"] is True
        assert "주먹밥" in calls[0]["input"] and "바삭" in calls[0]["input"]
        repeated = await c.post("/internal/v1/combinations", json=body,
                                headers={"X-Internal-Key": "internal-test"})
        assert repeated.json() == first.json()
        path = f"/api/v1/combinations/{generation_request.context.combinationId}"
        for version, level, amount in [(1, 1, 8000), (2, 2, 8800), (3, 0, 7500)]:
            changed = await c.patch(path, headers={
                "X-User-Id": "user-1", "If-Match": str(version),
            }, json={
                "sliderLevel": level, "title": "변경한 이름",
            })
            assert changed.status_code == 200
            result = changed.json()["data"]
            assert result["totalAmount"] == amount
            assert result["sliderLevel"] == level
            assert result["version"] == version + 1
            detail = (await c.get(path, headers={"X-User-Id": "user-1"})).json()["data"]
            assert detail["mainItems"] == initial["mainItems"]
            assert detail["sideRecommendations"] == initial["sideRecommendations"]
        assert len(calls) == 1


@pytest.mark.asyncio
async def test_simultaneous_retries_only_call_once(live_generation, generation_request):
    app, calls, _, _ = live_generation
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as c:
        responses = await asyncio.gather(*[
            c.post("/internal/v1/combinations", json=generation_request.model_dump(mode="json"),
                   headers={"X-Internal-Key": "internal-test"}) for _ in range(2)
        ])
        assert [r.status_code for r in responses] == [200, 200]
        assert responses[0].json() == responses[1].json()
    assert len(calls) == 1


@pytest.mark.asyncio
@pytest.mark.parametrize("case", ["invented", "missing", "invented-preference", "refusal",
                                  "incomplete", "timeout", "server-error"])
async def test_bad_llm_results_are_not_saved_or_retried(live_generation, generation_request, engine, case):
    app, calls, control, _ = live_generation
    control["case"] = case
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as c:
        response = await c.post("/internal/v1/combinations", json=generation_request.model_dump(mode="json"),
                                headers={"X-Internal-Key": "internal-test"})
    assert response.status_code == 502, response.text
    assert response.json()["error"]["code"] == "RECOMMENDATION_GENERATION_FAILED"
    assert len(calls) == 1
    with Session(engine) as db:
        assert db.get(Combination, generation_request.context.combinationId) is None
        assert db.get(CombinationGenerationCommand, generation_request.context.combinationId) is None


@pytest.mark.asyncio
async def test_private_generation_auth_and_conflicting_replay(live_generation, generation_request):
    app, calls, _, _ = live_generation
    body = generation_request.model_dump(mode="json")
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as c:
        assert (await c.post("/internal/v1/combinations", json=body)).status_code == 401
        assert len(calls) == 0
        assert (await c.post("/internal/v1/combinations", json=body,
                            headers={"X-Internal-Key": "internal-test"})).status_code == 200
        body["profile"]["situation"] = "다른 상황"
        assert (await c.post("/internal/v1/combinations", json=body,
                            headers={"X-Internal-Key": "internal-test"})).status_code == 409
    assert len(calls) == 1


@pytest.mark.asyncio
async def test_mock_is_explicit_and_does_not_use_openai(engine, generation_request, monkeypatch):
    def forbidden(**kwargs):
        raise AssertionError("Unexpected network")

    monkeypatch.setattr(llm_client, "AsyncOpenAI", forbidden)
    settings = Settings(_env_file=None, db_password="test-only", llm_mode="mock")
    with Session(engine) as db:
        row = await generate_completed_combination(db, generation_request, settings)
        assert row.context["recommendationGeneration"]["provider"] == "MOCK"
        assert len(row.context["sideRecommendations"]) == 2
        assert row.calculation["knownSubtotal"] == row.calculation["totalAmount"] == 8800
        db.rollback()


@pytest.mark.parametrize("change", ["sold-out", "unknown-price", "allergy", "unverified", "exclusion"])
def test_ineligible_candidates_are_never_selected(generation_request, change):
    request = generation_request.model_dump(mode="json")
    product = request["sideCandidates"][0]["product"]
    if change == "sold-out":
        product.update(saleStatus="SOLD_OUT", soldOut=True)
    elif change == "unknown-price":
        product["discountPrice"] = None
    elif change == "allergy":
        request["sideCandidates"][0]["allergenCodes"] = ["MILK"]
        request["profile"]["allergyCodes"] = ["MILK"]
    elif change == "unverified":
        product["allergyChecked"] = False
    else:
        request["profile"]["exclusions"] = ["크래커"]
    request = CombinationGenerationInput.model_validate(request)
    with pytest.raises(CombinationError, match="SIDE_CANDIDATES_INSUFFICIENT"):
        select_sides(request.sideCandidates, request.profile, set())


def test_lab_pairing_preference_and_multiple_snack_order(generation_request):
    request = generation_request.model_dump(mode="json")
    extra = deepcopy(request["sideCandidates"][0])
    extra["product"].update(productId="0003002", name="가상 기본 젤리", discountPrice=100)
    extra["categoryLeaf"] = "젤리"
    request["sideCandidates"].append(extra)
    request["profile"]["snackCount"] = 2
    request = CombinationGenerationInput.model_validate(request)
    selected = select_sides(request.sideCandidates, request.profile, set())
    assert [c.product.productId for c, _ in selected] == ["0003001", "0003002", "0004001"]
    assert selected[0][1]["matchedPreferences"] == ["바삭"]
    assert selected[1][1]["matchedPreferences"] == []


@pytest.mark.asyncio
async def test_multiple_snacks_are_included_one_at_a_time(live_generation, generation_request):
    app, calls, _, _ = live_generation
    extra = generation_request.sideCandidates[0].model_copy(update={
        "product": generation_request.sideCandidates[0].product.model_copy(update={
            "productId": "0003002", "name": "가상 젤리", "discountPrice": 200,
        }), "categoryLeaf": "젤리",
    })
    generation_request.sideCandidates.append(extra)
    request = generation_request.model_copy(update={
        "profile": generation_request.profile.model_copy(update={"snackCount": 2}),
    })
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as c:
        response = await c.post("/internal/v1/combinations", json=request.model_dump(mode="json"),
                                headers={"X-Internal-Key": "internal-test"})
        assert response.status_code == 200, response.text
        data = response.json()["data"]
        assert [r["kind"] for r in data["sideRecommendations"]] == ["SNACK", "SNACK", "DRINK"]
        assert [r["addedAtLevel"] for r in data["sideRecommendations"]] == [1, 2, 3]
        assert [s["totalAmount"] for s in data["sliderLevels"]] == [7500, 8000, 8200, 9000]
        assert len(calls) == 1


@pytest.mark.asyncio
async def test_failed_generation_can_retry_after_rollback(live_generation, generation_request):
    app, calls, control, _ = live_generation
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as c:
        body = generation_request.model_dump(mode="json")
        control["case"] = "timeout"
        failed = await c.post("/internal/v1/combinations", json=body,
                              headers={"X-Internal-Key": "internal-test"})
        assert failed.status_code == 502
        control["case"] = "success"
        succeeded = await c.post("/internal/v1/combinations", json=body,
                                 headers={"X-Internal-Key": "internal-test"})
        assert succeeded.status_code == 200
        assert len(calls) == 2  # One failed attempt, then one successful initial generation.


@pytest.mark.asyncio
async def test_main_only_does_not_claim_llm_generation(engine, generation_request, monkeypatch):
    def forbidden(**kwargs):
        raise AssertionError("Unexpected OpenAI call")

    monkeypatch.setattr(llm_client, "AsyncOpenAI", forbidden)
    request = generation_request.model_copy(update={
        "profile": generation_request.profile.model_copy(update={"snackCount": 0, "drinkCount": 0}),
    })
    settings = Settings(_env_file=None, db_password="test-only", llm_mode="live", openai_api_key="test-only")
    with Session(engine) as db:
        row = await generate_completed_combination(db, request, settings)
        assert row.context["sideRecommendations"] == []
        assert row.context["recommendationGeneration"] is None
        db.rollback()


@pytest.mark.asyncio
async def test_generation_persists_category_ids_for_main_and_side_items(engine, generation_request):
    request = generation_request.model_copy(
        update={
            "mainProducts": [
                p.model_copy(update={"categoryId": "cat-main-" + p.productId})
                for p in generation_request.mainProducts
            ],
            "sideCandidates": [
                c.model_copy(update={"categoryId": "cat-side-" + c.product.productId})
                for c in generation_request.sideCandidates
            ],
        }
    )
    settings = Settings(_env_file=None, db_password="test-only", llm_mode="mock")
    with Session(engine) as db:
        row = await generate_completed_combination(db, request, settings)
        calc_by_pid = {item["productId"]: item for item in row.calculation["items"]}
        assert calc_by_pid["0001002"]["categoryId"] == "cat-main-0001002"
        assert calc_by_pid["0002001"]["categoryId"] == "cat-main-0002001"
        assert calc_by_pid["0003001"]["categoryId"] == "cat-side-0003001"
        assert calc_by_pid["0004001"]["categoryId"] == "cat-side-0004001"
        review_by_pid = {r["productId"]: r for r in row.product_reviews}
        assert review_by_pid["0001002"]["categoryId"] == "cat-main-0001002"
        assert review_by_pid["0003001"]["categoryId"] == "cat-side-0003001"
        db.rollback()


@pytest.mark.asyncio
async def test_postgresql_generation_retries_return_existing_result(generation_request):
    url = os.getenv("COMBINATION_TEST_POSTGRES_URL")
    if not url:
        pytest.skip("COMBINATION_TEST_POSTGRES_URL not configured")
    pg_engine = create_engine(
        url,
        connect_args={"options": "-csearch_path=combination"},
        pool_pre_ping=True,
    )
    Base.metadata.create_all(pg_engine)
    settings = Settings(
        _env_file=None,
        db_password="test-only",
        llm_mode="mock",
    )
    request = generation_request.model_copy(update={
        "context": generation_request.context.model_copy(
            update={"combinationId": "pg-" + str(uuid4())}
        )
    })
    try:
        with Session(pg_engine) as db:
            first = await generate_completed_combination(db, request, settings)
            db.commit()
            first_id = first.id
        with Session(pg_engine) as db:
            repeated = await generate_completed_combination(db, request, settings)
            db.rollback()
            assert repeated.id == first_id
    finally:
        pg_engine.dispose()
