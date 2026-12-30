"""The private recipe file from S3. A made-up file and a fake client: no AWS, no real data."""

import asyncio
import hashlib
import io
import json
import logging
import time
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.core.config import Settings
from app.main import create_app
from app.services import generation_download
from app.services.generation_sources import recipe_inputs
from app.workers import generation as worker
from tests.generation_data_sample import source

DATA = json.dumps(source(), ensure_ascii=False).encode()
ACCOUNT = "123456789012"


class AccessDenied(Exception):
    response = {"Error": {"Code": "AccessDenied", "Message": f"arn:aws:iam::{ACCOUNT}:role/x"}}


class FakeS3:
    def __init__(self, *results):
        self.results, self.calls = list(results), []

    def get_object(self, **call):
        self.calls.append(call)
        result = self.results.pop(0) if len(self.results) > 1 else self.results[0]
        if isinstance(result, Exception):
            raise result
        return {"Body": io.BytesIO(result)}


def settings(tmp_path, **changes):
    return Settings(_env_file=None, **{
        "db_password": "test", "generation_data_path": str(tmp_path / "data" / "generation-data.json"),
        "generation_data_bucket": "made-up", "generation_data_key": "private/combination/test.json",
        "generation_data_sha256": hashlib.sha256(DATA).hexdigest(),
        "s3_expected_bucket_owner": ACCOUNT, **changes,
    })


@pytest.fixture
def s3(monkeypatch):
    def use(*results):
        client = FakeS3(*results)
        monkeypatch.setattr("boto3.client", lambda *args, **kwargs: client)
        return client
    return use


def test_the_checked_file_is_what_generation_reads(tmp_path, s3):
    client, config = s3(DATA), settings(tmp_path)
    generation_download.download(config)
    assert recipe_inputs(config).source.catalogVersion == "catalog-test"
    assert client.calls == [{"Bucket": "made-up", "Key": "private/combination/test.json",
                             "ExpectedBucketOwner": ACCOUNT}]


@pytest.mark.parametrize("changes, body", [
    ({}, DATA + b" "),
    ({"generation_data_sha256": ""}, DATA),
    ({"generation_data_key": ""}, DATA),
])
def test_an_unexpected_file_is_never_written(tmp_path, s3, changes, body):
    s3(body)
    with pytest.raises(ValueError):
        generation_download.download(settings(tmp_path, **changes))
    assert not (tmp_path / "data").exists()


def test_a_file_over_the_limit_is_refused(tmp_path, s3, monkeypatch):
    s3(DATA)
    monkeypatch.setattr(generation_download, "MAX_BYTES", len(DATA) - 1)
    with pytest.raises(ValueError, match="too large"):
        generation_download.download(settings(tmp_path))


def test_it_retries_and_logs_neither_the_account_nor_the_data(tmp_path, s3, monkeypatch, caplog):
    s3(AccessDenied(), DATA + b" ", DATA)
    monkeypatch.setattr(generation_download, "RETRY_SECONDS", (0,))
    config = settings(tmp_path)
    with caplog.at_level(logging.WARNING):
        asyncio.run(generation_download.download_until_ready(config))
    assert recipe_inputs(config) is not None
    assert "AccessDenied" in caplog.text and "SHA-256 mismatch" in caplog.text
    assert ACCOUNT not in caplog.text and "돼지고기" not in caplog.text


def test_the_api_starts_and_stops_without_the_file(tmp_path, s3, monkeypatch):
    s3(AccessDenied())
    monkeypatch.setattr(generation_download, "STARTUP_WAIT_SECONDS", 0.2)
    config = settings(tmp_path, event_consumer_enabled=False)
    with TestClient(create_app(config)) as client:
        assert client.get("/actuator/health").status_code == 200
        assert recipe_inputs(config) is None


def test_the_api_reads_a_file_that_arrives_late(tmp_path, s3, monkeypatch):
    s3(AccessDenied(), DATA)
    monkeypatch.setattr(generation_download, "STARTUP_WAIT_SECONDS", 0.05)
    monkeypatch.setattr(generation_download, "RETRY_SECONDS", (0.5,))
    config = settings(tmp_path, event_consumer_enabled=False)
    with TestClient(create_app(config)):
        assert recipe_inputs(config) is None  # asked too early; this must not be remembered
        deadline = time.monotonic() + 5
        while recipe_inputs(config) is None and time.monotonic() < deadline:
            time.sleep(0.05)
        assert recipe_inputs(config).source.catalogVersion == "catalog-test"


def test_the_file_is_there_when_the_api_starts(tmp_path, s3):
    s3(DATA)
    config = settings(tmp_path, event_consumer_enabled=False)
    with TestClient(create_app(config)):
        assert recipe_inputs(config) is not None


@pytest.mark.parametrize("bucket", ["made-up", ""])
def test_the_worker_has_the_file_before_it_takes_a_job(tmp_path, s3, monkeypatch, bucket):
    client = s3(AccessDenied(), DATA)
    monkeypatch.setattr(generation_download, "RETRY_SECONDS", (0,))
    config, seen = settings(tmp_path, generation_data_bucket=bucket), []
    if not bucket:  # local Compose mounts the file instead
        path = Path(config.generation_data_path)
        path.parent.mkdir()
        path.write_bytes(DATA)

    async def run_one(repository, candidates, sides):
        seen.append(candidates.product_ids)

    monkeypatch.setattr(worker, "get_settings", lambda: config)
    monkeypatch.setattr("app.services.generation_sources.get_settings", lambda: config)
    monkeypatch.setattr(worker, "get_session_local", lambda: None)
    monkeypatch.setattr(worker, "run_one", run_one)
    monkeypatch.setattr("sys.argv", [
        "generation", "--once", "--candidate-factory", "app.services.generation_sources:create_candidates"])
    asyncio.run(worker.main())
    assert seen == [{key: row["productIds"] for key, row in source()["ingredients"].items()}]
    assert len(client.calls) == (2 if bucket else 0)


def test_it_is_off_by_default(tmp_path, monkeypatch):
    monkeypatch.setattr("boto3.client", lambda *a, **k: pytest.fail("S3 must not be used"))
    config = settings(tmp_path, generation_data_bucket="")
    assert asyncio.run(generation_download.start_download(config)) is None
