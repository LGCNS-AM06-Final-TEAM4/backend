"""Explicit #172 integration adapters. No AWS credentials, HTTP bodies or product values in logs."""

import hashlib
import json
import re
from dataclasses import dataclass, field
from decimal import Decimal
from pathlib import Path
from urllib.parse import urlsplit

import httpx


class IntegrationError(RuntimeError):
    pass


def prepared_contract(directory):
    try:
        from app.data_pipeline.s3_catalog_batch import upload_plan, upload_receipt_evidence
    except ModuleNotFoundError:
        raise IntegrationError("PR171_NOT_READY") from None
    try:
        return upload_plan(directory), upload_receipt_evidence
    except (ValueError, KeyError, TypeError, OSError):
        raise IntegrationError("PREPARED_BATCH_INVALID") from None


def _version(value):
    if not isinstance(value, str) or not value.strip() or value == "null" or value != value.strip():
        raise IntegrationError("S3_VERSION_ID_REQUIRED")
    return value


def _owner(value):
    if not isinstance(value, str) or not re.fullmatch(r"[0-9]{12}", value):
        raise IntegrationError("EXPECTED_BUCKET_OWNER_REQUIRED")


def _verified_object(client, bucket, owner, operation, version=None):
    if version is None:
        head = client.head_object(Bucket=bucket, Key=operation["key"], ExpectedBucketOwner=owner)
        version = _version(head.get("VersionId"))
    response = client.get_object(
        Bucket=bucket,
        Key=operation["key"],
        VersionId=version,
        ExpectedBucketOwner=owner,
        ChecksumMode="ENABLED",
    )
    body = response["Body"]
    checksum, size = hashlib.sha256(), 0
    try:
        if (
            _version(response.get("VersionId")) != version
            or response.get("ServerSideEncryption") != "AES256"
        ):
            raise IntegrationError("S3_VERSION_OR_ENCRYPTION_MISMATCH")
        for chunk in iter(lambda: body.read(1024 * 1024), b""):
            size += len(chunk)
            if size > operation["bytes"]:
                raise IntegrationError("S3_OBJECT_MISMATCH")
            checksum.update(chunk)
    finally:
        body.close()
    if size != operation["bytes"] or checksum.hexdigest() != operation["sha256"]:
        raise IntegrationError("S3_OBJECT_MISMATCH")
    return {
        "key": operation["key"],
        "versionId": version,
        "sha256": checksum.hexdigest(),
        "bytes": size,
        "checksumType": "FULL_OBJECT",
    }


def _error_code(error):
    response = getattr(error, "response", {})
    return response.get("Error", {}).get("Code") if isinstance(response, dict) else None


def check_bucket(client, bucket, expected_owner):
    """Read-only guardrails, independent of PR #171 and any dataset file."""
    _owner(expected_owner)
    try:
        versioning = client.get_bucket_versioning(Bucket=bucket, ExpectedBucketOwner=expected_owner)
        public = client.get_public_access_block(Bucket=bucket, ExpectedBucketOwner=expected_owner)
        required = (
            "BlockPublicAcls",
            "IgnorePublicAcls",
            "BlockPublicPolicy",
            "RestrictPublicBuckets",
        )
        blocks = all(
            public.get("PublicAccessBlockConfiguration", {}).get(key) is True for key in required
        )
        ready = versioning.get("Status") == "Enabled" and blocks
        return {
            "bucket": bucket,
            "versioningEnabled": versioning.get("Status") == "Enabled",
            "allPublicAccessBlocksEnabled": blocks,
            "status": "BUCKET_GUARDRAILS_READY" if ready else "BUCKET_GUARDRAILS_NOT_READY",
            "remoteAccessPerformed": True,
            "cloudFrontPrefixPolicyAssessed": False,
        }
    except Exception:  # noqa: BLE001 -- Never expose third-party SDK messages.
        raise IntegrationError("S3_BUCKET_PREFLIGHT_FAILED") from None


def upload_prepared_batch(directory, client, expected_owner):
    """Only explicit callers write objects; bucket configuration is never changed."""
    _owner(expected_owner)
    plan, receipt_validator = prepared_contract(directory)
    try:
        bucket = plan["bucket"]
        if check_bucket(client, bucket, expected_owner)["status"] != "BUCKET_GUARDRAILS_READY":
            raise IntegrationError("S3_BUCKET_GUARDRAILS_NOT_READY")
        receipts = []
        for operation in plan["operations"]:  # #171 plan guarantees manifest LAST
            version = None
            for attempt in range(3):
                try:
                    with (Path(directory) / operation["relativePath"]).open("rb") as source:
                        response = client.put_object(
                            Bucket=bucket,
                            Key=operation["key"],
                            Body=source,
                            ExpectedBucketOwner=expected_owner,
                            IfNoneMatch="*",
                            ServerSideEncryption=operation["serverSideEncryption"],
                            ContentType=operation["contentType"],
                            ChecksumAlgorithm="SHA256",
                            ChecksumSHA256=operation["checksumSHA256"],
                        )
                    version = _version(response.get("VersionId"))
                    break
                except Exception as error:
                    if _error_code(error) == "PreconditionFailed":
                        break  # Exact existing object must be rehashed before treating as a retry.
                    if _error_code(error) == "ConditionalRequestConflict" and attempt < 2:
                        continue
                    raise
            receipts.append(_verified_object(client, bucket, expected_owner, operation, version))
        receipt = {
            "formatVersion": "catalog-s3-upload-receipt-v1",
            "bucket": bucket,
            "batchId": plan["batchId"],
            "objects": receipts,
        }
        evidence = receipt_validator(directory, receipt)
        return {"receipt": receipt, "batchEvidence": evidence, "remoteAccessPerformed": True}
    except IntegrationError:
        raise
    except Exception:  # noqa: BLE001 -- SDK messages may contain private request data.
        # Never stringify SDK errors: they may contain endpoints, request data or signed URLs.
        raise IntegrationError("S3_UPLOAD_OR_VERIFICATION_FAILED") from None


def verify_s3_receipt(directory, receipt, client, expected_owner):
    """GET exact receipt VersionIds, hash actual bytes again. No write or list operation."""
    _owner(expected_owner)
    plan, validator = prepared_contract(directory)
    try:
        evidence = validator(directory, receipt)
        versions = {item["key"]: item["versionId"] for item in receipt["objects"]}
        for operation in plan["operations"]:
            _verified_object(
                client, plan["bucket"], expected_owner, operation, versions[operation["key"]]
            )
        return {
            "batchEvidence": evidence,
            "remoteAccessPerformed": True,
            "verifiedObjectCount": len(plan["operations"]),
        }
    except IntegrationError:
        raise
    except Exception:  # noqa: BLE001 -- Sanitize third-party SDK failures.
        raise IntegrationError("S3_RECEIPT_VERIFICATION_FAILED") from None


@dataclass(frozen=True)
class CandidateCapture:
    http_status: int
    body: dict = field(repr=False)


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON key")
        result[key] = value
    return result


def _nonfinite(_value):
    raise ValueError("nonfinite JSON number")


def capture_candidates(base_url, internal_key, ingredient, *, client=None):
    """Read only CAT-I02, no redirect or raw capture file. Secret is taken from process env by CLI."""
    parsed = urlsplit(base_url)
    if (
        parsed.scheme not in ("http", "https")
        or not parsed.hostname
        or parsed.username
        or parsed.password
        or parsed.query
        or parsed.fragment
        or parsed.path not in ("", "/")
    ):
        raise IntegrationError("CATALOG_BASE_URL_INVALID")
    host = parsed.hostname
    if parsed.scheme == "http" and not (
        host in ("localhost", "127.0.0.1", "::1", "catalog-service") or host.endswith(".internal")
    ):
        raise IntegrationError("CATALOG_HTTP_REQUIRES_INTERNAL_HOST")
    if (
        not isinstance(internal_key, str)
        or not internal_key.strip()
        or "\n" in internal_key
        or "\r" in internal_key
        or not isinstance(ingredient, str)
        or not ingredient.strip()
    ):
        raise IntegrationError("CATALOG_PROBE_INPUT_REQUIRED")
    own_client = client is None
    http = client or httpx.Client(timeout=10, follow_redirects=False)
    try:
        with http.stream(
            "GET",
            base_url.rstrip("/") + "/internal/v1/products/candidates",
            params={"ingredient": ingredient, "excludeSoldOut": "true", "size": 20},
            headers={"X-Internal-Key": internal_key},
            follow_redirects=False,
            timeout=10,
        ) as response:
            if response.status_code not in (200, 503):
                raise IntegrationError(f"CATALOG_HTTP_{response.status_code}")
            data = bytearray()
            for chunk in response.iter_bytes():
                data.extend(chunk)
                if len(data) > 2 * 1024 * 1024:
                    raise IntegrationError("CATALOG_RESPONSE_TOO_LARGE")
            body = json.loads(
                data,
                parse_float=Decimal,
                parse_constant=_nonfinite,
                object_pairs_hook=_unique_object,
            )
            if not isinstance(body, dict):
                raise IntegrationError("CATALOG_RESPONSE_INVALID")
            return CandidateCapture(response.status_code, body)
    except IntegrationError:
        raise
    except (httpx.HTTPError, ValueError, TypeError):
        raise IntegrationError("CATALOG_TRANSPORT_OR_RESPONSE_INVALID") from None
    finally:
        if own_client:
            http.close()
