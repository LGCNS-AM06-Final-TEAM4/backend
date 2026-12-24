"""Local S3 contract tests using synthetic source data and fake exported receipts only."""

import json
import subprocess
import sys
from copy import deepcopy
from pathlib import Path

import pytest

from app.data_pipeline.load_reconciliation import LoadEvidenceError, reconcile_load
from app.data_pipeline.s3_catalog_batch import (
    RECEIPT_FORMAT,
    digest,
    prepare_batch,
    upload_plan,
    upload_receipt_evidence,
    verify_prepared_batch,
)
from app.data_pipeline.validation_pipeline import read_reference, read_rows, run_validation
from tests.test_product_validation import product

ROOT = Path(__file__).parents[1]


@pytest.fixture
def source_run(tmp_path):
    source = tmp_path / "source.jsonl"
    rows = [
        product(product_id="0001002"),
        product(product_id="0002001", recommendable=None),
        product(product_id=123),
        product(product_id="DUP"),
        product(product_id="DUP"),
    ]
    source.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
    dictionary = tmp_path / "allergens.json"
    dictionary.write_text('[{"code":"TEST"}]', encoding="utf-8")
    run = run_validation(source, dictionary)
    return source, run, {"allergen_dictionary": dictionary}


def prepare(source_run, output, **overrides):
    source, run, refs = source_run
    return prepare_batch(
        source,
        run,
        refs,
        output,
        **(
            {
                "bucket": "synthetic-private-catalog",
                "environment": "dev",
                "dataset_version": "synthetic-v1",
                "batch_id": "20261223T010000Z-1234abcd",
            }
            | overrides
        ),
    )


def receipt_for(plan):
    return {
        "formatVersion": RECEIPT_FORMAT,
        "bucket": plan["bucket"],
        "batchId": plan["batchId"],
        "objects": [
            {
                "key": item["key"],
                "sha256": item["sha256"],
                "bytes": item["bytes"],
                "versionId": f"version-{index}",
                "checksumType": "FULL_OBJECT",
            }
            for index, item in enumerate(plan["operations"])
        ],
    }


def test_full_snapshot_preserves_source_and_loadable_recommendation_exclusions(
    source_run, tmp_path
):
    source, run, _ = source_run
    original = source.read_bytes()
    output = tmp_path / "batch"
    manifest = prepare(source_run, output)
    assert manifest["loadMode"] == "FULL_SNAPSHOT" and manifest["publishMode"] == "MANIFEST_LAST"
    assert manifest["activationMode"] == "EXPLICIT_AFTER_RECONCILIATION"
    assert manifest["deletionPolicy"] == "NO_AUTOMATIC_DELETIONS"
    assert manifest["sourceRows"] == 5 and manifest["loadableRows"] == 2
    assert (
        manifest["invalidProductRows"] == 3 and manifest["recommendationExcludedProductRows"] == 1
    )
    assert (output / "raw/products.jsonl").read_bytes() == original == source.read_bytes()
    curated, _ = read_rows(output / "curated/products.jsonl")
    assert [row.value["product_id"] for row in curated] == ["0001002", "0002001"]
    assert curated[1].value["recommendable"] is None
    assert manifest["sourceSha256"] == run.summary["sources"]["products"]["sha256"]
    assert verify_prepared_batch(output) == manifest


def test_plan_pins_batch_key_checksum_conditional_write_and_manifest_last(source_run, tmp_path):
    output = tmp_path / "batch"
    manifest = prepare(source_run, output)
    plan = upload_plan(output)
    assert plan["status"] == "PREPARED_NOT_UPLOADED" and plan["remoteAccessPerformed"] is False
    assert plan["activationAllowed"] is False
    assert plan["operations"][-1]["key"] == manifest["manifestKey"]
    assert all(
        item["ifNoneMatch"] == "*" and item["serverSideEncryption"] == "AES256"
        for item in plan["operations"]
    )
    assert all(
        item["key"].startswith("catalog/dev/batches/20261223T010000Z-1234abcd/")
        for item in plan["operations"]
    )
    assert plan["catalogVersion"] == "catalog-20261223T010000Z-1234abcd"
    assert {item["contentType"] for item in plan["operations"]} == {
        "application/json",
        "application/x-ndjson",
    }
    assert "가상 검증 상품" not in json.dumps(plan)


def test_existing_destination_is_never_overwritten(source_run, tmp_path):
    output = tmp_path / "batch"
    prepare(source_run, output)
    before = (output / "manifest.json").read_bytes()
    with pytest.raises(LoadEvidenceError, match="new dedicated"):
        prepare(source_run, output)
    assert (output / "manifest.json").read_bytes() == before


@pytest.mark.parametrize("target", ["source", "reference"])
def test_changed_input_is_rejected_and_staging_is_cleaned(source_run, tmp_path, target):
    source, _, refs = source_run
    file = source if target == "source" else refs["allergen_dictionary"]
    file.write_bytes(file.read_bytes() + b"\n")
    with pytest.raises(LoadEvidenceError, match="changed"):
        prepare(source_run, tmp_path / "batch")
    assert not (tmp_path / "batch").exists()
    assert not list(tmp_path.glob(".batch.prepare-*"))


def test_private_output_inside_git_repository_is_rejected(source_run):
    with pytest.raises(LoadEvidenceError, match="outside the Git"):
        prepare(source_run, ROOT / "reports/forbidden-batch")


@pytest.mark.parametrize(
    "overrides",
    [
        {"environment": "../prod"},
        {"bucket": "https://example.invalid"},
        {"dataset_version": "../v1"},
        {"batch_id": "../batch"},
        {"batch_id": "20261323T010000Z-1234abcd"},
    ],
)
def test_identity_cannot_escape_prefix_or_mix_environment(source_run, tmp_path, overrides):
    with pytest.raises(ValueError):
        prepare(source_run, tmp_path / "batch", **overrides)


def test_no_loadable_rows_cannot_prepare_an_empty_replacement(source_run, tmp_path):
    source, _, refs = source_run
    source.write_text(json.dumps(product(product_id="bad", price_krw=-1)) + "\n", encoding="utf-8")
    run = run_validation(source, refs["allergen_dictionary"])
    with pytest.raises(LoadEvidenceError, match="Empty curated"):
        prepare((source, run, refs), tmp_path / "batch")


def test_payload_or_manifest_path_tampering_is_detected(source_run, tmp_path):
    output = tmp_path / "batch"
    prepare(source_run, output)
    curated = output / "curated/products.jsonl"
    original = curated.read_bytes()
    curated.write_bytes(original + b"\n")
    with pytest.raises(LoadEvidenceError, match="checksum"):
        upload_plan(output)
    curated.write_bytes(original)
    manifest_path = output / "manifest.json"
    manifest, _ = read_reference(manifest_path)
    manifest["files"][0]["relativePath"] = "../../source.jsonl"
    manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
    with pytest.raises(LoadEvidenceError, match="path"):
        upload_plan(output)


def test_curated_record_cannot_be_changed_even_with_recomputed_artifact_digest(
    source_run, tmp_path
):
    output = tmp_path / "batch"
    prepare(source_run, output)
    path = output / "curated/products.jsonl"
    path.write_bytes(path.read_bytes().replace(b"1000", b"9999"))
    manifest_path = output / "manifest.json"
    manifest, _ = read_reference(manifest_path)
    item = next(item for item in manifest["files"] if item["role"] == "curated_products")
    item["sha256"], item["bytes"] = digest(path)
    manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
    with pytest.raises(LoadEvidenceError, match="count or ID"):
        upload_plan(output)


def test_complete_exported_receipt_connects_to_existing_reconciliation(source_run, tmp_path):
    output = tmp_path / "batch"
    prepare(source_run, output)
    receipt = receipt_for(upload_plan(output))
    evidence = upload_receipt_evidence(output, receipt)
    result = reconcile_load(source_run[1].summary, evidence)
    assert result["stages"][0]["status"] == "MATCHED"
    assert result["stages"][1]["status"] == "NOT_PROVIDED"
    assert result["status"] == "INCOMPLETE"
    assert evidence["s3"]["receiptCheckedLocallyOnly"] is True
    assert result["remoteAccessPerformed"] is False


@pytest.mark.parametrize(
    "case",
    [
        "missing-manifest",
        "wrong-sha",
        "wrong-size",
        "null-version",
        "composite-checksum",
        "wrong-bucket",
        "duplicate",
    ],
)
def test_incomplete_or_unverified_upload_receipt_never_becomes_s3_evidence(
    source_run, tmp_path, case
):
    output = tmp_path / "batch"
    prepare(source_run, output)
    receipt = receipt_for(upload_plan(output))
    if case == "missing-manifest":
        receipt["objects"].pop()
    elif case == "wrong-sha":
        receipt["objects"][0]["sha256"] = "a" * 64
    elif case == "wrong-size":
        receipt["objects"][0]["bytes"] = True
    elif case == "null-version":
        receipt["objects"][0]["versionId"] = "null"
    elif case == "composite-checksum":
        receipt["objects"][0]["checksumType"] = "COMPOSITE"
    elif case == "wrong-bucket":
        receipt["bucket"] = "another-bucket"
    else:
        receipt["objects"].append(deepcopy(receipt["objects"][0]))
    with pytest.raises(LoadEvidenceError):
        upload_receipt_evidence(output, receipt)


def test_demo_cli_has_no_aws_access_and_reports_plan_only():
    result = subprocess.run(
        [sys.executable, str(ROOT / "scripts/prepare_catalog_s3_batch.py"), "--demo"],
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    assert result.returncode == 0, result.stderr
    output = json.loads(result.stdout)
    assert output["verificationMode"] == "SYNTHETIC"
    assert output["uploadPlan"]["status"] == "PREPARED_NOT_UPLOADED"


def test_attribute_dictionary_is_preserved_and_required_in_receipt(source_run, tmp_path):
    source, _, refs = source_run
    attributes = tmp_path / "attributes.json"
    attributes.write_text('[{"id":42,"match_eligible":false}]', encoding="utf-8")
    refs = refs | {"attribute_dictionary": attributes}
    run = run_validation(source, refs["allergen_dictionary"], attribute_dictionary_path=attributes)
    output = tmp_path / "batch"
    manifest = prepare((source, run, refs), output)
    entry = next(item for item in manifest["files"] if item["role"] == "attribute_dictionary")
    assert entry["records"] == 1
    assert (output / entry["relativePath"]).read_bytes() == attributes.read_bytes()
    plan = upload_plan(output)
    receipt = receipt_for(plan)
    upload_receipt_evidence(output, receipt)
    receipt["objects"] = [item for item in receipt["objects"] if item["key"] != entry["key"]]
    with pytest.raises(LoadEvidenceError):
        upload_receipt_evidence(output, receipt)
    (output / entry["relativePath"]).write_text('[]', encoding="utf-8")
    with pytest.raises(LoadEvidenceError):
        upload_plan(output)


def test_attribute_dictionary_changed_after_validation_is_rejected(source_run, tmp_path):
    source, _, refs = source_run
    attributes = tmp_path / "attributes.json"
    attributes.write_text('[{"id":42}]', encoding="utf-8")
    run = run_validation(source, refs["allergen_dictionary"], attribute_dictionary_path=attributes)
    attributes.write_text('[{"id":43}]', encoding="utf-8")
    with pytest.raises(LoadEvidenceError, match="Input changed"):
        prepare((source, run, refs | {"attribute_dictionary": attributes}), tmp_path / "batch")


@pytest.mark.parametrize("value", [[], {}, [None], [{"id": True}], [{"id": 0}], [{"id": 1}, {"id": 1}]])
def test_invalid_attribute_dictionary_is_rejected(source_run, tmp_path, value):
    source, _, refs = source_run
    attributes = tmp_path / "attributes.json"
    attributes.write_text(json.dumps(value), encoding="utf-8")
    with pytest.raises(ValueError, match="Attribute dictionary"):
        run_validation(source, refs["allergen_dictionary"], attribute_dictionary_path=attributes)


def test_project_policy_preserves_null_approval_and_denials_through_batch(tmp_path):
    source = tmp_path / "products.jsonl"
    rows = [
        product(product_id="APPROVED", project_candidate_eligible=True),
        product(product_id="PROJECT", recommendable=None, project_candidate_eligible=True),
        product(product_id="DENIED", recommendable=False, project_candidate_eligible=False),
        product(product_id="SOLD", recommendable=None, is_sold_out=True, project_candidate_eligible=False),
        product(product_id="UNKNOWN", recommendable=None),
    ]
    source.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
    dictionary = tmp_path / "allergens.json"
    dictionary.write_text('[{"code":"TEST"}]', encoding="utf-8")
    run = run_validation(source, dictionary)
    assert run.summary["products"]["recommendable"] == 2
    assert run.summary["products"]["recommendation_excluded"] == 3
    output = tmp_path / "batch"
    prepare((source, run, {"allergen_dictionary": dictionary}), output)
    curated, _ = read_rows(output / "curated/products.jsonl")
    assert [row.value for row in curated] == rows
    assert verify_prepared_batch(output)["recommendationExcludedProductRows"] == 3
