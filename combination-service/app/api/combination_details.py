import logging
import re
from collections.abc import AsyncIterator
from datetime import UTC, datetime, timedelta
from typing import Annotated

import httpx
from fastapi import APIRouter, Depends, Path, Request
from sqlalchemy.orm import Session
from starlette.concurrency import run_in_threadpool

from app.api.common import owner
from app.core.config import get_settings
from app.core.database import get_db
from app.schemas.combination_detail import (
    CombinationDetail,
    CombinationUpdate,
    CombinationUpdateResult,
    DetailContext,
    DetailModel,
)
from app.schemas.openapi import IF_MATCH_REQUIRED_HEADER, error_response, openapi_extra
from app.services.combination_editor import (
    CombinationError,
    edit_combination,
    format_utc_seconds,
    owned_combination_snapshot,
    render,
)
from app.services.combination_products import CatalogProducts
from app.services.generation_samples import SampleProducts

router = APIRouter(prefix="/api/v1/combinations", tags=["Combinations"])


def combination_owner(request: Request) -> str:
    return owner(request)


async def current_products(
    request: Request,
) -> AsyncIterator[CatalogProducts | SampleProducts]:
    settings = (
        getattr(request.app.state, "settings", None)
        or getattr(request.app.state, "combination_settings", None)
        or get_settings()
    )
    async with httpx.AsyncClient(
        base_url=settings.catalog_service_url, timeout=5.0, trust_env=False,
    ) as client:
        catalog = CatalogProducts(client, settings.internal_key)
        yield SampleProducts(catalog) if settings.generation_sample_data else catalog


def _utc_now() -> datetime:
    return datetime.now(UTC)


def _parse_utc_timestamp(value: object) -> datetime | None:
    if not isinstance(value, str):
        return None
    text = value.strip()
    if not text:
        return None
    try:
        parsed = datetime.fromisoformat(text)
        if parsed.utcoffset() is None:
            return None
        return parsed.astimezone(UTC)
    except (ValueError, TypeError, OverflowError):
        return None


def _parse_last_save_at(value: datetime | str | None) -> datetime | None:
    if value is None:
        return None
    if isinstance(value, datetime):
        if value.tzinfo is None:
            return value.replace(tzinfo=UTC)
        try:
            return value.astimezone(UTC)
        except (ValueError, TypeError, OverflowError):
            return None
    return _parse_utc_timestamp(value)


def _is_save_pending(
    last_save_at: datetime | None,
    pending_seconds: int,
    now_utc: datetime,
) -> bool:
    if last_save_at is None or pending_seconds <= 0:
        return False
    elapsed = now_utc - last_save_at
    return timedelta(0) <= elapsed <= timedelta(seconds=pending_seconds)


async def order_saved_status(
    request: Request,
    owner: str,
    combination_id: str,
    fallback: bool,
    last_save_occurred_at: datetime | str | None = None,
) -> bool:
    settings = (
        getattr(request.app.state, "settings", None)
        or getattr(request.app.state, "combination_settings", None)
        or get_settings()
    )
    if not settings.order_service_url.strip():
        return fallback
    last_save_at = _parse_last_save_at(last_save_occurred_at)
    if last_save_occurred_at is not None and last_save_at is None:
        logging.getLogger(__name__).warning(
            "Ignoring invalid last_save_occurred_at combination=%s owner=%s",
            combination_id,
            owner,
        )
    pending_seconds = settings.order_save_pending_seconds
    last_error = None
    async with httpx.AsyncClient(
        base_url=settings.order_service_url, timeout=2.0, trust_env=False,
    ) as client:
        for attempt in range(2):
            try:
                response = await client.get(
                    f"/internal/v1/users/{owner}/my-combinations/by-combination/{combination_id}",
                    headers={"X-Internal-Key": settings.internal_key},
                )
                if response.status_code == 200:
                    body = response.json()
                    if (
                        isinstance(body, dict)
                        and body.get("success") is True
                        and isinstance(body.get("data"), dict)
                    ):
                        data = body["data"]
                        value = data.get("saved")
                        if type(value) is bool:
                            if value is True:
                                return True
                            if "savedStateAt" not in data:
                                return False
                            raw_state_at = data["savedStateAt"]
                            if raw_state_at is None:
                                return _is_save_pending(
                                    last_save_at, pending_seconds, _utc_now()
                                )
                            order_state_at = _parse_utc_timestamp(raw_state_at)
                            if order_state_at is None:
                                last_error = "invalid savedStateAt"
                                break
                            is_pending = _is_save_pending(
                                last_save_at, pending_seconds, _utc_now()
                            )
                            return bool(
                                is_pending
                                and last_save_at is not None
                                and last_save_at > order_state_at
                            )
                    last_error = "invalid response"
                    break
                if response.status_code == 404:
                    body = response.json()
                    error = body.get("error") if isinstance(body, dict) else None
                    if (
                        isinstance(error, dict)
                        and error.get("code") == "MY_COMBINATION_NOT_FOUND"
                    ):
                        return _is_save_pending(
                            last_save_at, pending_seconds, _utc_now()
                        )
                    last_error = "HTTP 404"
                    break
                if response.status_code < 500:
                    return fallback
                last_error = f"HTTP {response.status_code}"
            except httpx.TimeoutException as error:
                last_error = type(error).__name__
            except (httpx.HTTPError, ValueError, TypeError) as error:
                last_error = type(error).__name__
                break
            if attempt == 0:
                continue
    logging.getLogger(__name__).warning(
        "Order saved status lookup failed; using fallback combination=%s owner=%s error=%s",
        combination_id, owner, last_error,
    )
    return fallback


class DetailEnvelope(DetailModel):
    success: bool = True
    data: CombinationDetail
    error: None = None


class UpdateEnvelope(DetailModel):
    success: bool = True
    data: CombinationUpdateResult
    error: None = None


Owner = Annotated[str, Depends(combination_owner)]
Database = Annotated[Session, Depends(get_db)]
Products = Annotated[CatalogProducts | SampleProducts, Depends(current_products)]


@router.get(
    "/{combinationId}",
    response_model=DetailEnvelope,
    summary="CMB-011 조합 상세 조회",
    description=(
        "생성된 조합의 최신 상품 가격·품절·경고(`warnings`, `allergyNames`) 정보, 슬라이더 단계별 구성, "
        "사이드 추천 이유 및 저장 여부(`saved`)를 조회합니다."
    ),
    responses={
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 조합 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response("조합을 찾을 수 없음", "COMBINATION_NOT_FOUND", "조합을 찾을 수 없습니다."),
        409: error_response(
            "저장된 조합 구성 스냅샷 무결성 오류",
            "SLIDER_SNAPSHOT_INVALID",
            "slider snapshot invalid",
        ),
        503: error_response(
            "현재 상품 정보 조회 실패 또는 일시적 서비스 장애",
            "CURRENT_PRODUCT_UNAVAILABLE",
            "현재 상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
async def combination_detail(
    combinationId: Annotated[str, Path(description="조회할 조합 ID")],
    request: Request,
    owner: Owner,
    db: Database,
    catalog: Products,
):
    row = await run_in_threadpool(owned_combination_snapshot, db, combinationId, owner)
    context = DetailContext.model_validate(row.context)
    products = await catalog.current(context, owner, row.product_reviews)
    detail = render(row.calculation, context, products)
    saved = await order_saved_status(
        request,
        owner,
        combinationId,
        detail.saved,
        format_utc_seconds(row.last_save_occurred_at),
    )
    if saved != detail.saved:
        detail = detail.model_copy(update={"saved": saved})
    return DetailEnvelope(data=detail)


def expected_version(request: Request) -> int:
    values = request.headers.getlist("If-Match")
    if len(values) != 1 or not re.fullmatch(r"[1-9][0-9]{0,17}", values[0].strip()):
        raise CombinationError(428, "PRECONDITION_REQUIRED")
    return int(values[0].strip())


@router.patch(
    "/{combinationId}",
    response_model=UpdateEnvelope,
    summary="CMB-012 슬라이더 단계·조합 이름 변경",
    description=(
        "조합의 이름(`title`) 또는 슬라이더 단계(`sliderLevel`)를 변경하고 버전을 1 증가시킵니다. "
        "`If-Match` 헤더에 현재 조합 `version`을 반드시 전달해야 합니다."
    ),
    openapi_extra=openapi_extra(
        headers=[IF_MATCH_REQUIRED_HEADER],
        examples={
            "change_slider_level": {
                "summary": "슬라이더 단계 변경",
                "value": {"sliderLevel": 1},
            },
            "rename_combination": {
                "summary": "조합 이름 변경",
                "value": {"title": "주말 집들이 파스타 세트"},
            },
            "update_both": {
                "summary": "조합 이름 및 슬라이더 단계 동시 변경",
                "value": {"title": "주말 집들이 파스타 풀세트", "sliderLevel": 2},
            },
        },
    ),
    responses={
        400: error_response(
            "변경 값 누락·형식 오류 또는 허용 범위를 벗어난 슬라이더 단계",
            "INVALID_SLIDER_LEVEL",
            "슬라이더 범위를 벗어난 단계입니다.",
        ),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 조합 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response("조합을 찾을 수 없음", "COMBINATION_NOT_FOUND", "조합을 찾을 수 없습니다."),
        409: error_response(
            "If-Match 버전 불일치 (최신 버전 재조회 필요)",
            "VERSION_CONFLICT",
            "다른 기기에서 조합이 변경되었습니다. 최신 내용을 불러왔어요.",
        ),
        428: error_response(
            "If-Match 헤더 누락 또는 형식 오류",
            "PRECONDITION_REQUIRED",
            "현재 조합 버전을 확인한 뒤 다시 시도해 주세요.",
        ),
        503: error_response(
            "현재 상품 정보 조회 실패 또는 일시적 서비스 장애",
            "CURRENT_PRODUCT_UNAVAILABLE",
            "현재 상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
async def update_combination(
    combinationId: Annotated[str, Path(description="수정할 조합 ID")],
    request: Request,
    change: CombinationUpdate,
    owner: Owner,
    db: Database,
    catalog: Products,
):
    version = expected_version(request)
    row = await run_in_threadpool(owned_combination_snapshot, db, combinationId, owner)
    if row.version != version:
        raise CombinationError(409, "VERSION_CONFLICT")
    context = DetailContext.model_validate(row.context)
    products = await catalog.current(context, owner, row.product_reviews)
    detail = await run_in_threadpool(edit_combination, db, row, change, products, version)
    level = next(level for level in detail.sliderLevels if level.level == detail.sliderLevel)
    return UpdateEnvelope(data=CombinationUpdateResult(
        combinationId=detail.combinationId,
        title=detail.title,
        sliderLevel=detail.sliderLevel,
        itemCount=detail.itemCount,
        totalAmount=detail.totalAmount,
        includedItemIds=level.includedItemIds,
        version=detail.version,
        draftSavedAt=detail.draftSavedAt,
    ))
