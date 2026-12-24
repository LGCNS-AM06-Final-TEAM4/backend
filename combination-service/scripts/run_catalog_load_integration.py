"""Explicit operator CLI for #172; credentials come from role/provider chain and process env only."""

import argparse
import asyncio
import importlib.util
import json
import os
import sys
from datetime import UTC, datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from app.data_pipeline.catalog_integration import (
    IntegrationError,
    _nonfinite,
    _unique_object,
    capture_candidates,
    check_bucket,
    prepared_contract,
    upload_prepared_batch,
    verify_s3_receipt,
)


def read_json(path):
    return json.loads(
        Path(path).read_text(encoding="utf-8-sig"),
        parse_constant=_nonfinite,
        object_pairs_hook=_unique_object,
    )


def private_output(path, value):
    path = Path(path).absolute()
    if path.resolve().is_relative_to(ROOT.parent.resolve()):
        raise IntegrationError("EVIDENCE_OUTPUT_MUST_BE_OUTSIDE_REPOSITORY")
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x", encoding="utf-8") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write("\n")


def aws_client(region):
    if not region:
        raise IntegrationError("AWS_REGION_REQUIRED")
    try:
        import boto3
        from botocore.config import Config
    except ImportError:
        raise IntegrationError("AWS_SDK_NOT_INSTALLED") from None
    session = boto3.Session()
    try:
        if session.get_credentials() is None:
            raise IntegrationError("AWS_CREDENTIALS_NOT_AVAILABLE")
    except IntegrationError:
        raise
    except Exception:  # noqa: BLE001 -- Credential provider messages must remain private.
        raise IntegrationError("AWS_CREDENTIAL_PROVIDER_NOT_READY") from None
    return session.client(
        "s3",
        region_name=region,
        config=Config(
            connect_timeout=5, read_timeout=30, retries={"mode": "standard", "max_attempts": 3}
        ),
    )


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--operation",
        choices=["prerequisites", "bucket-check", "upload", "verify-s3", "probe"],
        default="prerequisites",
    )
    parser.add_argument("--package", type=Path)
    parser.add_argument("--receipt", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--region")
    parser.add_argument("--bucket")
    parser.add_argument("--expected-owner")
    parser.add_argument("--execute-upload", action="store_true")
    parser.add_argument("--catalog-base-url")
    parser.add_argument("--probe-input", type=Path)
    parser.add_argument("--catalog-db-evidence", type=Path)
    args = parser.parse_args()
    try:
        if args.operation == "prerequisites":
            ready = importlib.util.find_spec("app.data_pipeline.s3_catalog_batch") is not None
            result = {
                "pr171Available": ready,
                "awsSdkInstalled": importlib.util.find_spec("boto3") is not None,
                "remoteAccessPerformed": False,
                "catalogDbAccessPerformed": False,
                "status": "READY_FOR_CONFIGURATION" if ready else "WAITING_FOR_PR171",
            }
        elif args.operation == "bucket-check":
            if not args.bucket:
                raise IntegrationError("BUCKET_REQUIRED")
            client = aws_client(args.region)
            try:
                result = check_bucket(client, args.bucket, args.expected_owner)
            finally:
                client.close()
            if args.output:
                private_output(args.output, result)
        else:
            if args.package is None:
                raise IntegrationError("PREPARED_PACKAGE_REQUIRED")
            # Check merged #171 BEFORE creating a client or making any external request.
            prepared_contract(args.package)
            if args.output is not None and (
                args.output.exists() or args.output.resolve().is_relative_to(ROOT.parent.resolve())
            ):
                raise IntegrationError("USE_NEW_PRIVATE_EVIDENCE_OUTPUT")
            if args.operation == "upload":
                if not args.execute_upload or args.output is None:
                    raise IntegrationError(
                        "UPLOAD_REQUIRES_EXECUTE_FLAG_AND_PRIVATE_RECEIPT_OUTPUT"
                    )
                client = aws_client(args.region)
                try:
                    result = upload_prepared_batch(args.package, client, args.expected_owner)
                finally:
                    client.close()
            elif args.operation == "verify-s3":
                if args.receipt is None:
                    raise IntegrationError("UPLOAD_RECEIPT_REQUIRED")
                receipt = read_json(args.receipt)
                client = aws_client(args.region)
                try:
                    result = verify_s3_receipt(args.package, receipt, client, args.expected_owner)
                finally:
                    client.close()
                if args.catalog_db_evidence:
                    from app.data_pipeline.load_reconciliation import reconcile_load

                    evidence = result["batchEvidence"]
                    evidence["catalogDb"] = read_json(args.catalog_db_evidence)
                    result["reconciliation"] = reconcile_load(
                        read_json(args.package / "validation/summary.json"), evidence
                    )
            else:
                if args.probe_input is None or not args.catalog_base_url:
                    raise IntegrationError("CATALOG_PROBE_CONFIG_REQUIRED")
                from app.data_pipeline.candidate_verification import verify_candidate

                from app.data_pipeline.validation_pipeline import read_rows

                manifest = read_json(args.package / "manifest.json")
                config = read_json(args.probe_input)
                source_rows, _ = read_rows(args.package / "curated/products.jsonl")
                capture = capture_candidates(
                    args.catalog_base_url,
                    os.environ.get("INTERNAL_API_KEY"),
                    config["queryIngredient"],
                )
                batch = {
                    key: manifest[key] for key in ("batchId", "sourceSha256", "catalogVersion")
                }
                batch["evidenceKind"] = "LOCAL_EXPORT"
                evidence = {
                    key: batch[key] for key in ("batchId", "sourceSha256", "catalogVersion")
                }
                evidence.update(
                    semanticId=config["semanticId"],
                    queryIngredient=config["queryIngredient"],
                    sourceProductIds=[row.value["product_id"] for row in source_rows],
                    response={"httpStatus": capture.http_status, "body": capture.body},
                )
                result = {
                    "candidateVerification": asyncio.run(
                        verify_candidate(evidence, batch, config["calculationInput"])
                    ),
                    "remoteAccessPerformed": True,
                    "catalogGetOnly": True,
                }
            result["capturedAt"] = datetime.now(UTC).isoformat()
            if args.output:
                private_output(args.output, result)
        print(json.dumps(result, ensure_ascii=False, indent=2))
        if result.get("reconciliation", {}).get("status") == "INCOMPLETE":
            return 1
        if result.get("status") == "BUCKET_GUARDRAILS_NOT_READY":
            return 1
        if result.get("candidateVerification", {}).get("status") in (
            "DATA_NOT_READY",
            "INVALID_OR_UNAVAILABLE",
        ):
            return 1
        return 0 if result.get("status") != "WAITING_FOR_PR171" else 1
    except IntegrationError as error:
        print(json.dumps({"error": {"code": str(error)}, "completed": False}))
        return 2
    except Exception:  # noqa: BLE001 -- Last CLI boundary must not print private upstream errors.
        print(
            json.dumps(
                {"error": {"code": "INTEGRATION_INPUT_OR_OPERATION_FAILED"}, "completed": False}
            )
        )
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
