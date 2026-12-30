"""Shared OpenAPI/Swagger response envelopes, error schemas, header specs, and helpers."""

from __future__ import annotations

from copy import deepcopy
from typing import Any, Generic, Literal, TypeVar

from fastapi import FastAPI
from fastapi.openapi.utils import get_openapi
from pydantic import BaseModel, ConfigDict, Field

from app.schemas.combination_detail import (
    CombinationItem,
    CombinationSaveResult,
    CombinationSnapshot,
    SliderLevel,
    WarningCode,
)
from app.schemas.shopping import Conditions, Mode

T = TypeVar("T")

OPENAPI_DESCRIPTION = (
    "Yorijori AI 장보기 조건 추출·기획전 카드·조합 생성·편집·저장 API 명세입니다.\n\n"
    "- **인증**: Gateway 통합 Swagger(`/swagger-ui.html`)에서 `Authorize` 버튼에 로그인 응답의 "
    "JWT `accessToken`을 입력하면 모든 공개 API(`/api/**`)에 자동 적용됩니다.\n"
    "- **멱등성(`Idempotency-Key`)**: 중복 실행을 방지하기 위한 UUID 문자열 헤더입니다.\n"
    "- **낙관적 잠금(`If-Match`)**: 현재 조합의 `version`(양의 정수 문자열, 예: `1`)을 전달합니다.\n"
    "- **내부 API(`/internal/**`)**: `X-Internal-Key` 인증이 필요하며 Gateway 통합 Swagger에서는 "
    "자동으로 제외됩니다."
)

OPENAPI_TAGS: list[dict[str, str]] = [
    {
        "name": "AI Shopping",
        "description": "AI 장보기 조건 추출·조회·보완/확정(CMB-001~003), 음성 전사(STT), 기획전 카드 생성·조회(CMB-004~005)",
    },
    {
        "name": "Generation Jobs",
        "description": "비동기 생성 작업 상태 조회 및 취소(CMB-006~007)",
    },
    {
        "name": "Combinations",
        "description": "조합 생성 요청·상세 조회·슬라이더/이름/상품 편집·저장(CMB-010~018) 및 도메인 헬스 체크",
    },
    {
        "name": "Internal Combinations",
        "description": "내부 서비스 전용 API(X-Internal-Key 필요, Gateway 외부 접근 차단)",
    },
    {
        "name": "Health",
        "description": "서비스 상태 점검 엔드포인트(Gateway 통합 Swagger 제외)",
    },
]

INTERNAL_KEY_SECURITY_NAME = "internalKey"
INTERNAL_KEY_SECURITY_SCHEME: dict[str, Any] = {
    "type": "apiKey",
    "in": "header",
    "name": "X-Internal-Key",
    "description": "내부 서비스 간 통신용 공유 키 (Gateway 외부 접근 차단 및 통합 Swagger 제외)",
}
INTERNAL_KEY_SECURITY: list[dict[str, list[str]]] = [{INTERNAL_KEY_SECURITY_NAME: []}]

IDEMPOTENCY_KEY_REQUIRED_HEADER: dict[str, Any] = {
    "name": "Idempotency-Key",
    "in": "header",
    "required": True,
    "description": "중복 요청 방지를 위한 필수 UUID 멱등성 키 (누락 또는 비UUID 형식 시 400 VALIDATION_ERROR)",
    "schema": {"type": "string", "format": "uuid"},
    "example": "550e8400-e29b-41d4-a716-446655440000",
}

IDEMPOTENCY_KEY_CONDITIONAL_HEADER: dict[str, Any] = {
    "name": "Idempotency-Key",
    "in": "header",
    "required": False,
    "description": (
        "조건부 필수 UUID 멱등성 키. `confirm: true` 확정 요청에서 인원(`headcount`)을 변경했거나 "
        "`headcount` 또는 `saveHeadcountAsDefault`를 포함할 때 필수입니다(누락 시 400 VALIDATION_ERROR). "
        "단순 조건 보완이나 인원 변경 없는 확정 시에는 생략할 수 있습니다."
    ),
    "schema": {"type": "string", "format": "uuid"},
    "example": "550e8400-e29b-41d4-a716-446655440000",
}

IF_MATCH_REQUIRED_HEADER: dict[str, Any] = {
    "name": "If-Match",
    "in": "header",
    "required": True,
    "description": (
        "낙관적 잠금용 현재 조합 버전(양의 정수 문자열, 예: `1`). "
        "누락 또는 형식 오류 시 428 PRECONDITION_REQUIRED, 버전 불일치 시 409 VERSION_CONFLICT를 반환합니다."
    ),
    "schema": {"type": "string", "pattern": r"^[1-9][0-9]{0,17}$"},
    "example": "1",
}


class ErrorDetail(BaseModel):
    model_config = ConfigDict(extra="allow")

    code: str = Field(description="오류 코드 (예: VALIDATION_ERROR, PRECONDITION_REQUIRED)")
    message: str = Field(description="사용자 안내 오류 메시지")
    requestId: str | None = Field(
        default=None,
        description="AI 추출 실패·타임아웃(502/504) 시 생성된 요청 ID",
    )


class ErrorResponse(BaseModel):
    success: Literal[False] = False
    data: None = None
    error: ErrorDetail


class ApiResponse(BaseModel, Generic[T]):
    success: Literal[True] = True
    data: T
    error: None = None


class ShoppingRequestData(BaseModel):
    requestId: str = Field(description="AI 장보기 요청 ID (UUID)")
    utterance: str = Field(description="사용자 원문 발화")
    cookMode: Mode = Field(description="조리 모드 (`COOK` 또는 `PREPARED`)")
    conditions: Conditions = Field(description="추출 및 보완된 장보기 조건")
    mentionedFields: list[str] = Field(description="발화에서 직접 언급된 조건 필드 목록")
    missingFields: list[Literal["SITUATION", "HEADCOUNT"]] = Field(
        description="확정 전 보완이 필요한 누락 필수 필드 목록"
    )
    defaultHeadcount: int | None = Field(
        default=None,
        description="사용자 기본 가구 인원수(미설정 시 null)",
    )
    status: Literal["EXTRACTED", "CONFIRMED", "FAILED"] = Field(description="요청 상태")


class ShoppingRequestEnvelope(ApiResponse[ShoppingRequestData]):
    pass


class AcceptedJobData(BaseModel):
    jobId: str = Field(description="비동기 생성 작업 ID (UUID)")
    status: Literal["RUNNING", "SUCCEEDED", "FAILED", "CANCELED"] = Field(
        description="작업 접수 시점 상태 (신규 접수는 RUNNING, 재요청 시 현재 상태)"
    )


class AcceptedJobEnvelope(ApiResponse[AcceptedJobData]):
    pass


class ConditionChip(BaseModel):
    field: Literal["date", "headcount"] = Field(description="조건 칩 필드 종류")
    label: str = Field(description="화면 표시용 조건 칩 라벨 (예: `12/5 토`, `4인분`)")


class EventCardItem(BaseModel):
    eventCardId: str = Field(description="기획전 카드 ID (UUID)")
    type: Literal["DUDU_PICK", "SEASON", "PERSONAL", "DEFAULT"] = Field(
        description="기획전 카드 유형"
    )
    title: str = Field(description="기획전 카드 제목")
    description: str = Field(description="기획전 카드 설명")
    imageUrl: str | None = Field(
        default=None,
        description=(
            "카드 이미지 URL (`imageStatus == READY`일 때만 존재). "
            "조리모드(`PREPARED`)는 추천 상품의 상품 이미지입니다."
        ),
    )
    imageStatus: Literal["PENDING", "READY", "FAILED"] = Field(
        description=(
            "카드 이미지 상태. 조리모드(`PREPARED`)는 이미지를 생성하지 않으므로 `PENDING`이 없고, "
            "상품 이미지가 없으면 `FAILED`입니다."
        )
    )


class EventCardsData(BaseModel):
    utterance: str = Field(description="사용자 원문 발화")
    conditionChips: list[ConditionChip] = Field(description="확정 조건 요약 칩 목록")
    totalCount: int = Field(ge=0, le=4, description="생성된 기획전 카드 수 (0~4)")
    cards: list[EventCardItem] = Field(description="기획전 카드 목록")


class EventCardsEnvelope(ApiResponse[EventCardsData]):
    pass


class GenerationJobStatusData(BaseModel):
    jobId: str = Field(description="비동기 생성 작업 ID")
    type: Literal["EVENT_CARDS", "COMBINATION"] = Field(description="생성 작업 종류")
    status: Literal["RUNNING", "SUCCEEDED", "FAILED", "CANCELED"] = Field(description="작업 상태")
    stage: str | None = Field(
        default=None,
        description="현재 진행 단계 (예: UNDERSTANDING, PICKING_PRODUCTS, SETTING_CARDS)",
    )
    requestId: str = Field(description="연결된 AI 장보기 요청 ID")
    eventCardId: str | None = Field(
        default=None,
        description="조합 생성 작업일 때 선택한 기획전 카드 ID",
    )
    resultId: str | None = Field(
        default=None,
        description="조합 생성 성공 시 생성된 combinationId",
    )
    errorCode: str | None = Field(
        default=None,
        description="작업 실패 시 오류 코드",
    )


class GenerationJobStatusEnvelope(ApiResponse[GenerationJobStatusData]):
    pass


class CurrentAlternativeProduct(BaseModel):
    productId: str = Field(description="현재 조합에 담긴 상품 ID")
    name: str = Field(description="현재 상품명")
    price: int = Field(ge=0, description="현재 상품 할인가(비교 기준가)")


class AlternativeCandidate(BaseModel):
    productId: str = Field(description="대체 후보 상품 ID")
    name: str = Field(description="대체 후보 상품명")
    imageUrl: str | None = Field(default=None, description="상품 대표 이미지 URL")
    price: int | None = Field(default=None, ge=0, description="정가")
    discountPrice: int | None = Field(default=None, ge=0, description="할인가")
    warnings: list[WarningCode] = Field(description="알레르기/비선호 경고 코드 목록")
    allergyNames: list[str] = Field(
        description="사용자 알레르기 조건과 실제 일치한 원인 알레르기 이름 목록 (일치 없으면 빈 배열)"
    )
    rating: float | None = Field(default=None, description="상품 평점")
    reviewCount: int | None = Field(default=None, ge=0, description="리뷰 수")
    purchasedBefore: bool = Field(description="사용자의 이전 구매 이력 여부")
    popularBadge: bool = Field(description="인기순 상위 3개 배지 여부")
    priceDiff: int = Field(description="현재 상품 대비 가격 차이(음수면 더 저렴)")


class AlternativesData(BaseModel):
    current: CurrentAlternativeProduct = Field(description="교체 대상 현재 상품 정보")
    candidates: list[AlternativeCandidate] = Field(description="대체 가능 상품 후보 목록")


class AlternativesEnvelope(ApiResponse[AlternativesData]):
    pass


class AddableProductItem(BaseModel):
    productId: str = Field(description="추가 가능 상품 ID")
    name: str = Field(description="상품명")
    imageUrl: str | None = Field(default=None, description="상품 대표 이미지 URL")
    price: int | None = Field(default=None, ge=0, description="정가")
    discountPrice: int | None = Field(default=None, ge=0, description="할인가")
    warnings: list[WarningCode] = Field(description="알레르기/비선호 경고 코드 목록")
    allergyNames: list[str] = Field(
        description="사용자 알레르기 조건과 실제 일치한 원인 알레르기 이름 목록 (일치 없으면 빈 배열)"
    )
    brand: str | None = Field(default=None, description="브랜드명")
    soldOut: bool = Field(description="품절 여부")


class AddableProductsData(BaseModel):
    items: list[AddableProductItem] = Field(description="검색된 추가 가능 상품 목록")
    nextCursor: str | None = Field(default=None, description="다음 페이지 조회용 커서")
    hasNext: bool = Field(description="다음 페이지 존재 여부")


class AddableProductsEnvelope(ApiResponse[AddableProductsData]):
    pass


class ItemEditResult(BaseModel):
    item: CombinationItem = Field(description="변경·추가·제외/복원된 조합 상품 항목")
    itemCount: int = Field(ge=0, description="현재 포함된 총 상품 수")
    totalAmount: int = Field(ge=0, description="현재 포함된 상품 총 금액")
    remainingWarningCount: int = Field(ge=0, description="포함된 상품 중 경고가 남은 상품 수")
    sliderLevels: list[SliderLevel] = Field(description="갱신된 슬라이더 단계별 구성 목록")
    version: int = Field(ge=1, description="갱신된 조합 버전 (다음 편집 시 If-Match에 사용)")
    draftSavedAt: str = Field(description="임시 저장 시각 (UTC ISO-8601)")


class ItemEditEnvelope(ApiResponse[ItemEditResult]):
    pass


class CombinationSaveEnvelope(ApiResponse[CombinationSaveResult]):
    pass


class CombinationSnapshotEnvelope(ApiResponse[CombinationSnapshot]):
    pass


def error_response(
    description: str,
    code: str,
    message: str,
    *,
    extra: dict[str, Any] | None = None,
) -> dict[str, Any]:
    error_body: dict[str, Any] = {"code": code, "message": message}
    if extra:
        error_body.update(extra)
    return {
        "model": ErrorResponse,
        "description": description,
        "content": {
            "application/json": {
                "example": {
                    "success": False,
                    "data": None,
                    "error": error_body,
                }
            }
        },
    }


def openapi_extra(
    *,
    headers: list[dict[str, Any]] | None = None,
    examples: dict[str, dict[str, Any]] | None = None,
    security: list[dict[str, list[str]]] | None = None,
) -> dict[str, Any]:
    extra: dict[str, Any] = {}
    if headers:
        extra["parameters"] = [deepcopy(header) for header in headers]
    if examples:
        extra["requestBody"] = {
            "content": {
                "application/json": {
                    "examples": deepcopy(examples),
                }
            }
        }
    if security:
        extra["security"] = deepcopy(security)
    return extra


def install_openapi(app: FastAPI) -> None:
    """Attach customized OpenAPI 3.1 schema builder without changing runtime behavior."""

    def custom_openapi() -> dict[str, Any]:
        if app.openapi_schema is not None:
            return app.openapi_schema

        schema = get_openapi(
            title=app.title,
            version=app.version,
            description=app.description,
            routes=app.routes,
            tags=OPENAPI_TAGS,
        )

        components = schema.setdefault("components", {})
        security_schemes = components.setdefault("securitySchemes", {})
        security_schemes[INTERNAL_KEY_SECURITY_NAME] = deepcopy(INTERNAL_KEY_SECURITY_SCHEME)

        for path_item in schema.get("paths", {}).values():
            if not isinstance(path_item, dict):
                continue
            for method, operation in path_item.items():
                if method not in {"get", "post", "put", "patch", "delete"}:
                    continue
                if not isinstance(operation, dict):
                    continue
                responses = operation.get("responses")
                if not isinstance(responses, dict):
                    continue
                resp_422 = responses.get("422")
                if isinstance(resp_422, dict):
                    ref = (
                        resp_422.get("content", {})
                        .get("application/json", {})
                        .get("schema", {})
                        .get("$ref")
                    )
                    if ref == "#/components/schemas/HTTPValidationError":
                        responses.pop("422", None)

        schemas = components.get("schemas")
        if isinstance(schemas, dict):
            serialized = str(schema.get("paths", {}))
            for unused in ("HTTPValidationError", "ValidationError"):
                if f"#/components/schemas/{unused}" not in serialized:
                    schemas.pop(unused, None)

        app.openapi_schema = schema
        return app.openapi_schema

    app.openapi = custom_openapi  # type: ignore[method-assign]
