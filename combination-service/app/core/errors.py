"""공통 에러 형식(success, data, error). Java common 모듈의 ApiResponse·CommonErrorCode와 같은 모양이다.

[미정] 공통 코드 이름은 확정 전이다. common 모듈의 이름이 바뀌면 여기도 함께 바꾼다.
"""

import logging

from fastapi import FastAPI, Request
from fastapi.exception_handlers import http_exception_handler
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, Response
from starlette.exceptions import HTTPException

logger = logging.getLogger(__name__)

COMMON_ERRORS: dict[int, tuple[str, str]] = {
    400: ("COMMON_400", "잘못된 요청입니다."),
    401: ("COMMON_401", "인증이 필요합니다."),
    403: ("COMMON_403", "접근 권한이 없습니다."),
    404: ("COMMON_404", "요청한 리소스를 찾을 수 없습니다."),
    409: ("COMMON_409", "리소스 상태가 충돌했습니다."),
    500: ("COMMON_500", "서버 내부 오류가 발생했습니다."),
}


def _error_response(status: int) -> JSONResponse:
    code, message = COMMON_ERRORS[status]
    return JSONResponse(
        status_code=status,
        content={"success": False, "data": None, "error": {"code": code, "message": message}},
    )


async def _handle_validation(_: Request, __: Exception) -> Response:
    return _error_response(400)


async def _handle_http(request: Request, exc: HTTPException) -> Response:
    if exc.status_code not in COMMON_ERRORS:
        # 405 등은 공통 코드가 없어 FastAPI 기본 응답을 그대로 둔다.
        return await http_exception_handler(request, exc)
    return _error_response(exc.status_code)


async def _handle_unexpected(_: Request, exc: Exception) -> Response:
    logger.error("처리하지 못한 예외", exc_info=exc)
    return _error_response(500)


def register_exception_handlers(app: FastAPI) -> None:
    app.add_exception_handler(RequestValidationError, _handle_validation)
    app.add_exception_handler(HTTPException, _handle_http)
    app.add_exception_handler(Exception, _handle_unexpected)
