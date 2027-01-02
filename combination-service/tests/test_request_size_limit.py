import json
from collections.abc import AsyncIterator

import pytest
from fastapi import BackgroundTasks, FastAPI
from httpx import ASGITransport, AsyncClient
from pydantic import ValidationError

from app.api.common import (
    DEFAULT_MAX_REQUEST_BODY_BYTES,
    RequestBodySizeLimitMiddleware,
    exceeds_declared_content_length,
)
from app.api.voice import MAX_BYTES as VOICE_MAX_BYTES
from app.core.config import Settings
from app.core.metrics import HTTP_REQUESTS_TOTAL
from app.main import PrometheusMetricsMiddleware, create_app
from app.schemas.openapi import ErrorResponse

ONE_MIB = 1024 * 1024
EXPECTED_413 = {
    "success": False,
    "data": None,
    "error": {
        "code": "PAYLOAD_TOO_LARGE",
        "message": "보낸 내용이 너무 큽니다.",
    },
}
REQUESTS_URL = "/api/v1/ai-shopping/requests"
VOICE_URL = "/api/v1/ai-shopping/transcriptions"


def _json_payload_of_exact_size(target_bytes: int) -> bytes:
    prefix = b'{"inputType":"TEXT","utterance":"\xec\xa7\x91\xeb\x93\xa4\xec\x9d\xb4 4\xeb\xaa\x85","cookMode":"COOK"'
    suffix = b"}"
    pad = target_bytes - len(prefix) - len(suffix)
    assert pad >= 0
    payload = prefix + (b" " * pad) + suffix
    assert len(payload) == target_bytes
    return payload


def _metric_count(method: str, path: str, status: int) -> float:
    return HTTP_REQUESTS_TOTAL.labels(method=method, path=path, status=str(status))._value.get()


async def _invoke_asgi(
    app,
    *,
    method: str,
    path: str,
    headers: list[tuple[bytes, bytes]],
    chunks: list[bytes],
) -> tuple[int, dict[str, str], bytes, int]:
    consumed = 0
    sent_status = 0
    sent_headers: dict[str, str] = {}
    sent_body = bytearray()

    async def receive():
        nonlocal consumed
        if consumed < len(chunks):
            chunk = chunks[consumed]
            consumed += 1
            return {
                "type": "http.request",
                "body": chunk,
                "more_body": consumed < len(chunks),
            }
        return {"type": "http.request", "body": b"", "more_body": False}

    async def send(message):
        nonlocal sent_status
        if message["type"] == "http.response.start":
            sent_status = int(message["status"])
            for k, v in message.get("headers", ()):
                sent_headers[k.decode("latin-1").lower()] = v.decode("latin-1")
        elif message["type"] == "http.response.body":
            sent_body.extend(message.get("body", b""))

    scope = {
        "type": "http",
        "asgi": {"version": "3.0", "spec_version": "2.3"},
        "http_version": "1.1",
        "method": method,
        "scheme": "http",
        "path": path,
        "raw_path": path.encode("ascii"),
        "query_string": b"",
        "headers": headers,
    }
    await app(scope, receive, send)
    return sent_status, sent_headers, bytes(sent_body), consumed


def test_max_request_body_bytes_settings_default_override_and_validation(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.delenv("MAX_REQUEST_BODY_BYTES", raising=False)
    default_cfg = Settings(_env_file=None, db_password="test")
    assert default_cfg.max_request_body_bytes == ONE_MIB
    assert DEFAULT_MAX_REQUEST_BODY_BYTES == ONE_MIB

    monkeypatch.setenv("MAX_REQUEST_BODY_BYTES", "2048")
    overridden = Settings(_env_file=None, db_password="test")
    assert overridden.max_request_body_bytes == 2048

    for invalid in (0, -1):
        with pytest.raises(ValidationError):
            Settings(_env_file=None, db_password="test", max_request_body_bytes=invalid)


def test_exceeds_declared_content_length_edge_cases() -> None:
    assert exceeds_declared_content_length([(b"content-length", b"1048576")], ONE_MIB) is False
    assert exceeds_declared_content_length([(b"content-length", b"1048577")], ONE_MIB) is True
    assert exceeds_declared_content_length([(b"content-length", b"9" * 5000)], ONE_MIB) is True
    assert exceeds_declared_content_length([(b"content-length", b"0" * 30 + b"10")], ONE_MIB) is False
    assert (
        exceeds_declared_content_length(
            [(b"content-length", b"10"), (b"content-length", b"1048577")], ONE_MIB
        )
        is True
    )
    assert exceeds_declared_content_length([(b"content-length", b"invalid")], ONE_MIB) is False
    assert exceeds_declared_content_length([(b"content-length", b"-1")], ONE_MIB) is False


@pytest.mark.parametrize("size", [ONE_MIB - 1, ONE_MIB])
def test_general_request_allows_up_to_exact_1mib_limit(shopping, size: int) -> None:
    client, _ = shopping
    payload = _json_payload_of_exact_size(size)
    response = client.post(
        REQUESTS_URL,
        content=payload,
        headers={"Content-Type": "application/json"},
    )
    assert response.status_code == 201
    assert response.json()["data"]["conditions"]["headcount"] == 4


@pytest.mark.asyncio
async def test_declared_content_length_over_1mib_returns_413_without_reading_body(shopping) -> None:
    client, _ = shopping
    app = client.app
    before_413 = _metric_count("POST", "unmatched", 413)
    before_400 = _metric_count("POST", "unmatched", 400)

    status, headers, raw_body, consumed = await _invoke_asgi(
        app,
        method="POST",
        path=REQUESTS_URL,
        headers=[
            (b"content-type", b"application/json"),
            (b"content-length", str(ONE_MIB + 1).encode("ascii")),
            (b"x-user-id", b"user-a"),
        ],
        chunks=[b"x" * (ONE_MIB + 1)],
    )

    assert status == 413
    assert "application/json" in headers["content-type"]
    body = json.loads(raw_body)
    assert body == EXPECTED_413
    ErrorResponse.model_validate(body)
    assert consumed == 0
    assert _metric_count("POST", "unmatched", 413) == before_413 + 1
    assert _metric_count("POST", "unmatched", 400) == before_400


@pytest.mark.asyncio
async def test_chunked_stream_over_1mib_stops_without_consuming_remaining_chunks(shopping) -> None:
    client, _ = shopping
    app = client.app
    before_413 = _metric_count("POST", REQUESTS_URL, 413)
    before_400 = _metric_count("POST", REQUESTS_URL, 400)
    before_500 = _metric_count("POST", REQUESTS_URL, 500)

    chunks = [
        b'{"inputType":"TEXT","utterance":"' + b"a" * (512 * 1024),
        b"b" * (512 * 1024 + 1),
        b"SHOULD_NOT_BE_READ_CHUNK_3",
        b"SHOULD_NOT_BE_READ_CHUNK_4",
    ]
    status, headers, raw_body, consumed = await _invoke_asgi(
        app,
        method="POST",
        path=REQUESTS_URL,
        headers=[
            (b"content-type", b"application/json"),
            (b"x-user-id", b"user-a"),
        ],
        chunks=chunks,
    )

    assert status == 413
    assert "application/json" in headers["content-type"]
    body = json.loads(raw_body)
    assert body == EXPECTED_413
    ErrorResponse.model_validate(body)
    assert consumed == 2
    assert _metric_count("POST", REQUESTS_URL, 413) == before_413 + 1
    assert _metric_count("POST", REQUESTS_URL, 400) == before_400
    assert _metric_count("POST", REQUESTS_URL, 500) == before_500


@pytest.mark.asyncio
@pytest.mark.parametrize("claimed_length", [16, ONE_MIB])
async def test_lying_content_length_stream_over_1mib_stops_without_consuming_remaining_chunks(
    shopping, claimed_length: int
) -> None:
    client, _ = shopping
    app = client.app
    before_413 = _metric_count("POST", REQUESTS_URL, 413)
    before_400 = _metric_count("POST", REQUESTS_URL, 400)

    chunks = [
        b"a" * (512 * 1024),
        b"b" * (512 * 1024 + 1),
        b"TRAILING_UNREAD_CHUNK",
    ]
    status, headers, raw_body, consumed = await _invoke_asgi(
        app,
        method="POST",
        path=REQUESTS_URL,
        headers=[
            (b"content-type", b"application/json"),
            (b"content-length", str(claimed_length).encode("ascii")),
            (b"x-user-id", b"user-a"),
        ],
        chunks=chunks,
    )

    assert status == 413
    assert "application/json" in headers["content-type"]
    assert json.loads(raw_body) == EXPECTED_413
    assert consumed == 2
    assert _metric_count("POST", REQUESTS_URL, 413) == before_413 + 1
    assert _metric_count("POST", REQUESTS_URL, 400) == before_400


@pytest.mark.asyncio
async def test_async_client_streaming_without_content_length_returns_413(shopping) -> None:
    client, _ = shopping
    yielded = 0

    async def body_stream() -> AsyncIterator[bytes]:
        nonlocal yielded
        for chunk in (b"x" * (512 * 1024), b"y" * (512 * 1024 + 1), b"z" * 1024):
            yielded += 1
            yield chunk

    async with AsyncClient(
        transport=ASGITransport(app=client.app), base_url="http://test"
    ) as async_client:
        response = await async_client.post(
            REQUESTS_URL,
            content=body_stream(),
            headers={"Content-Type": "application/json", "X-User-Id": "user-a"},
        )

    assert response.status_code == 413
    assert response.json() == EXPECTED_413
    assert yielded == 2


@pytest.mark.asyncio
async def test_middleware_rejects_before_parsing_or_handler_execution() -> None:
    handler_called = False
    app = FastAPI()

    @app.post("/parse-target")
    async def parse_target(payload: dict):
        nonlocal handler_called
        handler_called = True
        return payload

    wrapped = RequestBodySizeLimitMiddleware(app, max_bytes=32)
    status, _, raw_body, consumed = await _invoke_asgi(
        wrapped,
        method="POST",
        path="/parse-target",
        headers=[(b"content-type", b"application/json")],
        chunks=[b'{"broken_json":', b'"' + b"x" * 20, b"never_consumed"],
    )

    assert status == 413
    assert json.loads(raw_body) == EXPECTED_413
    assert handler_called is False
    assert consumed == 2


def test_configurable_max_request_body_bytes_limit() -> None:
    app = create_app(
        Settings(_env_file=None, db_password="test", trust_gateway=True, max_request_body_bytes=64)
    )

    @app.post("/echo-limit")
    async def echo_limit(body: dict):
        return body

    from fastapi.testclient import TestClient

    with TestClient(app) as client:
        ok_payload = b'{"k":"' + b"a" * 56 + b'"}'
        assert len(ok_payload) == 64
        assert client.post("/echo-limit", content=ok_payload, headers={"Content-Type": "application/json"}).status_code == 200

        over_payload = b'{"k":"' + b"a" * 57 + b'"}'
        assert len(over_payload) == 65
        rejected = client.post(
            "/echo-limit", content=over_payload, headers={"Content-Type": "application/json"}
        )
        assert rejected.status_code == 413
        assert rejected.json() == EXPECTED_413


@pytest.mark.parametrize(
    ("method", "path"),
    [
        ("PATCH", VOICE_URL),
        ("POST", VOICE_URL + "/"),
        ("POST", VOICE_URL + "/extra"),
    ],
)
@pytest.mark.asyncio
async def test_non_transcription_method_or_subpath_uses_1mib_limit(
    shopping, method: str, path: str
) -> None:
    client, _ = shopping
    status, _, raw_body, consumed = await _invoke_asgi(
        client.app,
        method=method,
        path=path,
        headers=[
            (b"content-type", b"application/octet-stream"),
            (b"content-length", str(ONE_MIB + 1).encode("ascii")),
            (b"x-user-id", b"user-a"),
        ],
        chunks=[b"a" * (ONE_MIB + 1)],
    )
    assert status == 413
    assert json.loads(raw_body) == EXPECTED_413
    assert consumed == 0


@pytest.mark.parametrize("audio_size", [ONE_MIB + 65536, VOICE_MAX_BYTES])
def test_voice_transcription_multipart_over_1mib_up_to_8mib_passes(
    shopping, monkeypatch: pytest.MonkeyPatch, audio_size: int
) -> None:
    client, _ = shopping
    observed_sizes: list[int] = []

    async def fake_transcribe(audio: bytes, cfg) -> str:
        observed_sizes.append(len(audio))
        return "집들이 4명 파스타"

    monkeypatch.setattr("app.api.voice.transcribe", fake_transcribe)
    response = client.post(
        VOICE_URL,
        files={"file": ("recording.wav", b"\x00" * audio_size, "audio/wav")},
    )
    assert response.status_code == 200
    assert response.json()["data"]["utterance"] == "집들이 4명 파스타"
    assert observed_sizes == [audio_size]


def test_voice_transcription_over_8mib_preserves_audio_too_large(shopping) -> None:
    client, _ = shopping

    # 8 MiB + 1B inside multipart (total body still <= 8 MiB + 64 KiB)
    over_file = client.post(
        VOICE_URL,
        files={"file": ("large.wav", b"\x00" * (VOICE_MAX_BYTES + 1), "audio/wav")},
    )
    assert over_file.status_code == 413
    assert over_file.json()["error"]["code"] == "AUDIO_TOO_LARGE"

    # 8 MiB + 64 KiB + 1B multipart body
    over_multipart = client.post(
        VOICE_URL,
        files={"file": ("huge.wav", b"\x00" * (VOICE_MAX_BYTES + 65537), "audio/wav")},
    )
    assert over_multipart.status_code == 413
    assert over_multipart.json()["error"]["code"] == "AUDIO_TOO_LARGE"

    # 8 MiB + 1B raw audio
    over_raw = client.post(
        VOICE_URL,
        content=b"\x00" * (VOICE_MAX_BYTES + 1),
        headers={"Content-Type": "audio/wav"},
    )
    assert over_raw.status_code == 413
    assert over_raw.json()["error"]["code"] == "AUDIO_TOO_LARGE"


@pytest.mark.asyncio
async def test_voice_declared_over_8mib_raw_does_not_read_body_and_preserves_audio_too_large(
    shopping,
) -> None:
    client, _ = shopping
    status, _, raw_body, consumed = await _invoke_asgi(
        client.app,
        method="POST",
        path=VOICE_URL,
        headers=[
            (b"content-type", b"audio/wav"),
            (b"content-length", str(VOICE_MAX_BYTES + 1).encode("ascii")),
            (b"x-user-id", b"user-a"),
        ],
        chunks=[b"\x00" * (VOICE_MAX_BYTES + 1)],
    )
    assert status == 413
    assert json.loads(raw_body)["error"]["code"] == "AUDIO_TOO_LARGE"
    assert consumed == 0


@pytest.mark.asyncio
async def test_http_latency_is_recorded_once_before_background_work(monkeypatch):
    app = FastAPI()
    events = []

    @app.post("/work", status_code=202)
    async def work(tasks: BackgroundTasks):
        tasks.add_task(events.append, "background")
        return {"accepted": True}

    def record(method, path, status, duration):
        events.append((method, path, status))

    monkeypatch.setattr("app.main.record_http_request", record)
    app.add_middleware(PrometheusMetricsMiddleware)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post("/work")
    assert response.status_code == 202
    assert events == [("POST", "/work", 202), "background"]
