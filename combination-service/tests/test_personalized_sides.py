import asyncio
import json
from copy import deepcopy
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest
from sqlalchemy import select

from app.core.config import Settings
from app.core.metrics import AI_FALLBACKS_TOTAL
from app.models.combination import Combination, CombinationOutbox
from app.models.generation_job import CalculatedCombination
from app.models.shopping import AiCallLog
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
    # Liking a size, pack count or storage type is neither a reason nor a score.
    preference_body["generalPreference"]["attributeWeights"] += [
        {"attributeId": key, "weight": "0.9"} for key in ("size", "pack", "keep")]
    context = PreferenceContext.model_validate(preference_body)
    source = SideSource(Settings(_env_file=None, db_password="test", internal_key="test"))
    requests = []
    frozen = {
        "productId": "snack", "productVersion": "7", "departmentId": "03-간식",
        "recommendable": True, "saleStatus": "ON_SALE", "safetyInfoStatus": "COMPLETE",
        "ingredientInfoStatus": "COMPLETE", "attributeIds": ["crisp", "size", "pack", "keep"],
        "ingredientIds": ["rice"], "allergenIds": ["EGG"], "safetyMetadataVersion": "allergen-dict-1",
    }
    product = {
        "productId": "snack", "sourceRevision": "7", "dictionaryVersion": "dict-1",
        "saleStatus": "ON_SALE", "soldOut": False, "categoryId": "snack",
        "categoryPath": ["간식", "비스킷/크래커/샌드"], "name": "쌀 크래커",
        "imageUrls": [], "price": 1000, "discountPrice": 900,
        "attributes": [{"attributeId": "crisp", "kind": "taste", "value": "바삭"},
                       {"attributeId": "size", "kind": "volume", "value": "330mL"},
                       {"attributeId": "pack", "kind": "count", "value": "6개입"},
                       {"attributeId": "keep", "kind": "storage", "value": "실온"},
                       {"attributeId": "invented", "kind": "taste", "value": "허위 속성"}],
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
        assert context.evidence(first[0]) == (["바삭"], pytest.approx(0.4 * 8))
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
        assert all(review["allergyNames"] == [] for review in row.product_reviews)
        assert all(r.item.allergyNames == [] for r in detail.sideRecommendations)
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
@pytest.mark.parametrize("failure", ["preference", "unexpected", "hang"])
async def test_side_failure_still_saves_the_main_combination(repo, preferences, monkeypatch, failure):
    from app.services.combination_editor import CombinationError

    class Unavailable:
        async def preference(self, claim):
            return preferences

        async def prepare(self, *args):
            if failure == "hang":
                await asyncio.sleep(30)
            if failure == "unexpected":
                raise KeyError("private value")
            raise CombinationError(503, "PREFERENCE_CONTEXT_UNAVAILABLE")

    if failure == "hang":
        monkeypatch.setattr("app.services.job_worker.EXECUTION_TIMEOUT_SECONDS", 1)
    job = accept_sample(repo)
    assert await run_one(repo, provider(), Unavailable())
    status = repo.status("test-user", job["jobId"])
    assert status["status"] == "SUCCEEDED" and status["errorCode"] is None
    with repo.sessions() as db:
        row = db.scalar(select(Combination))
        assert row.calculation["totalAmount"] == 7500
        assert row.context["sideRecommendations"] == []
        assert row.context["recommendationGeneration"] is None
        assert [level["level"] for level in row.context["sliderLevels"]] == [0]
        assert len(db.scalars(select(CombinationOutbox)).all()) == 1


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


NAME = "가상 바삭 크래커"
WISH, CRISP = "찜한 상품", "바삭한 식감"


async def explain_one(generation, monkeypatch, matched, change, *, recipe="가상 주먹밥", labels=None):
    """Run the real checker on one selected snack, with `change` applied to the model answer."""
    from app.services.llm_client import OpenAILLMClient

    calls = []

    async def generate(self, *args, **kwargs):
        calls.append(1)
        result = deepcopy(kwargs["mock_response"])
        calls.append(result["reasons"][0]["reasonMessage"])
        change(result["reasons"])
        return result

    monkeypatch.setattr(OpenAILLMClient, "generate_json", generate)
    profile = generation.profile.model_copy(update={"recipeNames": [recipe]})
    selected = [(candidate.model_copy(update={"attributeLabels": labels or {}}),
                 {"matchedPreferences": matched if candidate.kind == "SNACK" else [],
                  "pairingEvidence": ["도시락에 곁들이기 쉬운 간식"], "expectedSides": []})
                for candidate in generation.sideCandidates]
    reasons = await explain_sides(selected, profile, Settings(_env_file=None, db_password="test"))
    assert calls.count(1) == 1  # never asks the model again
    assert [r.kind for r in reasons] == ["SNACK", "DRINK"]
    assert reasons[0].matchedPreferences == matched
    return reasons[0].reasonMessage, calls[1]


@pytest.mark.asyncio
@pytest.mark.parametrize(("matched", "message"), [
    # Purchase, history, frequency and health are never evidence, whatever else matched.
    ([], f"{NAME}를 지난번에 사셨어요. 소풍 도시락에 어울려요."),
    ([WISH], f"찜하신 {NAME}, 전에 구입하신 상품이에요."),
    ([CRISP], f"평소 드시던 바삭한 식감의 {NAME}예요."),
    ([CRISP], f"바삭한 식감의 {NAME}를 세 번 고르셨어요."),
    ([WISH, CRISP], f"찜하신 {NAME}는 바삭한 식감이라 건강에 좋아요."),
    # A wish needs wish evidence.
    ([], f"찜하신 {NAME}, 소풍 도시락에 어울려요."),
    ([CRISP], f"찜하신 {NAME}, 바삭한 식감이에요."),
    ([CRISP], f"담아 두신 {NAME}, 바삭한 식감이에요."),
    # A taste needs attribute evidence; a wish alone does not prove one.
    ([], f"취향에 맞는 {NAME}, 소풍 도시락에 어울려요."),
    ([], f"좋아하시는 {NAME}, 소풍 도시락에 어울려요."),
    ([WISH], f"찜하신 {NAME}, 선호하시는 맛이에요."),
    ([CRISP], f"선호하시는 바삭한 식감과 단맛의 {NAME}예요."),
    # Size, pack count and storage are not reasons.
    ([], f"{NAME}, 소풍에 들고 가기 좋은 용량이에요."),
    ([CRISP], f"바삭한 식감의 {NAME}, 6개입이라 넉넉해요."),
    ([WISH], f"찜해 두신 {NAME}, 실온에 두고 드세요."),
    # What a product contains or lacks, nutrition, popularity and price are not in the input.
    ([], f"우유가 들어 있지 않은 {NAME}, 소풍 도시락에 어울려요."),
    ([], f"우유 없는 {NAME}, 소풍 도시락에 어울려요."),
    ([], f"계란을 넣지 않은 {NAME}, 소풍 도시락에 어울려요."),
    ([], f"우유가 든 {NAME}, 소풍 도시락에 어울려요."),
    ([], f"비건도 먹을 수 있는 {NAME}, 소풍 도시락에 어울려요."),
    ([WISH], f"찜하신 {NAME}, 글루텐프리 상품이에요."),
    ([CRISP], f"바삭한 식감의 {NAME}, 혈당이 오르지 않아요."),
    ([], f"소풍 도시락에 가장 많이 팔린 {NAME}예요."),
    ([], f"소풍 도시락에 인기 있는 {NAME}, 저렴해요."),
    (["단백질"], f"단백질 상품을 좋아하시는 회원님께 맞는 {NAME}, 단백질이 풍부해요."),
    (["비건 표기"], f"비건 표기 상품인 {NAME}, 비건도 안심하세요."),
    # Unknown words are refused, however the claim is phrased.
    ([], f"주먹밥과 우유를 사용하지 않은 {NAME}가 잘 맞아요."),
    ([], f"주먹밥에는 회원님이 사 보신 {NAME}가 잘 어울려요."),
    ([], f"주먹밥과 하트를 눌러 두신 {NAME}를 곁들여 보세요."),
    ([], f"주먹밥에 회원님께 맞는 {NAME}를 곁들여 보세요."),
    ([], f"회원님이 드신 {NAME}는 주먹밥과 잘 어울려요."),
    ([], f"달콤한 {NAME}를 주먹밥에 곁들여 보세요."),
    ([], f"주먹밥에 곁들이기 좋은 {NAME}, 아이도 먹을 수 있어요."),
    ([WISH], f"찜해 두신 주먹밥에 {NAME}를 곁들여 보세요."),
    ([WISH], f"찜해 두신 {NAME}, 달콤한 걸 좋아하시는 회원님께 맞아요."),
    ([CRISP], f"바삭한 식감을 좋아하시는 분들이 고른 {NAME}예요."),
    (["비건 표기"], f"비건도 드시기 좋은 {NAME}, 비건 표기 상품이에요."),
    # A word of the dish must not describe the product.
    ([], f"주먹밥 {NAME}를 곁들여 보세요."),
    # A list of names is no reason.
    ([], f"주먹밥, {NAME}"),
    ([], f"소풍 도시락, {NAME}예요."),
    # The reason itself is missing.
    ([], f"{NAME}를 추천해요."),
    ([], "   "),
    ([WISH], f"{NAME}, 소풍 도시락에 어울려요."),
    ([CRISP], f"{NAME}를 선호하실 것 같아요."),
    ([WISH, CRISP], f"찜해 두신 {NAME}예요."),
    ([], "소풍 도시락에 어울리는 크래커예요."),
])
async def test_claims_without_their_own_evidence_use_the_local_sentence(
    generation, monkeypatch, matched, message,
):
    def change(reasons):
        reasons[0]["reasonMessage"] = message

    shown, local = await explain_one(generation, monkeypatch, matched, change,
                                     labels={"crisp": CRISP, "sweet": "단맛"})
    assert shown == local != message


@pytest.mark.asyncio
@pytest.mark.parametrize(("matched", "recipe", "message"), [
    ([], "가상 주먹밥", f"소풍에서 주먹밥과 함께 먹기 좋은 {NAME}예요."),
    ([WISH], "가상 주먹밥", f"찜해 두신 {NAME}를 주먹밥과 함께 준비해 보세요."),
    ([CRISP], "가상 주먹밥", f"선호하시는 바삭한 식감의 {NAME}, 오늘 도시락에 잘 어울려요."),
    ([WISH, CRISP], "가상 주먹밥", f"찜하신 {NAME}는 좋아하시는 바삭한 식감이라 잘 맞아요."),
    # The brand is already in the name; naming one matched attribute is enough.
    (["가상", CRISP], "가상 주먹밥", f"선호하시는 바삭한 식감의 {NAME}, 도시락에 잘 어울려요."),
    # A label on the product may be said when it is the matched attribute.
    (["비건 표기"], "가상 주먹밥", f"비건 표기 상품을 좋아하시는 회원님께 맞는 {NAME}예요."),
    ([], "가상 주먹밥", f"소풍 도시락과 함께 가볍게 즐기기 좋은 {NAME}입니다. 주먹밥에 곁들여 보세요!"),
    (["달콤", "오리온"], "가상 주먹밥", f"달콤한 맛을 좋아하시는 회원님께 어울리는 {NAME}, 식사 뒤에 드세요."),
    # "찜" in a dish name is not a wishlist claim.
    ([], "가상 갈비찜", f"가상 갈비찜을 드신 뒤 곁들이기 쉬운 {NAME}예요."),
])
async def test_grounded_model_sentences_are_kept(generation, monkeypatch, matched, recipe, message):
    def change(reasons):
        reasons[0]["reasonMessage"] = message

    shown, _ = await explain_one(generation, monkeypatch, matched, change, recipe=recipe)
    assert shown == message


@pytest.mark.asyncio
async def test_dish_name_does_not_count_as_wish_wording(generation, monkeypatch):
    def change(reasons):
        reasons[0]["reasonMessage"] = f"가상 갈비찜에 어울리는 {NAME}예요."

    shown, local = await explain_one(generation, monkeypatch, [WISH], change, recipe="가상 갈비찜")
    assert shown == local


@pytest.mark.asyncio
@pytest.mark.parametrize("change", [
    lambda reasons: reasons.pop(0),
    lambda reasons: reasons[0].update(basis="PAIRING", matchedPreferences=[]),
    lambda reasons: reasons[0].update(matchedPreferences=[CRISP, "없는 취향"]),
])
async def test_missing_item_or_wrong_evidence_falls_back_for_that_item(generation, monkeypatch, change):
    shown, local = await explain_one(generation, monkeypatch, [CRISP], change)
    assert shown == local


@pytest.mark.parametrize(("matched", "expected"), [
    ([], f"{NAME}, 떡볶이에 곁들여 보세요. 식사와 곁들이는 음료입니다."),
    ([WISH], f"{NAME}, 떡볶이에 곁들여 보세요. 찜해 두신 상품이에요."),
    (["달콤"], f"{NAME}, 떡볶이에 곁들여 보세요. 달콤한 걸 좋아하시는 회원님께 맞는 상품이에요."),
    (["오리온", "달콤", "고소"],
     f"{NAME}, 떡볶이에 곁들여 보세요. 달콤하고 고소한 걸 좋아하시는 회원님께 맞는 상품이에요."),
    (["딸기"], f"{NAME}, 떡볶이에 곁들여 보세요. 딸기 상품을 좋아하시는 회원님께 맞는 상품이에요."),
    (["유기농", "유기농 표기", "어린이"],
     f"{NAME}, 떡볶이에 곁들여 보세요. 유기농, 어린이 상품을 좋아하시는 회원님께 맞는 상품이에요."),
    ([WISH, "달콤"], (f"{NAME}, 떡볶이에 곁들여 보세요. "
                     "찜해 두신 상품이고, 달콤한 걸 좋아하시는 회원님께도 잘 맞아요.")),
])
def test_local_sentence_reads_naturally_and_passes_the_same_check(matched, expected):
    from app.services.side_recommendations import DraftReason, _fallback, _problem

    evidence = {"matchedPreferences": matched, "pairingEvidence": ["식사와 곁들이는 음료"]}
    message = _fallback(NAME, evidence, "떡볶이")
    assert message == expected
    row = {"itemId": "side-1", "kind": "DRINK", "name": NAME, "category": "생수", **evidence}
    draft = DraftReason(itemId="side-1", kind="DRINK", reasonMessage=message,
                        basis="PREFERENCE" if matched else "PAIRING", matchedPreferences=matched)
    assert _problem(draft, row, {"recipeNames": ["떡볶이"], "situation": "저녁"}) is None


def side_claim(excludes=(), allergens=()):
    """A job whose "avoid" is built like a real one from the words of the sentence."""
    from app.services.allergens import label_codes
    from app.services.generation_data import GenerationData

    said, codes = GenerationData._in_names(frozenset(excludes), frozenset(allergens))
    return SimpleNamespace(owner_id="user-1", job_id="job-1", snapshot={
        "eventContext": {"situationKey": "소풍 도시락", "title": "가상 주먹밥"},
        "calculationInput": {"avoid": {
            "allergenCodes": sorted(label_codes(excludes, allergens)),
            "terms": sorted(said), "nameCodes": sorted(codes),
        }},
    })


@pytest.fixture
def preferences(preference_body):
    return PreferenceContext.model_validate(preference_body)


@pytest.fixture
def prepared(generation, monkeypatch):
    """SideSource with a fixed pool: a butter cookie, a chocolate snack labelled MILK, and a jelly."""
    def snack(product_id, name, ingredients, allergens):
        base = candidates_with_versions(generation)[0]
        return base.model_copy(update={
            "product": base.product.model_copy(update={"productId": product_id, "name": name}),
            "ingredientNames": ingredients, "allergenCodes": allergens, "attributeLabels": {}})

    snacks = [snack("s1", "가상 버터 쿠키", [], ["MILK", "EGG"]),
              snack("s2", "가상 초코 과자", [], ["MILK"]),
              snack("s3", "가상 딸기 젤리", ["딸기"], ["PEACH"])]

    async def pool(client, preference):
        return snacks

    def build(record=None, **settings):
        source = SideSource(Settings(_env_file=None, db_password="test", **settings), record)
        monkeypatch.setattr(source, "pool", pool)
        return source

    return build


@pytest.mark.asyncio
@pytest.mark.parametrize(("excludes", "allergens", "expected"), [
    ((), (), "s1"),
    (("비건",), (), "s3"),
    (("우유",), (), "s3"),
    (("유제품",), (), "s3"),
    ((), ("우유",), "s3"),
    (("계란",), (), "s2"),
    (("딸기", "우유"), (), None),
])
async def test_sentence_exclusions_apply_to_sides_like_the_main(
    prepared, preferences, excludes, allergens, expected,
):
    result = await prepared().prepare(side_claim(excludes, allergens), {"items": []}, preferences)
    assert [c.product.productId for c, _ in result.selected] == ([expected] if expected else [])


def fake_openai(monkeypatch, respond):
    from app.services import llm_client

    async def create(**kwargs):
        return respond(kwargs)

    async def close():
        pass

    responses = SimpleNamespace(create=create)
    sdk = SimpleNamespace(with_options=lambda **kwargs: SimpleNamespace(responses=responses), close=close)
    monkeypatch.setattr(llm_client, "AsyncOpenAI", lambda **kwargs: sdk)


LIVE = {"llm_mode": "live", "openai_api_key": "test-only", "openai_model": "test-model",
        "openai_recommendation_model": None, "openai_extract_model": None,
        "extract_input_usd_per_million": 1.0, "extract_output_usd_per_million": 10.0}


@pytest.mark.asyncio
@pytest.mark.parametrize("case", ["ok", "refused", "timeout"])
async def test_live_call_is_logged_and_failure_uses_local_sentences(prepared, preferences, repo, monkeypatch, case):
    from openai import APITimeoutError

    message = "소풍 도시락 뒤에 먹기 좋은 가상 버터 쿠키예요."

    def respond(kwargs):
        if case == "timeout":
            raise APITimeoutError(request=httpx.Request("POST", "http://openai.test"))
        return SimpleNamespace(
            status="completed" if case == "ok" else "incomplete",
            usage=SimpleNamespace(input_tokens=1000, output_tokens=100),
            output_text=json.dumps({"reasons": [{
                "itemId": "side-s1", "kind": "SNACK", "reasonMessage": message,
                "basis": "PAIRING", "matchedPreferences": []}]}))

    fake_openai(monkeypatch, respond)

    def replaced():
        return sum(sample.value for metric in AI_FALLBACKS_TOTAL.collect() for sample in metric.samples
                   if sample.name.endswith("_total") and sample.labels["stage"] == "side_reasons")

    before = replaced()
    result = await prepared(repo.record_ai_call, **LIVE).prepare(side_claim(), {"items": []}, preferences)
    assert replaced() == before + (case != "ok")
    if case == "ok":
        assert result.reasons[0].reasonMessage == message
        assert result.generation.provider == "OPENAI"
    else:
        assert result.reasons[0].reasonMessage.startswith("가상 버터 쿠키, 가상 주먹밥에 곁들여 보세요.")
        assert result.generation.provider == "MOCK"  # not model output
    with repo.sessions() as db:
        call = db.scalars(select(AiCallLog)).one()
    assert (call.model, call.status) == (
        "test-model", {"ok": "SUCCESS", "refused": "ERROR", "timeout": "TIMEOUT"}[case])
    assert call.latency_ms >= 0
    if case == "timeout":
        assert call.input_tokens is call.output_tokens is call.cost_usd is None
    else:
        assert (call.input_tokens, call.output_tokens) == (1000, 100)
        assert call.cost_usd == pytest.approx(0.002)


@pytest.mark.asyncio
async def test_mock_mode_logs_no_ai_call_and_another_model_has_no_cost(prepared, preferences, repo, monkeypatch):
    await prepared(repo.record_ai_call, llm_mode="mock").prepare(side_claim(), {"items": []}, preferences)
    with repo.sessions() as db:
        assert db.scalars(select(AiCallLog)).all() == []
    fake_openai(monkeypatch, lambda kwargs: SimpleNamespace(
        status="incomplete", output_text="", usage=SimpleNamespace(input_tokens=5, output_tokens=5)))
    settings = {**LIVE, "openai_recommendation_model": "another-model"}
    await prepared(repo.record_ai_call, **settings).prepare(side_claim(), {"items": []}, preferences)
    with repo.sessions() as db:
        assert db.scalars(select(AiCallLog)).one().cost_usd is None


@pytest.mark.asyncio
async def test_call_stopped_by_the_job_limit_is_logged_as_canceled(prepared, preferences, repo, monkeypatch):
    from app.services import llm_client

    async def create(**kwargs):
        await asyncio.sleep(30)

    fake_openai(monkeypatch, None)
    sdk = llm_client.AsyncOpenAI()
    sdk.with_options = lambda **kwargs: SimpleNamespace(responses=SimpleNamespace(create=create))
    with pytest.raises(TimeoutError):
        async with asyncio.timeout(0.2):
            await prepared(repo.record_ai_call, **LIVE).prepare(side_claim(), {"items": []}, preferences)
    with repo.sessions() as db:
        assert db.scalars(select(AiCallLog)).one().status == "CANCELED"


@pytest.mark.asyncio
async def test_sides_that_cannot_be_stored_still_save_the_main(repo, generation, preferences):
    """The stored composition allows product IDs of up to 64 characters."""
    from app.services.side_sources import PreparedSides

    class Broken:
        async def preference(self, claim):
            return preferences

        async def prepare(self, claim, result, preference):
            candidate = candidates_with_versions(generation)[0]
            evidence = {"matchedPreferences": [], "pairingEvidence": ["간식"], "expectedSides": []}
            broken = candidate.model_copy(update={"product": candidate.product.model_copy(
                update={"productId": "x" * 65})})
            return PreparedSides([(broken, evidence)], [], None)

    job = accept_sample(repo)
    assert await run_one(repo, provider(), Broken())
    assert repo.status("test-user", job["jobId"])["status"] == "SUCCEEDED"
    with repo.sessions() as db:
        row = db.scalars(select(Combination)).one()
        assert row.calculation["totalAmount"] == 7500 and row.context["sideRecommendations"] == []
        assert len(db.scalars(select(CombinationOutbox)).all()) == 1


def test_ai_call_log_failure_is_not_raised(repo):
    repo.record_ai_call({"unknown_column": 1})


@pytest.mark.asyncio
async def test_liked_size_does_not_decide_which_products_reach_the_batch(preference_body):
    """More products than one batch: only the taste may move a product into the first 200."""
    preference_body["generalPreference"]["attributeWeights"] = [
        {"attributeId": "size", "weight": "0.9"}, {"attributeId": "crisp", "weight": "0.1"}]
    context = PreferenceContext.model_validate(preference_body)
    source = SideSource(Settings(_env_file=None, db_password="test", internal_key="test"))
    kinds = {"size": "volume", "crisp": "taste"}
    rows = [{
        "productId": f"p{number:03}", "productVersion": "1", "departmentId": "03-간식",
        "recommendable": True, "saleStatus": "ON_SALE", "safetyInfoStatus": "COMPLETE",
        "ingredientInfoStatus": "COMPLETE", "ingredientIds": [], "allergenIds": [],
        "safetyMetadataVersion": "allergen-dict-1",
        "attributeIds": ["crisp"] if number == 299 else ["size"] if number >= 250 else [],
    } for number in range(300)]
    asked, gone = [], {"p250"}

    def respond(request):
        if request.method == "GET":
            data = {"status": "AVAILABLE", "catalogVersion": "sample-catalog-v1",
                    "manifest": {"dictionaryVersion": "dict-1"}, "items": rows, "nextCursor": None}
        else:
            ids = json.loads(request.content)["productIds"]
            assert len(ids) <= 200
            asked.append(ids)
            attributes = {row["productId"]: row["attributeIds"] for row in rows}
            data = {"notFoundIds": [k for k in ids if k in gone], "items": [{
                "productId": key, "sourceRevision": "1", "dictionaryVersion": "dict-1",
                "saleStatus": "ON_SALE", "soldOut": False, "categoryId": "snack",
                "categoryPath": ["간식", "젤리"], "name": key, "imageUrls": [], "price": 1000,
                "discountPrice": 900, "ingredients": [],
                "attributes": [{"attributeId": a, "kind": kinds[a], "value": a} for a in attributes[key]],
            } for key in ids if key not in gone]}
        return httpx.Response(200, json={"success": True, "data": data, "error": None})

    async with httpx.AsyncClient(base_url="http://catalog", transport=httpx.MockTransport(respond)) as client:
        await source.pool(client, context)
        assert asked[0] == ["p250", "p299"]  # just enough products to learn both attributes
        assert asked[1] == ["p251"]  # p250 is gone, so its attribute is learned from another
        assert asked[2][0] == "p299" and asked[2][1:] == [f"p{n:03}" for n in range(199)]
        await source.pool(client, context)
    assert len(asked) == 4 and asked[3] == asked[2]  # learned once per release


@pytest.mark.parametrize(("recipe", "situation", "message"), [
    ("주먹밥", "우유 알레르기 있는 아이와 소풍", "우유 알레르기 있는 아이와 먹기 좋은 버터 쿠키예요."),
    ("주먹밥", "우유 없이 저당 저녁", "우유 없이 저당 버터 쿠키, 주먹밥과 잘 어울려요."),
    ("비건 떡볶이", "저녁", "비건 버터 쿠키, 비건 떡볶이와 잘 어울려요."),
    ("달콤 떡볶이", "저녁", "달콤한 버터 쿠키, 떡볶이와 잘 어울려요."),
])
def test_words_of_the_user_and_the_dish_never_describe_the_product(recipe, situation, message):
    from app.services.side_recommendations import DraftReason, _problem

    row = {"itemId": "side-1", "kind": "SNACK", "name": "버터 쿠키", "category": "쿠키",
           "matchedPreferences": [], "pairingEvidence": [f"{recipe}에 곁들이는 쿠키"]}
    payload = {"recipeNames": [recipe], "situation": situation}
    draft = DraftReason(itemId="side-1", kind="SNACK", reasonMessage=message,
                              basis="PAIRING", matchedPreferences=[])
    assert _problem(draft, row, payload)
    good = draft.model_copy(update={"reasonMessage": f"{recipe}에 곁들이기 좋은 버터 쿠키예요."})
    assert _problem(good, row, payload) is None


@pytest.mark.parametrize(("matched", "message"), [
    ([], "떡볶이  가상 생수를 곁들여 보세요."),
    ([], "가상 생수는 생수예요."),
    ([], "기름진 가상 생수, 떡볶이와 잘 어울려요."),
    ([], "매콤한 가상 생수예요. 떡볶이에 곁들여 보세요."),
    (["달콤"], "달콤한 가상 생수예요. 떡볶이에 곁들여 보세요."),
])
def test_evidence_words_need_their_own_context(matched, message):
    from app.services.side_recommendations import DraftReason, _problem

    row = {"itemId": "side-1", "kind": "DRINK", "name": "가상 생수", "category": "생수",
           "matchedPreferences": matched, "pairingEvidence": ["매콤하거나 기름진 메뉴에 곁들이는 담백한 음료"]}
    payload = {"recipeNames": ["떡볶이"], "situation": "저녁"}
    basis = "PREFERENCE" if matched else "PAIRING"
    draft = DraftReason(itemId="side-1", kind="DRINK", reasonMessage=message, basis=basis,
                        matchedPreferences=matched)
    assert _problem(draft, row, payload)
    lead = "달콤한 걸 좋아하시는 회원님께 맞는 " if matched else "매콤하거나 기름진 메뉴에 곁들이기 좋은 "
    assert _problem(draft.model_copy(update={"reasonMessage": lead + "가상 생수예요."}), row, payload) is None


def test_refused_word_is_not_part_of_the_cause():
    """The model may repeat what the user typed, so a log line holds the kind of problem only."""
    from app.services.side_recommendations import DraftReason, _problem

    row = {"itemId": "side-1", "kind": "SNACK", "name": "버터 쿠키", "category": "쿠키",
           "matchedPreferences": [], "pairingEvidence": ["식사 뒤에 곁들이는 간식"]}
    draft = DraftReason(itemId="side-1", kind="SNACK", basis="PAIRING", matchedPreferences=[],
                        reasonMessage="우유알레르기아이에게 어울리는 버터 쿠키, 주먹밥에 곁들여 보세요.")
    assert _problem(draft, row, {"recipeNames": ["주먹밥"], "situation": "우유알레르기아이 소풍"}) == "word"


@pytest.mark.asyncio
@pytest.mark.parametrize(("name", "labels"), [
    ("가상 매운맛 과자", {}), ("가상 과자", {"hot": "매콤"}), ("가상 마라 스낵", {}), ("가상 마라스낵", {}),
])
async def test_no_spicy_snack_when_the_user_refuses_spicy_food(
    prepared, preferences, generation, monkeypatch, name, labels,
):
    base = candidates_with_versions(generation)[0]
    snack = base.model_copy(update={"product": base.product.model_copy(update={"name": name}),
                                    "ingredientNames": [], "attributeLabels": labels})

    async def pool(client, preference):
        return [snack]

    source = prepared()
    monkeypatch.setattr(source, "pool", pool)
    for excludes, count in (((), 1), (("매운 음식",), 0)):
        result = await source.prepare(side_claim(excludes), {"items": []}, preferences)
        assert len(result.selected) == count
