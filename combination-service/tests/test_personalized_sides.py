import json
from copy import deepcopy
from pathlib import Path

import httpx
import pytest
from sqlalchemy import select

from app.core.config import Settings
from app.models.combination import Combination, CombinationOutbox
from app.models.generation_job import CalculatedCombination
from app.schemas.combination_detail import DetailContext
from app.schemas.combination_generation import CombinationGenerationInput
from app.services.combination_editor import combination_snapshot, edit_combination, render
from app.services.job_worker import run_one
from app.services.preference_context import PreferenceContext
from app.services.side_recommendations import explain_sides, select_sides
from app.services.side_sources import SideSource
from tests.test_generation_jobs import accept_sample, provider

pytest_plugins = ["tests.test_generation_jobs", "tests.test_preference_context",
                  "tests.test_combination_generation"]


@pytest.fixture
def generation():
    return CombinationGenerationInput.model_validate_json(
        (Path(__file__).parent / "fixtures/combination/generation_input.json").read_text(encoding="utf-8")
    )


def candidates_with_versions(generation):
    return [c.model_copy(update={
        "dictionaryVersion": "dict-1", "catalogVersion": "sample-catalog-v1",
        "attributeLabels": {"crisp": "바삭"} if c.kind == "SNACK" else {},
    }) for c in generation.sideCandidates]


def test_actual_attribute_evidence_replaces_free_text_likes(generation, preference_body):
    context = PreferenceContext.model_validate(preference_body)
    profile = generation.profile.model_copy(update={"shortLikes": ["없는 취향"], "longLikes": []})
    selected = select_sides(candidates_with_versions(generation), profile, set(), context)
    assert selected[0][1]["matchedPreferences"] == ["바삭"]
    assert selected[1][1]["matchedPreferences"] == []
    context.personalization.personalizationUnlocked = False
    selected = select_sides(candidates_with_versions(generation), profile, set(), context)
    assert all(not evidence["matchedPreferences"] for _, evidence in selected)


@pytest.mark.asyncio
async def test_unfounded_purchase_copy_is_replaced_without_second_call(generation, monkeypatch):
    calls = []
    from app.services.llm_client import OpenAILLMClient

    async def generate(self, prompt, system, schema, **kwargs):
        calls.append(json.loads(prompt))
        result = deepcopy(kwargs["mock_response"])
        for reason in result["reasons"]:
            reason["reasonMessage"] = "지난번 3번 구매한 당신의 취향이라 건강에도 좋아요."
        return result

    monkeypatch.setattr(OpenAILLMClient, "generate_json", generate)
    selected = select_sides(generation.sideCandidates, generation.profile, set())
    reasons = await explain_sides(selected, generation.profile, Settings(_env_file=None, db_password="test"))
    assert len(calls) == 1
    assert len(reasons) == 2
    assert all("구매" not in r.reasonMessage and "건강" not in r.reasonMessage for r in reasons)


@pytest.mark.asyncio
async def test_catalog_release_pages_cache_and_current_batch_join(preference_body):
    context = PreferenceContext.model_validate(preference_body)
    source = SideSource(Settings(_env_file=None, db_password="test", internal_key="test"))
    requests = []
    frozen = {
        "productId": "snack", "productVersion": "7", "departmentId": "03-간식",
        "recommendable": True, "saleStatus": "ON_SALE", "safetyInfoStatus": "COMPLETE",
        "ingredientInfoStatus": "COMPLETE", "attributeIds": ["crisp"],
        "ingredientIds": ["rice"], "allergenIds": ["EGG"], "safetyMetadataVersion": "allergen-dict-1",
    }
    product = {
        "productId": "snack", "sourceRevision": "7", "dictionaryVersion": "dict-1",
        "saleStatus": "ON_SALE", "soldOut": False, "categoryId": "snack",
        "categoryPath": ["간식", "비스킷/크래커/샌드"], "name": "쌀 크래커",
        "imageUrls": [], "price": 1000, "discountPrice": 900,
        "attributes": [{"attributeId": "crisp", "value": "바삭"},
                       {"attributeId": "invented", "value": "허위 속성"}],
        "ingredients": [{"name": "쌀"}],
    }

    def respond(request):
        assert request.headers["X-Internal-Key"] == "test"
        requests.append(request)
        if request.method == "GET":
            second = "cursor" in request.url.params
            data = {"status": "AVAILABLE", "catalogVersion": "sample-catalog-v1",
                    "manifest": {"dictionaryVersion": "dict-1"},
                    "items": [frozen] if second else [], "nextCursor": None if second else "page-2"}
        else:
            assert json.loads(request.content) == {"productIds": ["snack"]}
            data = {"items": [product], "notFoundIds": []}
        return httpx.Response(200, json={"success": True, "data": data, "error": None})

    async with httpx.AsyncClient(base_url="http://catalog", transport=httpx.MockTransport(respond)) as client:
        first = await source.pool(client, context)
        assert first[0].attributeLabels == {"crisp": "바삭"}
        assert context.evidence(first[0])[0] == ["바삭"]
        for code, allowed in (("MILK", True), ("EGG", False)):
            preference_body["safety"]["allergens"] = [
                {"allergenId": code, "dictionaryVersion": "allergen-dict-1"}]
            assert PreferenceContext.model_validate(preference_body).allows(first[0]) is allowed
        product["sourceRevision"] = "8"
        assert await source.pool(client, context) == []  # changed version cannot inherit evidence
    assert [r.method for r in requests] == ["GET", "GET", "POST", "POST"]


@pytest.mark.asyncio
async def test_worker_stores_explanations_and_slider_never_calls_sources(
    repo, generation, preference_body, monkeypatch,
):
    from app.schemas.combination_detail import CombinationUpdate, CurrentProduct
    from app.services import side_sources
    from app.services.llm_client import OpenAILLMClient

    job = accept_sample(repo)
    source = SideSource(Settings(_env_file=None, db_password="test", llm_mode="mock"))
    calls = {"preference": 0, "catalog": 0, "llm": 0}

    async def context(settings, owner):
        assert owner == "test-user"
        calls["preference"] += 1
        return PreferenceContext.model_validate(preference_body)

    async def pool(client, preference):
        calls["catalog"] += 1
        return candidates_with_versions(generation)

    async def generate(self, *args, **kwargs):
        calls["llm"] += 1
        return kwargs["mock_response"]

    monkeypatch.setattr(side_sources, "load_context", context)
    monkeypatch.setattr(source, "pool", pool)
    monkeypatch.setattr(OpenAILLMClient, "generate_json", generate)
    assert await run_one(repo, provider(), source)
    status = repo.status("test-user", job["jobId"])
    assert status["status"] == "SUCCEEDED"
    with repo.sessions() as db:
        row = db.get(Combination, status["resultId"])
        detail_context = DetailContext.model_validate(row.context)
        products = [CurrentProduct.model_validate(p) for p in row.product_reviews]
        detail = render(row.calculation, detail_context, products)
        assert [r.basis for r in detail.sideRecommendations] == ["PREFERENCE", "PAIRING"]
        assert detail.recommendationGeneration.preferenceRevision == "12"
        assert [r.addedAtLevel for r in detail.sideRecommendations] == [1, 2]
        assert detail.sliderLevel == 0 and not detail.sideItems
        assert detail.sliderLevels[0].reasonMessage is None
        assert db.get(CalculatedCombination, row.id).calculation == row.calculation
        draft = db.scalar(select(CombinationOutbox)).payload
        assert all(item["role"] == "MAIN" for item in draft["items"])
        for level in (1, 2, 0, 2):
            edited = edit_combination(db, row, CombinationUpdate(sliderLevel=level), products, row.version)
            db.commit()
            db.expire_all()
            row = db.get(Combination, row.id)
            assert edited.sliderLevel == level
            assert edited.sliderLevels[level].reasonMessage == detail.sliderLevels[level].reasonMessage
        # CMB-I01 exported to Order contains composition only, never original owner's prose.
        snapshot = combination_snapshot(db, row.id, "test-user").model_dump(mode="json")
        assert "sideRecommendations" not in snapshot
    assert not await run_one(repo, provider(), source)
    assert calls == {"preference": 1, "catalog": 1, "llm": 1}


@pytest.mark.asyncio
async def test_context_failure_does_not_publish_partial_combination(repo):
    from app.services.combination_editor import CombinationError

    class Unavailable:
        async def prepare(self, *args):
            raise CombinationError(503, "PREFERENCE_CONTEXT_UNAVAILABLE")

    job = accept_sample(repo)
    assert await run_one(repo, provider(), Unavailable())
    assert repo.status("test-user", job["jobId"])["errorCode"] == "PREFERENCE_CONTEXT_UNAVAILABLE"
    with repo.sessions() as db:
        assert db.scalar(select(Combination)) is None
        assert db.scalar(select(CombinationOutbox)) is None


@pytest.mark.asyncio
async def test_other_member_cannot_read_or_regenerate_original_reasons(
    live_generation, generation_request, monkeypatch,
):
    from app.services import combination_generation

    app, calls, _, _ = live_generation
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        created = await client.post("/internal/v1/combinations",
                                    json=generation_request.model_dump(mode="json"),
                                    headers={"X-Internal-Key": "internal-test"})
        assert created.status_code == 200

        async def forbidden(*args):
            raise AssertionError("A detail/slider route must never read preferences or generate reasons")

        monkeypatch.setattr(combination_generation, "load_context", forbidden)
        path = f"/api/v1/combinations/{generation_request.context.combinationId}"
        for method, body in [("GET", None), ("PATCH", {"sliderLevel": 1})]:
            response = await client.request(method, path, json=body,
                                            headers={"X-User-Id": "someone-else", "If-Match": "1"})
            assert response.status_code == 403
            assert response.json()["error"]["code"] == "FORBIDDEN"
        own = await client.get(path, headers={"X-User-Id": "user-1"})
        assert own.status_code == 200
        assert len(calls) == 1
