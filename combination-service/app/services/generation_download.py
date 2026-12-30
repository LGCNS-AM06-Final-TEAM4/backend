"""Copy the private recipe file from S3 to GENERATION_DATA_PATH before the API reads it.

Off unless GENERATION_DATA_BUCKET is set. The API must start without the file, so a failure is only
logged and tried again; until then generation answers 503 as it does without a file.
The worker checks that the path is set but never reads the file, so it does not download.
"""

import asyncio
import hashlib
import logging
import os
from pathlib import Path

from app.core.config import Settings

log = logging.getLogger(__name__)

MAX_BYTES = 50 * 1024 * 1024
RETRY_SECONDS = (5, 30, 300)  # then every 300 seconds
STARTUP_WAIT_SECONDS = 15


def download(settings: Settings, client=None) -> None:
    """Write the file only when its SHA-256 is the expected one. Raises on any problem."""
    expected = settings.generation_data_sha256.strip().lower()
    if not (settings.generation_data_key and settings.generation_data_path and len(expected) == 64):
        raise ValueError("GENERATION_DATA_KEY, GENERATION_DATA_PATH and GENERATION_DATA_SHA256 are required")
    if client is None:
        import boto3  # Slow to load and only needed when the file comes from S3.
        from botocore.config import Config

        # On ECS the SDK finds the task role by itself.
        client = boto3.client(
            "s3", region_name=settings.aws_default_region,
            config=Config(connect_timeout=3, read_timeout=5, retries={"total_max_attempts": 2}),
        )
    owner = settings.s3_expected_bucket_owner
    body = client.get_object(
        Bucket=settings.generation_data_bucket, Key=settings.generation_data_key,
        **({"ExpectedBucketOwner": owner} if owner else {}),
    )["Body"]
    try:
        data = body.read(MAX_BYTES + 1)
    finally:
        body.close()
    if len(data) > MAX_BYTES:
        raise ValueError("generation data is too large")
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError("generation data SHA-256 mismatch")
    path = Path(settings.generation_data_path)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    partial = path.with_name(path.name + ".part")
    partial.write_bytes(data)
    os.replace(partial, path)  # a reader never sees half a file


async def download_until_ready(settings: Settings) -> None:
    attempt = 0
    while True:
        try:
            await asyncio.to_thread(download, settings)
            # WARNING because the API process does not print INFO.
            log.warning("Generation data is ready")
            return
        except Exception as error:  # noqa: BLE001 - the API keeps running without the file
            delay = RETRY_SECONDS[min(attempt, len(RETRY_SECONDS) - 1)]
            attempt += 1
            # An AWS error message can hold the account ID, so only its code is logged.
            code = getattr(error, "response", {}).get("Error", {}).get("Code")
            reason = code or (str(error) if type(error) is ValueError else type(error).__name__)
            log.error("Generation data download failed (%s); retrying in %ss", reason, delay)
            await asyncio.sleep(delay)


async def start_download(settings: Settings) -> asyncio.Task | None:
    """Give the first try a moment so a new task is not healthy before its file is there."""
    if not settings.generation_data_bucket:
        return None
    task = asyncio.create_task(download_until_ready(settings), name="generation-data-download")
    await asyncio.wait({task}, timeout=STARTUP_WAIT_SECONDS)
    return task
