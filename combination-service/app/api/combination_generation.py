"""Private generation boundary for the CMB-010 worker; Gateway blocks /internal/**."""

from hmac import compare_digest
from typing import Annotated

from fastapi import APIRouter, Depends, Request

from app.api.combination_details import Database, DetailEnvelope, Products
from app.core.config import Settings, get_settings
from app.schemas.combination_detail import DetailContext
from app.schemas.combination_generation import CombinationGenerationInput
from app.schemas.openapi import INTERNAL_KEY_SECURITY, error_response, openapi_extra
from app.services.combination_editor import CombinationError, render
from app.services.combination_generation import generate_completed_combination

router = APIRouter(prefix="/internal/v1/combinations", tags=["Internal Combinations"])


def internal_settings(request: Request) -> Settings:
    settings = (
        getattr(request.app.state, "settings", None)
        or getattr(request.app.state, "combination_settings", None)
        or get_settings()
    )
    keys = request.headers.getlist("X-Internal-Key")
    configured = (settings.internal_key).strip()
    if (not configured or configured.startswith("replace-with-") or len(keys) != 1
            or not compare_digest(keys[0].encode(), configured.encode())):
        raise CombinationError(401, "UNAUTHORIZED")
    return settings


@router.post(
    "",
    response_model=DetailEnvelope,
    summary="조합·간식·음료 및 추천 이유 일괄 생성·저장 (내부 전용)",
    description=(
        "CMB-010 비동기 워커가 계산된 메인 상품·사이드 후보·사용자 프로필을 전달해 최종 조합을 "
        "저장하는 내부 전용 API입니다. Gateway에서 외부 접근이 차단되며 `X-Internal-Key` 인증이 필요합니다."
    ),
    openapi_extra=openapi_extra(security=INTERNAL_KEY_SECURITY),
    responses={
        400: error_response("입력 스냅샷 검증 오류", "VALIDATION_ERROR", "입력값을 확인해 주세요."),
        401: error_response("X-Internal-Key 누락 또는 불일치", "UNAUTHORIZED", "로그인이 필요합니다."),
        409: error_response(
            "메인 구성 오류, 후보 부족 또는 동일 생성 요청 충돌",
            "COMBINATION_GENERATION_CONFLICT",
            "같은 생성 요청이 다른 내용으로 이미 접수되었습니다.",
        ),
        502: error_response(
            "추천 이유 생성 실패",
            "RECOMMENDATION_GENERATION_FAILED",
            "추천 이유를 생성하지 못했어요. 다시 시도해 주세요.",
        ),
        503: error_response(
            "현재 상품 또는 취향 컨텍스트(PREFERENCE_CONTEXT_UNAVAILABLE) 조회 실패",
            "CURRENT_PRODUCT_UNAVAILABLE",
            "현재 상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
async def complete_combination(
    body: CombinationGenerationInput, db: Database, catalog: Products,
    settings: Annotated[Settings, Depends(internal_settings)],
):
    row = await generate_completed_combination(db, body, settings)
    context = DetailContext.model_validate(row.context)
    products = await catalog.current(context, row.owner, row.product_reviews)
    response = render(row.calculation, context, products)
    db.commit()
    return DetailEnvelope(data=response)
