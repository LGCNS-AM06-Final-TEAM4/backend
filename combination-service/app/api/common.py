import logging
import re
from uuid import UUID

from fastapi import Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from sqlalchemy.exc import SQLAlchemyError
from starlette.exceptions import HTTPException

from app.core.config import get_settings
from app.core.tracing import HEADER, current_trace_id

ERROR_MESSAGES = {
    "ITEM_NOT_FOUND": "조합 상품을 찾을 수 없습니다.",
    "PRODUCT_NOT_FOUND": "상품을 찾을 수 없습니다.",
    "PRODUCT_SOLD_OUT": "선택한 상품은 품절되었습니다.",
    "ALREADY_IN_COMBINATION": "이미 조합에 포함된 상품입니다.",
    "UNAUTHORIZED": "로그인이 필요합니다.",
    "JOB_NOT_FOUND": "작업을 찾을 수 없습니다.",
    "JOB_ALREADY_FINISHED": "이미 종료된 작업입니다.",
    "FORBIDDEN": "다른 사용자의 조합에는 접근할 수 없습니다.",
    "PRECONDITION_REQUIRED": "현재 조합 버전을 확인한 뒤 다시 시도해 주세요.",
    "VERSION_CONFLICT": "다른 기기에서 조합이 변경되었습니다. 최신 내용을 불러왔어요.",
    "INVALID_SLIDER_LEVEL": "슬라이더 범위를 벗어난 단계입니다.",
    "VALIDATION_ERROR": "입력값을 확인해 주세요.",
    "STALE_CURSOR": "검색 조건이 변경되었습니다. 처음부터 다시 검색해 주세요.",
    "SEARCH_QUERY_EXPIRED": "검색이 만료되었습니다. 다시 검색해 주세요.",
    "COMBINATION_NOT_FOUND": "조합을 찾을 수 없습니다.",
    "COMBINATION_GENERATION_CONFLICT": "같은 생성 요청이 다른 내용으로 이미 접수되었습니다.",
    "RECOMMENDATION_GENERATION_FAILED": "추천 이유를 생성하지 못했어요. 다시 시도해 주세요.",
    "PREFERENCE_CONTEXT_UNAVAILABLE": "취향 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.",
    "CURRENT_PRODUCT_UNAVAILABLE": "현재 상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.",
    "SERVICE_UNAVAILABLE": "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
    "MAIN_COMPOSITION_INVALID": "메인 조합이 올바르지 않습니다.",
    "SIDE_CANDIDATES_INSUFFICIENT": "추천할 수 있는 간식 또는 음료가 부족합니다.",
    "COMMAND_PAYLOAD_MISMATCH": "멱등성 요청 내용이 기존 요청과 다릅니다.",
    "EVENT_CARD_NOT_FOUND": "선택한 카드나 확정 조건을 찾을 수 없습니다.",
    "CONDITIONS_NOT_CONFIRMED": "카드의 확정 조건이 변경되었거나 아직 확정되지 않았습니다.",
    "GENERATION_INPUT_NOT_READY": "조합 생성 준비가 완료되지 않았습니다.",
    "GENERATION_INPUT_INVALID": "조합 생성 입력 스냅샷이 올바르지 않습니다.",
}


def failure(status, code, *, headers=None, **details):
    return JSONResponse(
        {
            "success": False,
            "data": None,
            "error": {
                "code": code,
                "message": ERROR_MESSAGES.get(code, code.replace("_", " ").lower()),
                **details,
            },
        },
        status_code=status,
        headers=headers,
    )


def ok(data):
    return {"success": True, "data": data, "error": None}


class Problem(Exception):
    def __init__(self, status, code, *, headers=None, **details):
        self.status = status
        self.headers = headers
        self.code = code
        self.details = details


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


def command(request: Request):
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
        return failure(exc.status, exc.code, headers=exc.headers, **exc.details)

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
        # The server logs the whole error without a trace ID, so this line links the two.
        logging.getLogger(__name__).error("Unexpected failure type=%s", type(exc).__name__)
        # Answered outside the middleware that adds this header to the other responses.
        headers = {HEADER: current_trace_id()}
        return await problem(request, Problem(500, "INTERNAL_ERROR", headers=headers))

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
