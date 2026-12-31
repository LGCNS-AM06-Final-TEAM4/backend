"""AI call metrics when a model is late or fails, and the trace ID from the API to the worker.

The real OpenAI SDK talks to a local server here, so its own time limits are tested as well.
"""

import asyncio
import json
import logging
import threading
import time
from functools import partial
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import numpy as np
import pytest
from fastapi.testclient import TestClient
from openai import APIError, APITimeoutError, AsyncOpenAI
from prometheus_client import REGISTRY

from app.api import voice
from app.core.config import Settings
from app.core.tracing import TraceFilter, current_trace_id, setup_logging, start_trace, trace
from app.main import create_app
from app.models.generation_job import GenerationJob
from app.services import shopping_extract
from app.services.job_worker import run_one
from app.services.llm_client import OpenAILLMClient
from app.services.stt_postprocess import PostProcessResult
from app.services.stt_service import OpenAISTTService, STTFailedError, STTTimeoutError
from tests.test_generation_jobs import accept_sample, provider, repo  # noqa: F401
from tests.test_voice_api import URL as VOICE_URL
from tests.test_voice_api import wav

URL = "/api/v1/ai-shopping/requests"
TRACE = "test-trace-0001"
USAGE = {"prompt_tokens": 11, "completion_tokens": 7, "total_tokens": 18}


def value(name, **labels):
    return REGISTRY.get_sample_value(name, labels) or 0


def calls(stage, status):
    return value("combination_ai_calls_total", stage=stage, provider="openai", status=status)


def fallbacks(stage, reason):
    return value("combination_ai_fallbacks_total", stage=stage, reason=reason)


@pytest.fixture
def ai_server(monkeypatch):
    """A local stand-in for the OpenAI API. `mode` is ok, late or broken.

    `chat_mode` is for the calls after speech recognition only.
    """
    released = threading.Event()

    class Handler(BaseHTTPRequestHandler):
        mode, chat_mode, content = "ok", None, "{}"

        def do_POST(self):
            self.rfile.read(int(self.headers["Content-Length"]))
            chat = "chat" in self.path
            mode = Handler.chat_mode if chat and Handler.chat_mode else Handler.mode
            if mode == "late":
                released.wait(10)
                return
            answer = {
                "id": "x", "object": "chat.completion", "created": 1, "model": "test-model",
                "text": "집들이 네 명", "usage": USAGE,
                "choices": [{
                    "index": 0, "finish_reason": "stop",
                    "message": {"role": "assistant", "content": Handler.content},
                }],
            }
            data = json.dumps(answer).encode()
            self.send_response(200 if mode == "ok" else 500)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setenv("OPENAI_BASE_URL", f"http://127.0.0.1:{server.server_port}/v1")
    monkeypatch.setenv("NO_PROXY", "127.0.0.1")
    yield Handler
    released.set()
    server.shutdown()
    server.server_close()


def live(shopping):
    client, _ = shopping
    settings = client.app.state.settings
    settings.llm_mode, settings.openai_api_key = "live", "test-only-key"
    settings.stt_backend, settings.stt_postprocess_enabled = "openai", True
    return client


@pytest.mark.parametrize(
    ("mode", "http", "status"), [("late", 504, "TIMEOUT"), ("broken", 502, "ERROR")]
)
def test_extraction_failure_is_answered_and_counted(
    shopping, ai_server, monkeypatch, mode, http, status
):
    client = live(shopping)
    ai_server.mode = mode

    def with_short_limit(**options):
        return AsyncOpenAI(**{**options, "timeout": 0.3})

    monkeypatch.setattr(shopping_extract, "AsyncOpenAI", with_short_limit)
    before = calls("extract", status)
    response = client.post(URL, json={"inputType": "TEXT", "utterance": "집들이 네 명"})
    assert response.status_code == http
    assert calls("extract", status) == before + 1


def test_extraction_counts_tokens_and_time(shopping, ai_server):
    client = live(shopping)
    tokens = partial(value, "combination_ai_tokens_total", stage="extract", provider="openai")
    seconds = partial(
        value, "combination_ai_call_duration_seconds_count", stage="extract", provider="openai"
    )
    before = tokens(direction="input"), tokens(direction="output"), seconds()
    response = client.post(URL, json={"inputType": "TEXT", "utterance": "집들이 네 명"})
    assert response.status_code == 201
    assert (tokens(direction="input"), tokens(direction="output"), seconds()) == (
        before[0] + 11, before[1] + 7, before[2] + 1
    )


@pytest.mark.parametrize(
    ("mode", "error", "status"),
    [("late", STTTimeoutError, "TIMEOUT"), ("broken", STTFailedError, "ERROR"),
     ("ok", None, "SUCCESS")],
)
async def test_speech_recognition_is_counted(ai_server, mode, error, status):
    ai_server.mode = mode
    limit = 0.3 if mode == "late" else 10
    service = OpenAISTTService("test-only-key", timeout_seconds=limit)
    samples = np.full(16000, 0.3, dtype=np.float32)
    before = calls("stt", status)
    if error:
        with pytest.raises(error):
            await service.transcribe_samples(samples)
    else:
        assert await service.transcribe_samples(samples) == "집들이 네 명"
    assert calls("stt", status) == before + 1


@pytest.mark.parametrize(
    ("mode", "content", "status", "reason"),
    [("late", "", "TIMEOUT", "timeout"), ("broken", "", "ERROR", "openai_error"),
     ("ok", "not json", "SUCCESS", "invalid_response"),
     ("ok", '{"corrected_text": "집들이 아홉 명"}', "SUCCESS", "guardrail")],
)
def test_postprocess_failure_keeps_the_raw_text(shopping, ai_server, mode, content, status, reason):
    ai_server.chat_mode, ai_server.content = mode, content
    client = live(shopping)
    client.app.state.settings.stt_postprocess_timeout_seconds = 0.3 if mode == "late" else 10
    before = calls("stt_postprocess", status), fallbacks("stt_postprocess", reason)
    response = client.post(VOICE_URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert response.json()["data"]["utterance"] == "집들이 네 명"
    assert fallbacks("stt_postprocess", reason) == before[1] + 1
    # A call that was too late may be counted just after the answer.
    until = time.monotonic() + 5
    while calls("stt_postprocess", status) == before[0] and time.monotonic() < until:
        time.sleep(0.02)
    assert calls("stt_postprocess", status) == before[0] + 1


def test_a_correction_that_comes_after_the_answer_is_a_fallback(shopping, ai_server, monkeypatch):
    done = threading.Event()

    async def just_too_late(raw_text, cfg, *, timeout_seconds_override):
        await asyncio.sleep(timeout_seconds_override + 0.3)
        done.set()
        return PostProcessResult("늦은 답", "APPLIED", "test-model")

    monkeypatch.setattr(voice, "postprocess_transcript", just_too_late)
    client = live(shopping)
    client.app.state.settings.stt_postprocess_timeout_seconds = 0.2
    before = fallbacks("stt_postprocess", "timeout")
    response = client.post(VOICE_URL, files={"file": ("a.wav", wav(), "audio/wav")})
    assert response.json()["data"]["utterance"] == "집들이 네 명"
    assert done.wait(5)
    assert fallbacks("stt_postprocess", "timeout") == before + 1


@pytest.mark.parametrize(
    ("mode", "error", "status"),
    [("late", APITimeoutError, "TIMEOUT"), ("broken", APIError, "ERROR")],
)
async def test_side_reason_failure_is_counted(ai_server, mode, error, status):
    ai_server.mode = mode
    client = OpenAILLMClient(api_key="test-only-key", model="test-model", llm_mode="live")
    before = calls("side_reasons", status)
    with pytest.raises(error):
        await client.generate_json(
            "{}", "", {}, mock_response={}, timeout=0.3 if mode == "late" else 10
        )
    assert calls("side_reasons", status) == before + 1
    await client.aclose()


def test_every_result_starts_at_zero_so_the_first_failure_is_seen():
    for stage in ("extract", "stt", "stt_postprocess", "side_reasons"):
        for status in ("SUCCESS", "TIMEOUT", "CANCELED", "ERROR"):
            labels = {"stage": stage, "provider": "openai", "status": status}
            assert REGISTRY.get_sample_value("combination_ai_calls_total", labels) is not None


async def test_mock_mode_counts_no_call():
    settings = Settings(_env_file=None, db_password="test", llm_mode="mock")
    names = [(stage, status) for stage in ("extract", "side_reasons")
             for status in ("SUCCESS", "ERROR")]
    before = [calls(*name) for name in names]
    await shopping_extract.extract("집들이 네 명", settings)
    client = OpenAILLMClient(api_key="", model="test-model", llm_mode="mock")
    await client.generate_json("{}", "", {}, mock_response={})
    assert [calls(*name) for name in names] == before


def test_answer_carries_the_trace_id_and_the_log_has_no_user_input(caplog):
    client = TestClient(create_app(Settings(_env_file=None, db_password="test")))
    with caplog.at_level(logging.INFO, "app.core.tracing"):
        kept = client.get("/no-such-page?q=secret-words", headers={"X-Trace-Id": TRACE})
        client.get("/health")
    assert kept.headers["X-Trace-Id"] == TRACE and "traceId" not in kept.text
    assert "status=404" in caplog.text
    assert "secret-words" not in caplog.text and "/health" not in caplog.text


@pytest.mark.parametrize("name", ["httpx", "httpx2"])
def test_http_clients_do_not_log_addresses(name):
    logger = logging.getLogger(name)
    level = logger.level
    try:
        logger.setLevel(logging.INFO)
        setup_logging()
        assert not logger.isEnabledFor(logging.INFO)
    finally:
        logger.setLevel(level)


@pytest.mark.parametrize("given", [None, "short", "has space inside", "x" * 65, "id=1;drop-this"])
def test_unsafe_trace_ids_are_replaced(given):
    headers = {"X-Trace-Id": given} if given else {}
    made = TestClient(create_app(Settings(_env_file=None, db_password="test"))).get("/health", headers=headers).headers["X-Trace-Id"]
    assert made != given and len(made) == 32


def test_unexpected_error_is_counted_and_keeps_the_trace_id(caplog):
    app = create_app(Settings(_env_file=None, db_password="test"))

    @app.get("/broken")
    def broken():
        raise RuntimeError("secret detail")

    labels = {"method": "GET", "path": "/broken", "status": "500"}
    before = value("combination_http_requests_total", **labels)
    client = TestClient(app, raise_server_exceptions=False)
    response = client.get("/broken", headers={"X-Trace-Id": TRACE})
    assert response.status_code == 500 and response.headers["X-Trace-Id"] == TRACE
    assert response.json()["error"]["code"] == "INTERNAL_ERROR"
    assert value("combination_http_requests_total", **labels) == before + 1
    assert "Unexpected failure type=RuntimeError" in caplog.text
    assert "secret detail" not in caplog.text


def test_worker_logs_with_the_trace_of_the_request(repo):  # noqa: F811
    lines = []

    class Lines(logging.Handler):
        def emit(self, record):
            lines.append((record.trace_id, record.getMessage()))

    handler = Lines()
    handler.addFilter(TraceFilter())
    logger = logging.getLogger("app.services.job_worker")
    level = logger.level
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    try:
        with trace(TRACE):
            job = accept_sample(repo)
        assert "traceId" not in json.dumps(job)
        assert asyncio.run(run_one(repo, provider()))
    finally:
        logger.removeHandler(handler)
        logger.setLevel(level)
    assert repo.status("test-user", job["jobId"])["status"] == "SUCCEEDED"
    assert [line[0] for line in lines] == [TRACE, TRACE]
    assert lines[0][1] == f"Generation started job={job['jobId']}"


def test_a_job_accepted_before_this_field_still_runs(repo):  # noqa: F811
    job = accept_sample(repo)
    with repo.sessions.begin() as db:
        row = db.get(GenerationJob, job["jobId"])
        row.snapshot = {key: item for key, item in row.snapshot.items() if key != "traceId"}
    assert asyncio.run(run_one(repo, provider()))
    assert repo.status("test-user", job["jobId"])["status"] == "SUCCEEDED"


async def test_a_trace_ends_with_its_block():
    before = current_trace_id()
    with trace(TRACE) as trace_id:
        assert trace_id == current_trace_id() == TRACE
    assert current_trace_id() == before
    assert start_trace({"not": "text"}) == current_trace_id()
