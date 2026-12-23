"""Batch reconciliation + captured CAT-I02 contract tests, no external infrastructure."""

import asyncio
import json
import subprocess
import sys
from copy import deepcopy
from pathlib import Path

import pytest

from app.data_pipeline.candidate_verification import verify_candidate
from app.data_pipeline.load_reconciliation import (
    LoadEvidenceError,
    reconcile_load,
    validation_baseline,
)
from app.data_pipeline.validation_pipeline import run_validation
from scripts.verify_catalog_load import demo_inputs
from tests.test_product_validation import product

ROOT = Path(__file__).parents[1]


def test_baseline_and_matching_batch_do_not_subtract_recommendation_exclusions():
    summary, batch, _, _ = demo_inputs("ready")
    result = reconcile_load(summary, batch)
    assert result["baseline"]["sourceRows"] == 6
    assert result["baseline"]["loadableRows"] == 3
    assert result["baseline"]["invalidProductRows"] == 3
    assert result["baseline"]["duplicateProductRows"] == 2
    assert result["baseline"]["recommendationExcludedProductRows"] == 2
    assert result["baseline"]["ingredientUnmappedLinkRows"] == 1
    assert [stage["expectedRows"] for stage in result["stages"]] == [3, 3]
    assert result["status"] == "COUNTS_MATCHED"
    assert result["remoteAccessPerformed"] is False and result["rowIdentityVerified"] is False


def test_real_103_validator_summary_is_consumed_without_altering_source(tmp_path):
    products = [
        product(product_id="0001002"),
        product(product_id="0002", recommendable=None),
        product(product_id="0003", is_sold_out=None),
        product(product_id="DUP"),
        product(product_id="DUP"),
        product(product_id="BAD", price_krw=-1),
    ]
    source = tmp_path / "synthetic-products.jsonl"
    source.write_text("".join(json.dumps(row) + "\n" for row in products), encoding="utf-8")
    dictionary = tmp_path / "allergens.json"
    dictionary.write_text(json.dumps([{"code": "TEST"}]), encoding="utf-8")
    before = source.read_bytes()
    run = run_validation(source, dictionary)
    result = validation_baseline(run.summary)
    assert (result["sourceRows"], result["loadableRows"], result["invalidProductRows"]) == (6, 3, 3)
    assert result["ingredientUnmappedLinkRows"] is None
    assert result["duplicateProductRows"] == 2
    assert result["findingCounts"]["review_required"] > 0  # findings are not product counts
    assert source.read_bytes() == before


@pytest.mark.parametrize("field", ["batchId", "sourceSha256", "catalogVersion"])
def test_stage_identity_cannot_mix_batches_even_when_counts_match(field):
    summary, batch, _, _ = demo_inputs("ready")
    batch["catalogDb"][field] = "different"
    with pytest.raises(LoadEvidenceError, match="identity mismatch"):
        reconcile_load(summary, batch)


def test_source_hash_and_summary_count_invariants():
    summary, batch, _, _ = demo_inputs("ready")
    for patch in ({"input": 7}, {"loadable": True}, {"recommendable": 4}):
        changed = deepcopy(summary)
        changed["products"].update(patch)
        with pytest.raises(LoadEvidenceError):
            reconcile_load(changed, batch)
    changed = deepcopy(batch)
    changed["sourceSha256"] = "b" * 64
    with pytest.raises(LoadEvidenceError, match="differs"):
        reconcile_load(summary, changed)


def test_missing_stage_is_not_zero_or_success():
    summary, batch, _, _ = demo_inputs("missing-stages")
    result = reconcile_load(summary, batch)
    assert result["status"] == "INCOMPLETE"
    assert all(stage["observedRows"] is None for stage in result["stages"])
    batch["catalogDb"] = demo_inputs("ready")[1]["catalogDb"]
    assert reconcile_load(summary, batch)["stages"][1]["status"] == "UPSTREAM_NOT_PROVIDED"


def test_signed_difference_reasons_must_explain_the_actual_delta():
    summary, batch, _, _ = demo_inputs("difference")
    result = reconcile_load(summary, batch)
    assert result["status"] == "DIFFERENCES_RECORDED"
    assert result["stages"][1]["delta"] == -1
    batch["catalogDb"]["differenceReasons"][0]["delta"] = 1
    assert reconcile_load(summary, batch)["stages"][1]["status"] == "DIFFERENCE_UNEXPLAINED"


@pytest.mark.parametrize(
    "patch", [{"scope": "ALL_DB_ROWS"}, {"productRows": True}, {"productRows": -1}]
)
def test_object_counts_global_db_counts_and_invalid_numbers_are_rejected(patch):
    summary, batch, _, _ = demo_inputs("ready")
    batch["s3"].update(patch)
    with pytest.raises(LoadEvidenceError):
        reconcile_load(summary, batch)


def test_representative_600g_uses_three_verified_250g_packages_and_no_fallback():
    _, batch, evidence, calculation = demo_inputs("ready")
    before = deepcopy((batch, evidence, calculation))
    report = asyncio.run(verify_candidate(evidence, batch, calculation))
    assert report["status"] == "READY_WITH_CANDIDATES"
    assert report["candidates"][0]["productId"] == "0001002"
    assert report["candidates"][0]["ingredientSemanticLinked"] is True
    assert report["calculations"]["suppliedPackageSpecs"]["items"] == [
        {"productId": "0001002", "quantity": 3, "requiredQuantity": "600", "requiredUnit": "g"}
    ]
    missing = report["calculations"]["withoutPackageSpecs"]
    assert missing["status"] == "PARTIAL" and missing["items"] == []
    assert "PACKAGE_SPEC_UNVERIFIED" in missing["candidateExclusions"][0]["codes"]
    assert (batch, evidence, calculation) == before
    serialized = json.dumps(report)
    for private_field in ("가상 쌀", "discountPrice", "unitPrice", "imageUrl", "totalAmount"):
        assert private_field not in serialized


def test_verified_zero_and_data_not_ready_are_distinct():
    for case, expected in [("empty", "READY_EMPTY"), ("not-ready", "DATA_NOT_READY")]:
        _, batch, evidence, calculation = demo_inputs(case)
        report = asyncio.run(verify_candidate(evidence, batch, calculation))
        assert report["status"] == expected
        if case == "empty":
            assert (
                report["calculations"]["suppliedPackageSpecs"]["unresolved"][0]["code"]
                == "NO_CANDIDATES"
            )
        else:
            assert report["calculations"] is None
            assert report["errorCode"] == "CATALOG_DATA_NOT_READY"


@pytest.mark.parametrize(
    "case,code",
    [
        ("numeric-id", "CATALOG_RESPONSE_INVALID"),
        ("trimmed-id", "SOURCE_PRODUCT_ID_NOT_FOUND"),
        ("root-only", "INGREDIENT_SEMANTIC_LINK_MISSING"),
        ("wrong-version", "CATALOG_VERSION_MISMATCH"),
    ],
)
def test_candidate_chain_does_not_accept_broken_ids_relationship_or_version(case, code):
    _, batch, evidence, calculation = demo_inputs("ready")
    row = evidence["response"]["body"]["data"]["items"][0]
    if case == "numeric-id":
        row["productId"] = 1002
    elif case == "trimmed-id":
        row["productId"] = "1002"
    elif case == "root-only":
        row["ingredients"] = []
    else:
        row["catalogVersion"] = "another-version"
    report = asyncio.run(verify_candidate(evidence, batch, calculation))
    assert report["status"] == "INVALID_OR_UNAVAILABLE" and report["errorCode"] == code
    assert report["calculations"] is None


@pytest.mark.parametrize(
    "patch,reason",
    [
        ({"saleStatus": "SOLD_OUT", "soldOut": True}, "SOLD_OUT"),
        ({"saleStatus": "UNKNOWN", "soldOut": None}, "SALE_STATUS_UNKNOWN"),
        ({"discountPrice": None}, "PRICE_UNKNOWN"),
    ],
)
def test_display_only_or_unknown_candidates_are_not_selected(patch, reason):
    _, batch, evidence, calculation = demo_inputs("ready")
    evidence["response"]["body"]["data"]["items"][0].update(patch)
    report = asyncio.run(verify_candidate(evidence, batch, calculation))
    assert reason in report["candidates"][0]["exclusionCodes"]
    assert report["calculations"]["suppliedPackageSpecs"]["items"] == []


def test_unverified_or_incompatible_package_is_not_assumed_one_pack():
    for patch in ({"verified": False}, {"unit": "ml"}, {"quantity": None}):
        _, batch, evidence, calculation = demo_inputs("ready")
        calculation["packageSpecs"]["0001002"].update(patch)
        report = asyncio.run(verify_candidate(evidence, batch, calculation))
        assert report["calculations"]["suppliedPackageSpecs"]["status"] == "PARTIAL"
        assert report["calculations"]["suppliedPackageSpecs"]["items"] == []


def test_query_name_and_calculation_ingredient_must_describe_same_probe():
    _, batch, evidence, calculation = demo_inputs("empty")
    evidence["queryIngredient"] = "다른 재료"
    with pytest.raises(LoadEvidenceError, match="representative"):
        asyncio.run(verify_candidate(evidence, batch, calculation))


def test_empty_summary_and_nonarray_difference_reasons_are_rejected():
    summary, batch, _, _ = demo_inputs("ready")
    empty = deepcopy(summary)
    empty["products"] = {key: 0 for key in empty["products"]}
    empty["sources"]["products"]["records"] = 0
    with pytest.raises(LoadEvidenceError, match="empty"):
        validation_baseline(empty)
    batch["s3"]["differenceReasons"] = {}
    with pytest.raises(LoadEvidenceError, match="array"):
        reconcile_load(summary, batch)


def test_local_evidence_cli_and_invalid_shape_do_not_leak_private_fields(tmp_path):
    summary, batch, evidence, calculation = demo_inputs("ready")
    batch["evidenceKind"] = "LOCAL_EXPORT"
    evidence["response"]["body"]["data"]["items"][0]["name"] = "PRIVATE_PRODUCT_NAME"
    paths = []
    for name, value in zip(
        ("summary", "batch-evidence", "candidate-evidence", "calculation-input"),
        (summary, batch, evidence, calculation),
        strict=True,
    ):
        path = tmp_path / f"{name}.json"
        path.write_text(json.dumps(value), encoding="utf-8")
        paths.extend(["--" + name, str(path)])
    command = [sys.executable, str(ROOT / "scripts/verify_catalog_load.py"), *paths]
    good = subprocess.run(command, capture_output=True, text=True, encoding="utf-8", check=False)
    assert good.returncode == 0, good.stderr
    assert json.loads(good.stdout)["verificationMode"] == "LOCAL_EXPORT"
    assert "PRIVATE_PRODUCT_NAME" not in good.stdout
    (tmp_path / "batch-evidence.json").write_text("[]", encoding="utf-8")
    invalid = subprocess.run(command, capture_output=True, text=True, encoding="utf-8", check=False)
    assert invalid.returncode == 2 and invalid.stderr == ""
    assert json.loads(invalid.stdout) == {"error": {"code": "LOCAL_VERIFICATION_INPUT_INVALID"}}


@pytest.mark.parametrize(
    "case,exit_code",
    [("ready", 0), ("empty", 0), ("difference", 0), ("not-ready", 1), ("missing-stages", 1)],
)
def test_demo_cli_labels_synthetic_and_never_claims_remote_access(case, exit_code):
    result = subprocess.run(
        [sys.executable, str(ROOT / "scripts/verify_catalog_load.py"), "--demo", case],
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    assert result.returncode == exit_code, result.stderr
    output = json.loads(result.stdout)
    assert output["verificationMode"] == "SYNTHETIC"
    assert output["disclosure"] == {
        "remoteAccessPerformed": False,
        "productAttributesExported": False,
    }
