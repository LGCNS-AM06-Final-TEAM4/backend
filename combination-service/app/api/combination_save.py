from hmac import compare_digest
from typing import Annotated

from fastapi import APIRouter, Depends, Path, Query, Request
from starlette.concurrency import run_in_threadpool

from app.api.combination_details import Database, Owner, expected_version
from app.api.common import command
from app.core.config import Settings, get_settings
from app.schemas.combination_detail import CombinationSave
from app.schemas.openapi import (
    IDEMPOTENCY_KEY_REQUIRED_HEADER,
    IF_MATCH_REQUIRED_HEADER,
    INTERNAL_KEY_SECURITY,
    CombinationSaveEnvelope,
    CombinationSnapshotEnvelope,
    error_response,
    openapi_extra,
)
from app.services.combination_editor import (
    CombinationError,
    combination_snapshot,
    save_combination,
)

router = APIRouter(prefix="/api/v1/combinations", tags=["Combinations"])
internal_router = APIRouter(prefix="/internal/v1/combinations", tags=["Internal Combinations"])


def public_settings(request: Request) -> Settings:
    return (
        getattr(request.app.state, "settings", None)
        or getattr(request.app.state, "combination_settings", None)
        or get_settings()
    )


def internal_settings(request: Request) -> Settings:
    settings = public_settings(request)
    keys = request.headers.getlist("X-Internal-Key")
    configured = settings.internal_key.strip()
    if (
        not configured
        or configured.startswith("replace-with-")
        or len(keys) != 1
        or not compare_digest(keys[0].encode(), configured.encode())
    ):
        raise CombinationError(401, "UNAUTHORIZED")
    return settings


@router.put(
    "/{combinationId}/saved",
    summary="CMB-018 조합 저장",
    description=(
        "현재 버전의 조합을 내 조합으로 저장 확정(`saved: true`)하고 저장 이벤트를 Outbox에 기록합니다. "
        "`Idempotency-Key`(UUID)와 `If-Match`(현재 조합 `version`) 헤더가 모두 필수입니다."
    ),
    openapi_extra=openapi_extra(
        headers=[IDEMPOTENCY_KEY_REQUIRED_HEADER, IF_MATCH_REQUIRED_HEADER],
        examples={
            "save_combination": {
                "summary": "조합 저장 확정",
                "value": {"saved": True},
            }
        },
    ),
    responses={
        200: {
            "model": CombinationSaveEnvelope,
            "description": "조합 저장 성공 (동일 Idempotency-Key 재요청 시 동일 결과 반환)",
        },
        400: error_response(
            "Idempotency-Key 누락·형식 오류 또는 saved=false 등 잘못된 입력",
            "VALIDATION_ERROR",
            "입력값을 확인해 주세요.",
        ),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 조합 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response("조합을 찾을 수 없음", "COMBINATION_NOT_FOUND", "조합을 찾을 수 없습니다."),
        409: error_response(
            "If-Match 버전 불일치",
            "VERSION_CONFLICT",
            "다른 기기에서 조합이 변경되었습니다. 최신 내용을 불러왔어요.",
        ),
        422: error_response(
            "동일 Idempotency-Key로 다른 버전/조합 저장 재전송",
            "COMMAND_PAYLOAD_MISMATCH",
            "멱등성 요청 내용이 기존 요청과 다릅니다.",
        ),
        428: error_response(
            "If-Match 헤더 누락 또는 형식 오류",
            "PRECONDITION_REQUIRED",
            "현재 조합 버전을 확인한 뒤 다시 시도해 주세요.",
        ),
        503: error_response(
            "일시적 서비스 장애",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
async def save(
    combinationId: Annotated[str, Path(description="저장할 조합 ID")],
    body: CombinationSave,
    request: Request,
    owner_id: Owner,
    db: Database,
):
    key = await run_in_threadpool(command, request)
    version = expected_version(request)
    result = await run_in_threadpool(
        save_combination,
        db,
        combinationId,
        owner_id,
        key,
        version,
        body.saved,
    )
    return {
        "success": True,
        "data": result,
        "error": None,
    }


@internal_router.get(
    "/{combinationId}/snapshot",
    summary="CMB-I01 조합 스냅샷 조회 (내부 전용)",
    description=(
        "내부 서비스(`order-service` 등)가 특정 사용자의 조합 스냅샷을 조회하는 내부 전용 API입니다. "
        "Gateway에서 `/internal/**` 경로는 외부 접근이 차단되며 `X-Internal-Key` 헤더 인증이 필요합니다."
    ),
    openapi_extra=openapi_extra(security=INTERNAL_KEY_SECURITY),
    responses={
        200: {
            "model": CombinationSnapshotEnvelope,
            "description": "조합 스냅샷 조회 성공",
        },
        400: error_response("유효하지 않은 userId 또는 스냅샷 데이터 오류", "VALIDATION_ERROR", "입력값을 확인해 주세요."),
        401: error_response("X-Internal-Key 누락 또는 불일치", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "요청한 userId가 조합 소유자와 불일치",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response("조합을 찾을 수 없음", "COMBINATION_NOT_FOUND", "조합을 찾을 수 없습니다."),
        503: error_response(
            "일시적 서비스 장애",
            "SERVICE_UNAVAILABLE",
            "서비스를 일시적으로 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
async def snapshot(
    combinationId: Annotated[str, Path(description="조회할 조합 ID")],
    userId: Annotated[str, Query(min_length=1, max_length=128, description="조합 소유자 사용자 ID")],
    db: Database,
    settings: Annotated[Settings, Depends(internal_settings)],
):
    del settings
    result = await run_in_threadpool(
        combination_snapshot,
        db,
        combinationId,
        userId,
    )
    return {
        "success": True,
        "data": result,
        "error": None,
    }
