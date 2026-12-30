from copy import deepcopy

import httpx
import pytest

from app.services.combination_editor import CombinationError
from app.services.preference_context import PreferenceContext, read_context

# Shared by the integration tests without importing a producer implementation.


@pytest.fixture
def preference_body():
    return {
        "schemaVersion": "1.0", "userId": "user-1",
        "versions": {"preferenceEpoch": "1", "authorityRevision": "12",
                     "catalogVersion": "sample-catalog-v1", "dictionaryVersion": "dict-1"},
        "personalization": {"confirmedLikeCount": "10", "personalizationUnlocked": True,
                            "unlockThreshold": "10"},
        "generalPreference": {"status": "HAS_ACTIVITY", "aggregationVersion": 2,
                              "numericPolicy": "binary64-num03-v1",
                              "attributeWeights": [{"attributeId": "crisp", "weight": "0.4"}]},
        "safety": {"status": "READY", "allergens": [], "confirmedExclusions": [],
                   "pendingExclusions": []},
        "wishlist": {"items": []},
    }


@pytest.mark.asyncio
async def test_read_raw_producer_contract_without_user_header(preference_body):
    def respond(request):
        assert request.url.path == "/internal/v1/preferences/users/user-1/combination-context"
        assert request.headers["X-Internal-Key"] == "test-key"
        assert "X-User-Id" not in request.headers
        return httpx.Response(200, json=preference_body,
                              headers={"Preference-Profile-Version": "9007199254740993"})

    async with httpx.AsyncClient(base_url="http://preference", transport=httpx.MockTransport(respond)) as c:
        result = await read_context(c, "user-1", "test-key")
    assert result.versions.authorityRevision == "12"


@pytest.mark.asyncio
@pytest.mark.parametrize("case", ["wrong-user", "envelope", "version", "nan", "duplicate", "unready", "503"])
async def test_invalid_or_unavailable_context_is_not_used(preference_body, case):
    body = deepcopy(preference_body)
    headers = {"Preference-Profile-Version": "1"}
    status = 200
    if case == "wrong-user":
        body["userId"] = "someone-else"
    elif case == "envelope":
        body = {"success": True, "data": body}
    elif case == "version":
        headers = {}
    elif case == "nan":
        body["generalPreference"]["attributeWeights"][0]["weight"] = "NaN"
    elif case == "duplicate":
        body["generalPreference"]["attributeWeights"] *= 2
    elif case == "unready":
        body["safety"]["status"] = "PENDING"
    else:
        status = 503
    async with httpx.AsyncClient(base_url="http://preference", transport=httpx.MockTransport(
        lambda _: httpx.Response(status, json=body, headers=headers)
    )) as c:
        with pytest.raises(CombinationError) as error:
            await read_context(c, "user-1", "test-key")
    assert error.value.code == "PREFERENCE_CONTEXT_UNAVAILABLE"


def test_evidence_requires_exact_ids_unlock_and_versions(preference_body):
    from app.schemas.combination_generation import SideCandidate
    candidate = SideCandidate.model_validate({
        "product": {"productId": "snack", "skuId": None, "name": "크래커",
                    "imageUrl": None, "price": 1000, "discountPrice": 1000,
                    "saleStatus": "ON_SALE", "soldOut": False, "warnings": [], "allergyChecked": True},
        "kind": "SNACK", "categoryLeaf": "비스킷/크래커/샌드", "department": "03-간식",
        "quantity": 1, "attributeLabels": {"crisp": "바삭한 식감", "other": "단맛"},
        "dictionaryVersion": "dict-1", "catalogVersion": "sample-catalog-v1",
    })
    context = PreferenceContext.model_validate(preference_body)
    assert context.evidence(candidate)[0] == ["바삭한 식감"]
    context.personalization.personalizationUnlocked = False
    assert context.evidence(candidate)[0] == []
    candidate = candidate.model_copy(update={"dictionaryVersion": "old-dict"})
    assert not context.allows(candidate)


def test_pending_ingredient_and_product_exclusions_are_withheld(preference_body):
    context = PreferenceContext.model_validate(preference_body)
    from types import SimpleNamespace
    candidate = SimpleNamespace(dictionaryVersion="dict-1", catalogVersion="sample-catalog-v1",
                                allergenCodes=[], ingredientIds=["milk"],
                                product=SimpleNamespace(productId="snack"))
    assert context.allows(candidate)
    preference_body["safety"]["pendingExclusions"] = [
        {"targetKind": "INGREDIENT", "targetId": "milk", "dictionaryVersion": "dict-1"}]
    assert not PreferenceContext.model_validate(preference_body).allows(candidate)
    preference_body["safety"]["pendingExclusions"] = [
        {"targetKind": "PRODUCT", "targetId": "snack", "dictionaryVersion": None}]
    assert not PreferenceContext.model_validate(preference_body).allows(candidate)


def safety_candidate(allergens, **versions):
    from types import SimpleNamespace
    return SimpleNamespace(**{"dictionaryVersion": "dict-1", "catalogVersion": "sample-catalog-v1",
                              "safetyMetadataVersion": "allergen-dict-1", **versions},
                           allergenCodes=allergens, ingredientIds=[],
                           product=SimpleNamespace(productId="snack"))


def test_allergens_use_their_own_dictionary_version(preference_body):
    # Real contract: attribute dictionary and allergen dictionary have different versions.
    preference_body["safety"]["allergens"] = [
        {"allergenId": "MILK", "dictionaryVersion": "allergen-dict-1"}]
    context = PreferenceContext.model_validate(preference_body)
    assert context.allows(safety_candidate(["EGG"]))
    assert not context.allows(safety_candidate(["MILK"]))
    assert not context.allows(safety_candidate(["EGG", "MILK"]))
    # Codes from another or unknown allergen dictionary cannot be compared, so stay excluded.
    assert not context.allows(safety_candidate(["EGG"], safetyMetadataVersion="allergen-dict-0"))
    assert not context.allows(safety_candidate(["EGG"], safetyMetadataVersion=None))
    assert not context.allows(safety_candidate(["EGG"], dictionaryVersion="old-dict"))


def test_allergen_version_does_not_matter_without_allergies(preference_body):
    context = PreferenceContext.model_validate(preference_body)
    assert context.allows(safety_candidate(["MILK"], safetyMetadataVersion="allergen-dict-0"))


@pytest.mark.asyncio
@pytest.mark.parametrize(("first", "calls"), [("timeout", 2), (503, 2), (404, 1)])
async def test_context_read_is_retried_once_for_temporary_failures(preference_body, first, calls):
    seen = []

    def respond(request):
        seen.append(request)
        if len(seen) > 1:
            return httpx.Response(200, json=preference_body, headers={"Preference-Profile-Version": "1"})
        if first == "timeout":
            raise httpx.ReadTimeout("test timeout")
        return httpx.Response(first)

    async with httpx.AsyncClient(base_url="http://preference", transport=httpx.MockTransport(respond)) as c:
        if calls == 1:
            with pytest.raises(CombinationError):
                await read_context(c, "user-1", "test-key")
        else:
            assert (await read_context(c, "user-1", "test-key")).userId == "user-1"
    assert len(seen) == calls


@pytest.mark.asyncio
async def test_context_read_gives_up_after_two_failures():
    seen = []

    def respond(request):
        seen.append(request)
        raise httpx.ConnectError("test down")

    async with httpx.AsyncClient(base_url="http://preference", transport=httpx.MockTransport(respond)) as c:
        with pytest.raises(CombinationError) as error:
            await read_context(c, "user-1", "test-key")
    assert error.value.code == "PREFERENCE_CONTEXT_UNAVAILABLE"
    assert len(seen) == 2


@pytest.mark.asyncio
async def test_unsendable_request_is_not_repeated():
    seen = []

    def respond(request):
        seen.append(request)
        raise httpx.UnsupportedProtocol("test")

    async with httpx.AsyncClient(base_url="http://preference", transport=httpx.MockTransport(respond)) as c:
        with pytest.raises(CombinationError):
            await read_context(c, "user-1", "test-key")
    assert len(seen) == 1
