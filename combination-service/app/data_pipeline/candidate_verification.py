"""Verify captured CAT-I02 evidence and reuse #128 calculations with/without packages."""

from copy import deepcopy

from app.data_pipeline.load_reconciliation import LoadEvidenceError, batch_identity, text
from app.services.combination_calculator import calculate_combination, candidate_exclusions
from app.services.combination_catalog import (
    CatalogError,
    SampleCandidateProvider,
    parse_cat_i02_response,
)
from app.services.combination_models import parse_calculation_input


def _redacted_calculation(result):
    # Never include source product names, image URLs, selling prices or full response bodies.
    return {
        "status": result["status"],
        "errorCode": (result.get("error") or {}).get("code"),
        "items": [
            {
                key: item[key]
                for key in ("productId", "quantity", "requiredQuantity", "requiredUnit")
            }
            for item in result["items"]
        ],
        "unresolved": result["unresolved"],
        "candidateExclusions": result["candidateExclusions"],
    }


async def verify_candidate(evidence, batch, calculation_data):
    identity = batch_identity(batch)
    try:
        for field in ("batchId", "sourceSha256", "catalogVersion"):
            if evidence[field] != identity[field]:
                raise LoadEvidenceError(f"Candidate evidence identity mismatch: {field}")
        semantic_id = text(evidence["semanticId"], "semanticId")
        query_ingredient = text(evidence["queryIngredient"], "queryIngredient")
        if not isinstance(evidence["sourceProductIds"], list):
            raise LoadEvidenceError("sourceProductIds must be an array of original string IDs")
        source_ids = [text(value, "source productId") for value in evidence["sourceProductIds"]]
        if len(set(source_ids)) != len(source_ids):
            raise LoadEvidenceError("Duplicate source product ID")
        response = evidence["response"]
        http_status, body = response["httpStatus"], response["body"]
    except (KeyError, TypeError):
        raise LoadEvidenceError("Invalid candidate evidence shape") from None
    # This check is about package supply, so an unknown amount must not become one unit here.
    calculation_data = {**calculation_data, "quantityPolicy": "CALCULATED_ONLY"}
    calculation = parse_calculation_input(calculation_data)
    if (
        calculation.catalog_version != identity["catalogVersion"]
        or len(calculation.ingredients) != 1
        or calculation.ingredients[0].semantic_id != semantic_id
        or calculation.ingredients[0].name != query_ingredient
        or calculation.ingredients[0].pantry_eligible
    ):
        raise LoadEvidenceError(
            "Use one representative, non-pantry ingredient from the pinned catalog version"
        )
    report = {
        "semanticId": semantic_id,
        "catalogVersion": identity["catalogVersion"],
        "status": None,
        "errorCode": None,
        "candidates": [],
        "calculations": None,
        "openContracts": [
            "VERIFIED_PACKAGE_QUANTITY_AND_UNIT_SUPPLY",
            "SKU_AND_OPTION_PRICE_SUPPLY",
        ],
        "allergySafetyAssessed": False,
    }
    try:
        candidates = parse_cat_i02_response(http_status, body)
    except CatalogError as error:
        report["status"] = (
            "DATA_NOT_READY" if error.code == "CATALOG_DATA_NOT_READY" else "INVALID_OR_UNAVAILABLE"
        )
        report["errorCode"] = error.code
        return report
    for candidate, raw in zip(candidates, body["data"]["items"], strict=True):
        # Root semanticId alone is not enough: verify the published ingredient relationship.
        linked = semantic_id in {item["semanticId"] for item in raw["ingredients"]}
        code = (
            "CATALOG_VERSION_MISMATCH"
            if candidate.catalog_version != identity["catalogVersion"]
            else "SOURCE_PRODUCT_ID_NOT_FOUND"
            if candidate.product_id not in source_ids
            else "INGREDIENT_SEMANTIC_LINK_MISSING"
            if not linked
            else None
        )
        if code:
            report.update(status="INVALID_OR_UNAVAILABLE", errorCode=code)
            return report
        report["candidates"].append(
            {
                "productId": candidate.product_id,
                "ingredientSemanticLinked": True,
                "saleStatus": candidate.sale_status,
                "priceKnown": candidate.selling_price_krw is not None,
                "catalogVersion": candidate.catalog_version,
                "sourceRevision": candidate.source_revision,
                "exclusionCodes": candidate_exclusions(candidate, semantic_id),
            }
        )
    report["status"] = "READY_WITH_CANDIDATES" if candidates else "READY_EMPTY"
    provider = SampleCandidateProvider({semantic_id: response})
    without_packages = deepcopy(calculation_data)
    without_packages["packageSpecs"] = {}
    supplied = await calculate_combination(calculation, provider)
    missing = await calculate_combination(parse_calculation_input(without_packages), provider)
    report["calculations"] = {
        "suppliedPackageSpecs": _redacted_calculation(supplied),
        "withoutPackageSpecs": _redacted_calculation(missing),
    }
    return report
