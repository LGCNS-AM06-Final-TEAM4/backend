"""SDK/HTTP adapters tested against deterministic fakes; no real AWS, DB, or internal key."""

import base64
import hashlib
import io
import json
import subprocess
import sys
from copy import deepcopy
from pathlib import Path

import httpx
import pytest

from app.data_pipeline import catalog_integration as integration
from app.services.combination_catalog import CatalogError, parse_cat_i02_response

ROOT = Path(__file__).parents[1]
OWNER = "123456789012"


class SDKError(Exception):
    def __init__(self, code):
        super().__init__("PRIVATE_UPSTREAM_ERROR")
        self.response = {"Error": {"Code": code}}


class FakeS3:
    def __init__(self):
        self.objects, self.writes, self.reads = {}, [], []
        self.versioning, self.block_public, self.fail_key = True, True, None

    def get_bucket_versioning(self, **kwargs):
        assert kwargs["ExpectedBucketOwner"] == OWNER
        return {"Status": "Enabled" if self.versioning else "Suspended"}

    def get_public_access_block(self, **kwargs):
        return {
            "PublicAccessBlockConfiguration": {
                key: self.block_public
                for key in (
                    "BlockPublicAcls",
                    "IgnorePublicAcls",
                    "BlockPublicPolicy",
                    "RestrictPublicBuckets",
                )
            }
        }

    def put_object(self, **kwargs):
        assert kwargs["ExpectedBucketOwner"] == OWNER and kwargs["IfNoneMatch"] == "*"
        assert "ACL" not in kwargs and kwargs["ServerSideEncryption"] == "AES256"
        key = kwargs["Key"]
        if key == self.fail_key:
            raise SDKError("AccessDenied")
        if key in self.objects:
            raise SDKError("PreconditionFailed")
        data = kwargs["Body"].read()
        assert base64.b64encode(hashlib.sha256(data).digest()).decode() == kwargs["ChecksumSHA256"]
        version = "v-" + str(len(self.objects))
        self.objects[key] = (version, data)
        self.writes.append(key)
        return {"VersionId": version}

    def head_object(self, **kwargs):
        return {"VersionId": self.objects[kwargs["Key"]][0]}

    def get_object(self, **kwargs):
        assert kwargs["ExpectedBucketOwner"] == OWNER and kwargs["ChecksumMode"] == "ENABLED"
        version, data = self.objects[kwargs["Key"]]
        assert kwargs["VersionId"] == version
        self.reads.append((kwargs["Key"], kwargs["VersionId"]))
        return {"VersionId": version, "ServerSideEncryption": "AES256", "Body": io.BytesIO(data)}


@pytest.fixture
def prepared(tmp_path, monkeypatch):
    # #171 is intentionally not copied into this branch. This fixture models its public plan contract.
    operations = []
    for relative, value in [
        ("raw/products.jsonl", b'{"product_id":"0001002"}\n'),
        ("curated/products.jsonl", b'{"product_id":"0001002"}\n'),
        ("manifest.json", b'{"formatVersion":"catalog-source-batch-v1"}\n'),
    ]:
        path = tmp_path / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(value)
        operations.append(
            {
                "relativePath": relative,
                "key": "catalog/dev/batches/fixture/" + relative,
                "bytes": len(value),
                "sha256": hashlib.sha256(value).hexdigest(),
                "checksumSHA256": base64.b64encode(hashlib.sha256(value).digest()).decode(),
                "serverSideEncryption": "AES256",
                "contentType": "application/json",
            }
        )
    plan = {"bucket": "synthetic-private-catalog", "batchId": "fixture", "operations": operations}

    def validator(directory, receipt):
        assert len(receipt["objects"]) == len(operations)
        assert receipt["bucket"] == plan["bucket"] and receipt["batchId"] == plan["batchId"]
        return {"catalogDb": None, "s3": {"productRows": 1}}

    monkeypatch.setattr(
        integration, "prepared_contract", lambda directory: (deepcopy(plan), validator)
    )
    return tmp_path, plan


def test_upload_rehashes_version_pinned_objects_and_posts_manifest_last(prepared):
    directory, plan = prepared
    client = FakeS3()
    result = integration.upload_prepared_batch(directory, client, OWNER)
    assert client.writes == [item["key"] for item in plan["operations"]]
    assert client.writes[-1].endswith("manifest.json")
    assert result["remoteAccessPerformed"] is True and result["batchEvidence"]["catalogDb"] is None
    assert all(item["checksumType"] == "FULL_OBJECT" for item in result["receipt"]["objects"])
    assert len(client.reads) == 3


def test_identical_retry_reuses_existing_versions_without_overwrite(prepared):
    directory, _ = prepared
    client = FakeS3()
    first = integration.upload_prepared_batch(directory, client, OWNER)
    second = integration.upload_prepared_batch(directory, client, OWNER)
    assert first["receipt"] == second["receipt"] and len(client.writes) == 3


def test_existing_mismatched_payload_stops_before_manifest(prepared):
    directory, plan = prepared
    client = FakeS3()
    client.objects[plan["operations"][0]["key"]] = ("old-version", b"WRONG")
    with pytest.raises(integration.IntegrationError, match="S3_OBJECT_MISMATCH"):
        integration.upload_prepared_batch(directory, client, OWNER)
    assert client.writes == []


def test_failed_data_upload_never_publishes_manifest_or_leaks_sdk_message(prepared):
    directory, plan = prepared
    client = FakeS3()
    client.fail_key = plan["operations"][1]["key"]
    with pytest.raises(integration.IntegrationError) as error:
        integration.upload_prepared_batch(directory, client, OWNER)
    assert str(error.value) == "S3_UPLOAD_OR_VERIFICATION_FAILED"
    assert not any(key.endswith("manifest.json") for key in client.writes)


@pytest.mark.parametrize("guard", ["versioning", "block_public"])
def test_bucket_guardrails_are_read_only_and_required(prepared, guard):
    directory, _ = prepared
    client = FakeS3()
    setattr(client, guard, False)
    with pytest.raises(integration.IntegrationError, match="GUARDRAILS"):
        integration.upload_prepared_batch(directory, client, OWNER)
    assert client.writes == []


def test_receipt_verification_gets_pinned_versions_without_writes(prepared):
    directory, _ = prepared
    client = FakeS3()
    result = integration.upload_prepared_batch(directory, client, OWNER)
    before = list(client.writes)
    verified = integration.verify_s3_receipt(directory, result["receipt"], client, OWNER)
    assert verified["verifiedObjectCount"] == 3 and client.writes == before


def test_bucket_check_needs_no_prepared_package_and_never_writes():
    client = FakeS3()
    report = integration.check_bucket(client, "synthetic-private-catalog", OWNER)
    assert report["status"] == "BUCKET_GUARDRAILS_READY" and client.writes == []
    assert report["cloudFrontPrefixPolicyAssessed"] is False


def test_conditional_conflict_retries_are_bounded_and_no_manifest_is_written(prepared):
    class Conflicts(FakeS3):
        calls = 0

        def put_object(self, **kwargs):
            self.calls += 1
            raise SDKError("ConditionalRequestConflict")

    client = Conflicts()
    with pytest.raises(integration.IntegrationError, match="S3_UPLOAD_OR_VERIFICATION_FAILED"):
        integration.upload_prepared_batch(prepared[0], client, OWNER)
    assert client.calls == 3 and client.writes == []


def test_unversioned_put_stops_before_manifest(prepared):
    class Unversioned(FakeS3):
        def put_object(self, **kwargs):
            super().put_object(**kwargs)
            return {"VersionId": "null"}

    client = Unversioned()
    with pytest.raises(integration.IntegrationError, match="VERSION_ID_REQUIRED"):
        integration.upload_prepared_batch(prepared[0], client, OWNER)
    assert len(client.writes) == 1 and not client.writes[0].endswith("manifest.json")


@pytest.mark.parametrize("owner", [None, "", "123", "credentials"])
def test_owner_must_be_explicit_account_id(prepared, owner):
    with pytest.raises(integration.IntegrationError, match="OWNER_REQUIRED"):
        integration.upload_prepared_batch(prepared[0], FakeS3(), owner)


def http_client(status, body, assertions=None):
    def handle(request):
        assert request.url.path == "/internal/v1/products/candidates"
        assert request.url.params["ingredient"] == "쌀"
        assert request.headers["X-Internal-Key"] == "test-only-key"
        if assertions:
            assertions(request)
        return httpx.Response(status, json=body)

    return httpx.Client(transport=httpx.MockTransport(handle))


@pytest.mark.parametrize(
    "status,body",
    [
        (200, {"success": True, "data": {"items": []}, "error": None}),
        (503, {"success": False, "data": None, "error": {"code": "INGREDIENT_DATA_NOT_READY"}}),
    ],
)
def test_live_capture_keeps_empty_and_not_ready_distinct_without_body_in_repr(status, body):
    with http_client(status, body) as client:
        capture = integration.capture_candidates(
            "http://catalog-service:8082", "test-only-key", "쌀", client=client
        )
    assert capture.http_status == status and "body=" not in repr(capture)
    if status == 200:
        assert parse_cat_i02_response(capture.http_status, capture.body) == ()
    else:
        with pytest.raises(CatalogError, match="CATALOG_DATA_NOT_READY"):
            parse_cat_i02_response(capture.http_status, capture.body)


@pytest.mark.parametrize("status", [301, 302, 401, 403, 500])
def test_redirects_and_auth_failures_are_not_forwarded_or_leaked(status):
    with (
        http_client(status, {"message": "PRIVATE_PRODUCT_AND_KEY"}) as client,
        pytest.raises(integration.IntegrationError) as error,
    ):
        integration.capture_candidates(
            "http://catalog-service", "test-only-key", "쌀", client=client
        )
    assert str(error.value) == f"CATALOG_HTTP_{status}"


@pytest.mark.parametrize(
    "url",
    [
        "http://public.example",
        "https://user:password@example.com",
        "https://example.com/?secret=x",
        "file:///private",
        "https://example.com/api",
    ],
)
def test_probe_refuses_unsafe_url_forms(url):
    with pytest.raises(integration.IntegrationError):
        integration.capture_candidates(url, "test-only-key", "쌀")


@pytest.mark.parametrize("payload", [b"{invalid", b'{"data":1,"data":2}', b'{"value":NaN}', b"[]"])
def test_invalid_or_ambiguous_http_json_is_not_captured(payload):
    with (
        httpx.Client(
            transport=httpx.MockTransport(lambda request: httpx.Response(200, content=payload))
        ) as client,
        pytest.raises(integration.IntegrationError),
    ):
        integration.capture_candidates(
            "http://catalog-service", "test-only-key", "쌀", client=client
        )


def test_timeout_and_oversized_http_body_do_not_leak_private_data():
    def timeout(request):
        raise httpx.ReadTimeout("PRIVATE_KEY_IN_UPSTREAM_MESSAGE")

    with (
        httpx.Client(transport=httpx.MockTransport(timeout)) as client,
        pytest.raises(integration.IntegrationError) as error,
    ):
        integration.capture_candidates(
            "http://catalog-service", "test-only-key", "쌀", client=client
        )
    assert str(error.value) == "CATALOG_TRANSPORT_OR_RESPONSE_INVALID"
    with (
        httpx.Client(
            transport=httpx.MockTransport(
                lambda request: httpx.Response(200, content=b"x" * (2 * 1024 * 1024 + 1))
            )
        ) as client,
        pytest.raises(integration.IntegrationError, match="RESPONSE_TOO_LARGE"),
    ):
        integration.capture_candidates(
            "http://catalog-service", "test-only-key", "쌀", client=client
        )


def test_prerequisites_command_does_not_access_network_or_claim_completion():
    result = subprocess.run(
        [sys.executable, str(ROOT / "scripts/run_catalog_load_integration.py")],
        capture_output=True,
        text=True,
        encoding="utf-8",
        check=False,
    )
    assert result.returncode in (0, 1), result.stderr
    output = json.loads(result.stdout)
    assert output["remoteAccessPerformed"] is False and output["catalogDbAccessPerformed"] is False
    assert output["status"] in ("READY_FOR_CONFIGURATION", "WAITING_FOR_PR171")
