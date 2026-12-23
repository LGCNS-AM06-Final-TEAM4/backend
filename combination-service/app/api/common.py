import logging
import re
from uuid import UUID

from fastapi import Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from sqlalchemy.exc import SQLAlchemyError
from starlette.exceptions import HTTPException

from app.core.config import get_settings


def ok(data):
    return {"success": True, "data": data, "error": None}


class Problem(Exception):
    def __init__(self, status, code, *, headers=None, **details):
        self.status = status
        self.headers = headers
        self.error = {"code": code, "message": code.replace("_", " ").lower(), **details}


def settings(request: Request):
    return request.app.state.settings or get_settings()


def owner(request: Request):
    headers = request.headers.getlist("X-User-Id")
    if (
        not settings(request).trust_gateway
        or len(headers) != 1
        or not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", headers[0])
    ):
        raise Problem(401, "UNAUTHORIZED")
    return headers[0]


def command(request):
    try:
        keys = request.headers.getlist("Idempotency-Key")
        if len(keys) == 1:
            return str(UUID(keys[0]))
    except ValueError:
        pass
    raise Problem(400, "VALIDATION_ERROR")


def install(app):
    @app.exception_handler(Problem)
    async def problem(request, exc):
        return JSONResponse(
            {"success": False, "data": None, "error": exc.error},
            status_code=exc.status,
            headers=exc.headers,
        )

    @app.exception_handler(RequestValidationError)
    async def invalid(request, exc):
        return await problem(request, Problem(400, "VALIDATION_ERROR"))

    @app.exception_handler(HTTPException)
    async def http_error(request, exc):
        codes = {
            404: "ENDPOINT_NOT_FOUND",
            405: "METHOD_NOT_ALLOWED",
            415: "UNSUPPORTED_MEDIA_TYPE",
        }
        return await problem(
            request,
            Problem(
                exc.status_code,
                codes.get(exc.status_code, "VALIDATION_ERROR"),
                headers=exc.headers,
            ),
        )

    def log_db_error(exc):
        # SQL and parameters can contain user utterances.
        cause = getattr(exc, "orig", None)
        logging.getLogger(__name__).error(
            "Database failure type=%s cause=%s sqlstate=%s",
            type(exc).__name__,
            type(cause).__name__,
            getattr(cause, "sqlstate", None),
        )

    @app.exception_handler(SQLAlchemyError)
    async def unavailable(request, exc):
        log_db_error(exc)
        return await problem(request, Problem(503, "SERVICE_UNAVAILABLE"))

    @app.exception_handler(Exception)
    async def failed(request, exc):
        return await problem(request, Problem(500, "INTERNAL_ERROR"))

    @app.get("/actuator/health/readiness", include_in_schema=False)
    def readiness(request: Request):
        from redis import Redis, RedisError
        from sqlalchemy import text

        from app.core.database import READINESS_TIMEOUT_SECONDS, get_app_engine

        cfg = settings(request)
        try:
            with get_app_engine(request.app).connect() as conn:
                if conn.dialect.name == "postgresql":
                    conn.execute(
                        text(f"SET LOCAL statement_timeout = {READINESS_TIMEOUT_SECONDS * 1000}")
                    )
                conn.execute(text("SELECT 1"))
            with Redis.from_url(
                cfg.resolved_redis_url,
                socket_timeout=READINESS_TIMEOUT_SECONDS,
                socket_connect_timeout=READINESS_TIMEOUT_SECONDS,
            ) as cache:
                if not cache.ping():
                    raise Problem(503, "SERVICE_UNAVAILABLE")
        except (RedisError, SQLAlchemyError) as exc:
            if isinstance(exc, SQLAlchemyError):
                log_db_error(exc)
            raise Problem(503, "SERVICE_UNAVAILABLE") from None
        return ok({"status": "UP"})
