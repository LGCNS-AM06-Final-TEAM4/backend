"""Immutable local preparation and evidence verification, without AWS or Catalog DB access."""

import base64
import hashlib
import json
import os
import re
import shutil
import tempfile
from dataclasses import asdict
from datetime import UTC, datetime
from pathlib import Path
from uuid import uuid4

from app.data_pipeline.load_reconciliation import LoadEvidenceError, validation_baseline
from app.data_pipeline.validation_pipeline import read_reference, read_rows

FORMAT = "catalog-source-batch-v1"
RECEIPT_FORMAT = "catalog-s3-upload-receipt-v1"
MAX_OBJECT_BYTES = 5 * 1024**3  # v1 uses single PutObject + full-object SHA-256
ROLE_PATHS = {
    "products": "raw/products.jsonl",
    "attribute_dictionary": "raw/attribute-dictionary.json",
    "curated_products": "curated/products.jsonl",
    "allergen_dictionary": "raw/allergen-code-dictionary.json",
    "allergen_evidence": "raw/allergen-evidence.jsonl",
    "recipes": "raw/recipes.jsonl",
    "ingredient_links": "raw/recipe-ingredient-links.jsonl",
    "ingredient_dictionary": "raw/ingredient-dictionary.json",
    "validation_summary": "validation/summary.json",
    "validation_results": "validation/results.jsonl",
}


def digest(path):
    checksum, size = hashlib.sha256(), 0
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            checksum.update(chunk)
            size += len(chunk)
    return checksum.hexdigest(), size


def _json(path, value):
    path.write_text(
        json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2) + "\n", encoding="utf-8"
    )


def _identity(bucket, environment, dataset_version, batch_id):
    if (
        not isinstance(bucket, str)
        or not re.fullmatch(r"[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]", bucket)
        or ".." in bucket
        or re.fullmatch(r"[0-9.]+", bucket)
    ):
        raise LoadEvidenceError("Invalid bucket name")
    if environment not in ("dev", "stage", "prod"):
        raise LoadEvidenceError("Invalid environment")
    if not isinstance(dataset_version, str) or not re.fullmatch(
        r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}", dataset_version
    ):
        raise LoadEvidenceError("Invalid source dataset version")
    if not isinstance(batch_id, str) or not re.fullmatch(
        r"[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}", batch_id
    ):
        raise LoadEvidenceError("Invalid batch ID")
    datetime.strptime(batch_id[:16], "%Y%m%dT%H%M%SZ")
    prefix = f"catalog/{environment}/batches/{batch_id}"
    return {
        "bucket": bucket,
        "environment": environment,
        "batchId": batch_id,
        "datasetVersion": dataset_version,
        "catalogVersion": f"catalog-{batch_id}",
        "prefix": prefix,
        "manifestKey": f"{prefix}/manifest.json",
    }


def _file_entry(root, role, prefix, records=None):
    relative = ROLE_PATHS[role]
    checksum, size = digest(root / relative)
    if size > MAX_OBJECT_BYTES:
        raise LoadEvidenceError("Object exceeds the v1 single-PUT limit")
    return {
        "role": role,
        "relativePath": relative,
        "key": f"{prefix}/{relative}",
        "sha256": checksum,
        "bytes": size,
        "records": records,
    }


def prepare_batch(
    products, run, references, output, *, bucket, environment, dataset_version, batch_id=None
):
    """Build raw bytes + loadable rows from the SAME #103 validation run; never rewrite source."""
    batch_id = batch_id or datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ-") + uuid4().hex[:8]
    identity = _identity(bucket, environment, dataset_version, batch_id)
    baseline = validation_baseline(run.summary)
    if baseline["loadableRows"] == 0:
        raise LoadEvidenceError(
            "Empty curated snapshots require a separate explicit deletion procedure"
        )
    expected_refs = set(run.summary["sources"]) - {"products"}
    if set(references) != expected_refs or not expected_refs <= set(ROLE_PATHS) - {
        "products",
        "curated_products",
        "validation_summary",
        "validation_results",
    }:
        raise LoadEvidenceError("Reference files must match all inputs used in validation")
    output = Path(output).absolute()
    repository = Path(__file__).resolve().parents[3]
    if output.resolve().is_relative_to(repository):
        raise LoadEvidenceError("Private batch output must be outside the Git repository")
    inputs = [Path(products).resolve(), *(Path(value).resolve() for value in references.values())]
    if (
        output.exists()
        or output.is_symlink()
        or any(path.is_relative_to(output.resolve()) for path in inputs)
    ):
        raise LoadEvidenceError("Use a new dedicated output directory separated from input files")
    output.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=f".{output.name}.prepare-", dir=output.parent)).resolve()
    try:
        files = []
        for role, source in {"products": products, **references}.items():
            target = staging / ROLE_PATHS[role]
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
            entry = _file_entry(
                staging, role, identity["prefix"], run.summary["sources"][role].get("records")
            )
            if entry["sha256"] != run.summary["sources"][role]["sha256"]:
                raise LoadEvidenceError("Input changed since validation")
            files.append(entry)
        raw = staging / ROLE_PATHS["products"]
        rows, _ = read_rows(raw)
        expected = {result.source_line: result for result in run.products}
        if len(expected) != len(rows) or {row.line for row in rows} != set(expected):
            raise LoadEvidenceError("Validation results do not match source rows")
        for row in rows:
            value_id = row.value.get("product_id") if row.value else None
            value_id = value_id if isinstance(value_id, str) else None
            if value_id != expected[row.line].product_id:
                raise LoadEvidenceError("Validation product ID differs from source")
        selected = {result.source_line for result in run.products if result.loadable}
        if len(selected) != baseline["loadableRows"]:
            raise LoadEvidenceError("Loadable row count differs from summary")
        curated = staging / ROLE_PATHS["curated_products"]
        curated.parent.mkdir()
        with raw.open("rb") as source, curated.open("wb") as target:
            for number, line in enumerate(source, 1):
                if number in selected:
                    target.write(line if line.endswith(b"\n") else line + b"\n")
        files.append(_file_entry(staging, "curated_products", identity["prefix"], len(selected)))
        summary_path = staging / ROLE_PATHS["validation_summary"]
        summary_path.parent.mkdir()
        _json(summary_path, run.summary)
        files.append(_file_entry(staging, "validation_summary", identity["prefix"]))
        results_path = staging / ROLE_PATHS["validation_results"]
        results_path.write_text(
            "".join(
                json.dumps(asdict(result), ensure_ascii=False) + "\n" for result in run.products
            ),
            encoding="utf-8",
        )
        files.append(
            _file_entry(staging, "validation_results", identity["prefix"], len(run.products))
        )
        manifest = {
            **identity,
            "formatVersion": FORMAT,
            "loadMode": "FULL_SNAPSHOT",
            "publishMode": "MANIFEST_LAST",
            "activationMode": "EXPLICIT_AFTER_RECONCILIATION",
            "deletionPolicy": "NO_AUTOMATIC_DELETIONS",
            "sourceSha256": baseline["sourceSha256"],
            "sourceRows": baseline["sourceRows"],
            "loadableRows": baseline["loadableRows"],
            "invalidProductRows": baseline["invalidProductRows"],
            "recommendationExcludedProductRows": baseline["recommendationExcludedProductRows"],
            "files": sorted(files, key=lambda value: value["role"]),
        }
        _json(staging / "manifest.json", manifest)
        verify_prepared_batch(staging)
        # Destination must remain new: an existing batch is never replaced or deleted.
        if output.exists():
            raise LoadEvidenceError("Output directory was created by another writer")
        os.rename(staging, output)
        return manifest
    finally:
        if staging.exists():
            if staging.parent != output.parent.resolve() or not staging.name.startswith(
                f".{output.name}.prepare-"
            ):
                raise RuntimeError("Refusing cleanup outside the owned staging directory")
            shutil.rmtree(staging)


def verify_prepared_batch(directory):
    root = Path(directory).resolve()
    if (root / "manifest.json").resolve() != (root / "manifest.json").absolute():
        raise LoadEvidenceError("Manifest symlinks are not allowed")
    manifest, _ = read_reference(root / "manifest.json")
    identity = _identity(
        manifest["bucket"], manifest["environment"], manifest["datasetVersion"], manifest["batchId"]
    )
    if (
        manifest.get("formatVersion") != FORMAT
        or manifest.get("loadMode") != "FULL_SNAPSHOT"
        or manifest.get("publishMode") != "MANIFEST_LAST"
        or manifest.get("activationMode") != "EXPLICIT_AFTER_RECONCILIATION"
        or manifest.get("deletionPolicy") != "NO_AUTOMATIC_DELETIONS"
        or any(manifest.get(key) != value for key, value in identity.items())
    ):
        raise LoadEvidenceError("Invalid immutable batch manifest")
    roles = set()
    for entry in manifest["files"]:
        role = entry["role"]
        if role in roles or role not in ROLE_PATHS:
            raise LoadEvidenceError("Invalid or duplicate artifact role")
        roles.add(role)
        if (
            entry["relativePath"] != ROLE_PATHS[role]
            or entry["key"] != f"{identity['prefix']}/{ROLE_PATHS[role]}"
        ):
            raise LoadEvidenceError("Artifact path differs from the canonical batch path")
        file = root / entry["relativePath"]
        if file.resolve() != file.absolute() or file.is_symlink():
            raise LoadEvidenceError("Artifact symlinks are not allowed")
        actual_sha, actual_size = digest(file)
        if (
            entry["sha256"] != actual_sha
            or type(entry["bytes"]) is not int
            or entry["bytes"] != actual_size
            or actual_size > MAX_OBJECT_BYTES
        ):
            raise LoadEvidenceError("Prepared artifact checksum or size mismatch")
    if (
        not {
            "products",
            "curated_products",
            "validation_summary",
            "validation_results",
            "allergen_dictionary",
        }
        <= roles
    ):
        raise LoadEvidenceError("Required artifacts missing")
    entries = {entry["role"]: entry for entry in manifest["files"]}
    summary, _ = read_reference(root / ROLE_PATHS["validation_summary"])
    baseline = validation_baseline(summary)
    for field in (
        "sourceSha256",
        "sourceRows",
        "loadableRows",
        "invalidProductRows",
        "recommendationExcludedProductRows",
    ):
        if type(manifest[field]) is not type(baseline[field]) or manifest[field] != baseline[field]:
            raise LoadEvidenceError("Manifest differs from validation summary")
    if set(summary["sources"]) != roles - {
        "curated_products",
        "validation_summary",
        "validation_results",
    }:
        raise LoadEvidenceError("Manifest reference set differs from validation summary")
    for role, source in summary["sources"].items():
        if (
            entries[role]["sha256"] != source["sha256"]
            or type(entries[role]["records"]) is not type(source.get("records"))
            or entries[role]["records"] != source.get("records")
        ):
            raise LoadEvidenceError("Input checksum differs from summary")
    raw, _ = read_rows(root / ROLE_PATHS["products"])
    decisions, _ = read_rows(root / ROLE_PATHS["validation_results"])
    if len(raw) != baseline["sourceRows"] or len(decisions) != len(raw):
        raise LoadEvidenceError("Source and validation result counts differ")
    selected_values = []
    for row, decision in zip(raw, decisions, strict=True):
        value = decision.value
        raw_id = row.value.get("product_id") if row.value else None
        raw_id = raw_id if isinstance(raw_id, str) else None
        if (
            decision.error
            or value is None
            or type(value.get("source_line")) is not int
            or value["source_line"] != row.line
            or value.get("product_id") != raw_id
            or type(value.get("loadable")) is not bool
        ):
            raise LoadEvidenceError("Source and validation row linkage differs")
        if value["loadable"]:
            selected_values.append(row.value)
    curated, _ = read_rows(root / ROLE_PATHS["curated_products"])
    ids = [row.value.get("product_id") if row.value and not row.error else None for row in curated]
    if (
        len(ids) != baseline["loadableRows"]
        or any(not isinstance(value, str) for value in ids)
        or len(set(ids)) != len(ids)
        or type(entries["curated_products"]["records"]) is not int
        or entries["curated_products"]["records"] != len(ids)
        or [row.value for row in curated] != selected_values
    ):
        raise LoadEvidenceError("Curated product count or ID mismatch")
    return manifest


def upload_plan(directory):
    """Data first, manifest last. This is a plan, NOT an S3 operation."""
    manifest = verify_prepared_batch(directory)
    manifest_sha, manifest_size = digest(Path(directory) / "manifest.json")
    files = [
        *manifest["files"],
        {
            "relativePath": "manifest.json",
            "key": manifest["manifestKey"],
            "sha256": manifest_sha,
            "bytes": manifest_size,
        },
    ]
    return {
        "status": "PREPARED_NOT_UPLOADED",
        "bucket": manifest["bucket"],
        "batchId": manifest["batchId"],
        "catalogVersion": manifest["catalogVersion"],
        "operations": [
            {
                "relativePath": entry["relativePath"],
                "key": entry["key"],
                "sha256": entry["sha256"],
                "bytes": entry["bytes"],
                "ifNoneMatch": "*",
                "serverSideEncryption": "AES256",
                "contentType": "application/x-ndjson"
                if entry["relativePath"].endswith(".jsonl")
                else "application/json",
                "checksumSHA256": base64.b64encode(bytes.fromhex(entry["sha256"])).decode("ascii"),
            }
            for entry in files
        ],
        "remoteAccessPerformed": False,
        "activationAllowed": False,
    }


def upload_receipt_evidence(directory, receipt):
    """Check an uploader's exported receipts; never mislabel a local plan as uploaded."""
    manifest, plan = verify_prepared_batch(directory), upload_plan(directory)
    if not isinstance(receipt, dict) or not isinstance(receipt.get("objects"), list):
        raise LoadEvidenceError("Invalid exported receipt shape")
    if (
        receipt.get("formatVersion") != RECEIPT_FORMAT
        or receipt.get("bucket") != manifest["bucket"]
        or receipt.get("batchId") != manifest["batchId"]
    ):
        raise LoadEvidenceError("Upload receipt identity mismatch")
    objects = receipt["objects"]
    indexed = {entry["key"]: entry for entry in objects}
    if len(indexed) != len(objects) or set(indexed) != {
        entry["key"] for entry in plan["operations"]
    }:
        raise LoadEvidenceError(
            "Receipts must cover exactly all data objects and the final manifest"
        )
    for expected in plan["operations"]:
        actual = indexed[expected["key"]]
        if (
            actual.get("sha256") != expected["sha256"]
            or type(actual.get("bytes")) is not int
            or actual["bytes"] != expected["bytes"]
            or actual.get("checksumType") != "FULL_OBJECT"
            or not isinstance(actual.get("versionId"), str)
            or not actual["versionId"].strip()
            or actual["versionId"] == "null"
        ):
            raise LoadEvidenceError("Unverified checksum, size or object VersionId")
    return {
        "evidenceKind": "LOCAL_EXPORT",
        "batchId": manifest["batchId"],
        "sourceSha256": manifest["sourceSha256"],
        "catalogVersion": manifest["catalogVersion"],
        "s3": {
            "batchId": manifest["batchId"],
            "sourceSha256": manifest["sourceSha256"],
            "catalogVersion": manifest["catalogVersion"],
            "scope": "BATCH_PRODUCT_ROWS",
            "productRows": manifest["loadableRows"],
            "differenceReasons": [],
            "manifestKey": manifest["manifestKey"],
            "manifestVersionId": indexed[manifest["manifestKey"]]["versionId"],
            "manifestSha256": plan["operations"][-1]["sha256"],
            "receiptCheckedLocallyOnly": True,
        },
        "catalogDb": None,
    }
