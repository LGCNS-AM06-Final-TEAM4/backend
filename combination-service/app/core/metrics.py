import asyncio
import logging
import time
from contextlib import contextmanager

from fastapi import Response
from openai import APITimeoutError
from prometheus_client import CONTENT_TYPE_LATEST, Counter, Histogram, generate_latest

HTTP_REQUESTS_TOTAL = Counter(
    "combination_http_requests_total",
    "Total HTTP requests handled by combination-service",
    ["method", "path", "status"],
)

HTTP_REQUEST_DURATION_SECONDS = Histogram(
    "combination_http_request_duration_seconds",
    "HTTP request latency in seconds for combination-service",
    ["method", "path"],
)


# Stages: extract, stt, stt_postprocess, side_reasons. Only calls that reach a model are counted.
AI_CALLS_TOTAL = Counter(
    "combination_ai_calls_total",
    "AI calls by stage and result (SUCCESS, TIMEOUT, CANCELED, ERROR)",
    ["stage", "provider", "status"],
)
AI_CALL_DURATION_SECONDS = Histogram(
    "combination_ai_call_duration_seconds",
    "AI call latency in seconds",
    ["stage", "provider"],
    # Some end just above a time limit (3.5, 8, 10, 20 and 30 seconds), so a call stopped there is
    # not shown as one that took much longer.
    buckets=(0.25, 0.5, 1, 2, 3, 4, 6, 8.5, 10.5, 15, 21, 32, 60),
)
AI_TOKENS_TOTAL = Counter(
    "combination_ai_tokens_total", "Tokens used by AI calls", ["stage", "provider", "direction"]
)
AI_FALLBACKS_TOTAL = Counter(
    "combination_ai_fallbacks_total",
    "Times the service went on without the answer of the AI",
    ["stage", "reason"],
)
_STATUSES = ("SUCCESS", "TIMEOUT", "CANCELED")
# Start at 0: Prometheus cannot see the first failure of a series that begins with 1.
for _stage in ("extract", "stt", "stt_postprocess", "side_reasons"):
    for _status in (*_STATUSES, "ERROR"):
        AI_CALLS_TOTAL.labels(_stage, "openai", _status)
for _reason in ("timeout", "openai_error", "invalid_response", "guardrail", "budget_exhausted"):
    AI_FALLBACKS_TOTAL.labels("stt_postprocess", _reason)
log = logging.getLogger(__name__)


def record_ai_call(stage: str, call: dict, *, provider: str = "openai") -> None:
    """Count one AI call. The worker has no port to read metrics from, so it is logged as well.

    call: status, latency_ms and, when known, input_tokens and output_tokens.
    """
    status = call.get("status") if call.get("status") in _STATUSES else "ERROR"
    latency_ms = call.get("latency_ms") or 0
    AI_CALLS_TOTAL.labels(stage, provider, status).inc()
    AI_CALL_DURATION_SECONDS.labels(stage, provider).observe(latency_ms / 1000)
    for direction in ("input", "output"):
        if tokens := call.get(f"{direction}_tokens"):
            AI_TOKENS_TOTAL.labels(stage, provider, direction).inc(tokens)
    log.info(
        "ai_call stage=%s provider=%s status=%s ms=%d input_tokens=%s output_tokens=%s",
        stage, provider, status, latency_ms, call.get("input_tokens"), call.get("output_tokens"),
    )


def record_ai_fallback(stage: str, reason: str) -> None:
    AI_FALLBACKS_TOTAL.labels(stage, reason).inc()


@contextmanager
def ai_call(stage: str, *, provider: str = "openai"):
    """Measure the block as one AI call. The block may add token counts to the dict it is given."""
    call, started = {"status": "ERROR"}, time.monotonic()
    try:
        yield call
        call["status"] = "SUCCESS"
    except (TimeoutError, APITimeoutError):
        call["status"] = "TIMEOUT"
        raise
    except asyncio.CancelledError:  # stopped by the time limit of the caller, or by a shutdown
        call["status"] = "CANCELED"
        raise
    finally:
        call["latency_ms"] = round((time.monotonic() - started) * 1000)
        record_ai_call(stage, call, provider=provider)


def record_http_request(method: str, path: str, status_code: int, duration_seconds: float) -> None:
    HTTP_REQUESTS_TOTAL.labels(method=method, path=path, status=str(status_code)).inc()
    HTTP_REQUEST_DURATION_SECONDS.labels(method=method, path=path).observe(duration_seconds)


def metrics_response() -> Response:
    return Response(content=generate_latest(), media_type=CONTENT_TYPE_LATEST)
