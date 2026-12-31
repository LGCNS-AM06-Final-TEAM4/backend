"""One trace ID for a request, from the API to the worker, on the log lines of both."""

import logging
import re
import time
from contextlib import contextmanager
from contextvars import ContextVar
from uuid import uuid4

HEADER = "X-Trace-Id"
_VALID = re.compile(r"[A-Za-z0-9-]{8,64}")
_QUIET = ("/health", "/actuator/health", "/actuator/health/readiness", "/metrics")
_trace_id: ContextVar[str] = ContextVar("trace_id", default="-")
log = logging.getLogger(__name__)


def current_trace_id() -> str:
    return _trace_id.get()


def start_trace(value: object = None) -> str:
    """Use the given ID when it is safe to write in a log, or make a new one."""
    trace_id = value if isinstance(value, str) and _VALID.fullmatch(value) else uuid4().hex
    _trace_id.set(trace_id)
    return trace_id


@contextmanager
def trace(value: object = None):
    """A trace that ends with the block, for a process that does one job after another."""
    before = _trace_id.get()
    try:
        yield start_trace(value)
    finally:
        _trace_id.set(before)


class TraceFilter(logging.Filter):
    def filter(self, record: logging.LogRecord) -> bool:
        record.trace_id = current_trace_id()
        return True


def setup_logging() -> None:
    handler = logging.StreamHandler()
    handler.addFilter(TraceFilter())
    # Does nothing when the process has its own logging already, as in the tests.
    logging.basicConfig(
        level=logging.INFO, handlers=[handler],
        format="%(asctime)s %(levelname)s traceId=%(trace_id)s %(name)s %(message)s",
    )
    # They log whole addresses at INFO, which can hold the words a user searched for.
    for name in ("httpx", "httpcore", "httpx2", "httpcore2"):
        logging.getLogger(name).setLevel(logging.WARNING)


class TraceMiddleware:
    """Give each HTTP request a trace ID, return it in a header and log one line without user input.

    The ID stays set afterwards: each request has its own context, and an unexpected error is
    answered and logged outside this middleware.
    """

    def __init__(self, app):
        self.app = app

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return
        name = HEADER.lower().encode()
        trace_id = start_trace(dict(scope["headers"]).get(name, b"").decode("latin-1"))
        started, answered = time.perf_counter(), False

        def log_request(status):
            path = getattr(scope.get("route"), "path", "unmatched")
            if path not in _QUIET:
                log.info("request method=%s path=%s status=%s ms=%d", scope["method"], path, status,
                         (time.perf_counter() - started) * 1000)

        async def send_with_trace(message):
            nonlocal answered
            if message["type"] == "http.response.start":
                # Logged now, because background work may go on for a minute after the answer.
                answered = True
                log_request(message["status"])
                message = {
                    **message, "headers": [*message.get("headers", []), (name, trace_id.encode())]
                }
            await send(message)

        try:
            await self.app(scope, receive, send_with_trace)
        except Exception:
            if not answered:
                log_request(500)
            raise
