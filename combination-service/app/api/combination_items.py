"""CMB-013 through CMB-017."""

from typing import Annotated, Literal

from fastapi import APIRouter, Path, Query, Request
from pydantic import Field
from starlette.concurrency import run_in_threadpool

from app.api.combination_details import Database, Owner, Products, expected_version
from app.api.common import ok, settings
from app.schemas.combination_detail import DetailContext, DetailModel, Identifier
from app.schemas.openapi import (
    IF_MATCH_REQUIRED_HEADER,
    AddableProductsEnvelope,
    AlternativesEnvelope,
    ItemEditEnvelope,
    error_response,
    openapi_extra,
)
from app.services.combination_editor import CombinationError
from app.services.edit_catalog import EditCatalog, purchases, snapshot, stored_category_id
from app.services.item_edit import commit_items, find_item, prepare

router = APIRouter(prefix="/api/v1/combinations/{combinationId}", tags=["Combinations"])
Section = Literal["MAIN", "SIDE"]
AddQuantity = Annotated[int, Field(strict=True, ge=1, le=99)]


class Replace(DetailModel):
    productId: Identifier


class Add(Replace):
    section: Section
    quantity: AddQuantity = 1


class Exclude(DetailModel):
    excluded: bool


@router.get(
    "/items/{itemId}/alternatives",
    summary="CMB-013 대체 상품 조회",
    description=(
        "조합 내 특정 항목(`itemId`)과 같은 카테고리의 판매 중 대체 상품 후보를 가격 차이, "
        "경고(`warnings`, `allergyNames`), 구매 이력과 함께 조회합니다."
    ),
    responses={
        200: {
            "model": AlternativesEnvelope,
            "description": "대체 상품 후보 조회 성공",
        },
        400: error_response("쿼리 파라미터 오류", "VALIDATION_ERROR", "입력값을 확인해 주세요."),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 조합 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response(
            "조합 또는 조합 항목을 찾을 수 없음",
            "ITEM_NOT_FOUND",
            "조합 상품을 찾을 수 없습니다.",
        ),
        503: error_response(
            "현재 상품/카탈로그/주문 이력 조회 실패 또는 서비스 장애",
            "CURRENT_PRODUCT_UNAVAILABLE",
            "현재 상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
async def alternatives(
    combinationId: Annotated[str, Path(description="조합 ID")],
    itemId: Annotated[str, Path(description="교체 대상 조합 항목 ID")],
    request: Request,
    owner: Owner,
    db: Database,
    catalog: Products,
    sort: Annotated[
        Literal["POPULAR", "PRICE_ASC"],
        Query(description="정렬 기준 (`POPULAR`: 인기순, `PRICE_ASC`: 낮은 가격순)"),
    ] = "POPULAR",
    size: int = Query(20, ge=1, le=30, description="조회할 대체 상품 개수 (1~30)"),
):
    row, safety = await run_in_threadpool(snapshot, db, combinationId, owner)
    context = DetailContext.model_validate(row.context)
    item = find_item(context, itemId)
    adapter = EditCatalog(catalog)
    source = await adapter.lookup_optional(item.productId)
    category_id = (
        source.categoryId if source is not None else stored_category_id(row, item.productId)
    )
    current = (
        await catalog.current(
            context.model_copy(update={"items": [item]}), owner, row.product_reviews
        )
    )[0]
    if current.discountPrice is None:
        raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
    candidates = await adapter.alternatives(
        category_id, sort, size, {i.productId for i in context.items}
    )
    bought = await purchases(settings(request), owner, [p.productId for p in candidates])
    return ok(
        {
            "current": {
                "productId": item.productId,
                "name": current.name,
                "price": current.discountPrice,
            },
            "candidates": [
                dict(
                    **p.display(safety),
                    rating=p.rating,
                    reviewCount=p.reviewCount,
                    purchasedBefore=p.productId in bought,
                    popularBadge=sort == "POPULAR" and index < 3,
                    priceDiff=p.discountPrice - current.discountPrice,
                )
                for index, p in enumerate(candidates)
            ],
        }
    )


@router.get(
    "/addable-products",
    summary="CMB-015 추가 상품 검색",
    description=(
        "조합에 새로 추가할 수 있는 상품을 키워드·섹션(`MAIN`/`SIDE`)·커서 기반으로 검색하며, "
        "사용자의 알레르기/제외 조건 경고(`warnings`, `allergyNames`)를 함께 반환합니다. "
        "같은 음식의 다른 표기와 띄어쓰기로도 찾습니다(예: 모차렐라 → 모짜렐라, 리코타치즈 → 리코타 치즈)."
    ),
    responses={
        200: {
            "model": AddableProductsEnvelope,
            "description": "추가 가능 상품 검색 성공",
        },
        400: error_response(
            "빈 검색어 또는 잘못된 커서/파라미터",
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
            "검색 조건 변경으로 커서 무효화",
            "STALE_CURSOR",
            "검색 조건이 변경되었습니다. 처음부터 다시 검색해 주세요.",
        ),
        410: error_response(
            "검색 세션 만료",
            "SEARCH_QUERY_EXPIRED",
            "검색이 만료되었습니다. 다시 검색해 주세요.",
        ),
        503: error_response(
            "카탈로그 검색 실패 또는 일시적 서비스 장애",
            "CURRENT_PRODUCT_UNAVAILABLE",
            "현재 상품 정보를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.",
        ),
    },
)
async def search(
    combinationId: Annotated[str, Path(description="조합 ID")],
    owner: Owner,
    db: Database,
    catalog: Products,
    keyword: str = Query(min_length=1, description="검색 키워드 (예: 파스타, 탄산수)"),
    section: Annotated[
        Section | None,
        Query(description="섹션 필터 (`MAIN` 또는 `SIDE`, 생략 시 전체)"),
    ] = None,
    cursor: str | None = Query(None, min_length=1, description="다음 페이지 커서 토큰"),
    size: int = Query(20, ge=1, le=30, description="페이지 크기 (1~30)"),
):
    if not keyword.strip() or (cursor is not None and not cursor.strip()):
        raise CombinationError(400, "VALIDATION_ERROR")
    _, safety = await run_in_threadpool(snapshot, db, combinationId, owner)
    return ok(
        await EditCatalog(catalog).search(
            owner,
            keyword.strip(),
            section,
            cursor.strip() if cursor is not None else None,
            size,
            safety,
        )
    )


async def apply_change(cid, item_id, change, request, owner, db, catalog):
    version = expected_version(request)
    row, safety = await run_in_threadpool(snapshot, db, cid, owner)
    if row.version != version:
        raise CombinationError(409, "VERSION_CONFLICT")
    prepared = await prepare(row, EditCatalog(catalog), owner, item_id, change, safety)
    return ok(await run_in_threadpool(commit_items, db, row, prepared))


@router.put(
    "/items/{itemId}/product",
    summary="CMB-014 상품 교체",
    description=(
        "조합 내 특정 항목(`itemId`)을 동일 카테고리의 대체 상품으로 교체하고 조합 버전을 1 증가시킵니다. "
        "`If-Match` 헤더에 현재 조합 `version`을 전달해야 합니다."
    ),
    openapi_extra=openapi_extra(
        headers=[IF_MATCH_REQUIRED_HEADER],
        examples={
            "replace_with_alternative": {
                "summary": "대체 상품으로 교체",
                "value": {"productId": "prod-pasta-002"},
            }
        },
    ),
    responses={
        200: {
            "model": ItemEditEnvelope,
            "description": "상품 교체 성공",
        },
        400: error_response(
            "다른 카테고리 상품 또는 입력값 오류",
            "VALIDATION_ERROR",
            "입력값을 확인해 주세요.",
        ),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 조합 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response(
            "조합, 조합 항목 또는 교체 대상 상품을 찾을 수 없음",
            "PRODUCT_NOT_FOUND",
            "상품을 찾을 수 없습니다.",
        ),
        409: error_response(
            "버전 충돌(VERSION_CONFLICT), 중복 상품(ALREADY_IN_COMBINATION) 또는 품절(PRODUCT_SOLD_OUT)",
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
async def replace_product(
    combinationId: Annotated[str, Path(description="조합 ID")],
    itemId: Annotated[str, Path(description="교체할 조합 항목 ID")],
    change: Replace,
    request: Request,
    owner: Owner,
    db: Database,
    catalog: Products,
):
    return await apply_change(combinationId, itemId, change, request, owner, db, catalog)


@router.post(
    "/items",
    status_code=201,
    summary="CMB-016 상품 추가",
    description=(
        "조합에 새 상품(`MAIN` 또는 `SIDE`)을 추가하고 조합 버전을 1 증가시킵니다. "
        "`If-Match` 헤더에 현재 조합 `version`을 전달해야 합니다."
    ),
    openapi_extra=openapi_extra(
        headers=[IF_MATCH_REQUIRED_HEADER],
        examples={
            "add_side_snack": {
                "summary": "사이드 간식/음료 추가",
                "value": {"productId": "prod-snack-001", "section": "SIDE", "quantity": 1},
            },
            "add_main_ingredient": {
                "summary": "메인 식재료 추가",
                "value": {"productId": "prod-cheese-003", "section": "MAIN", "quantity": 2},
            },
        },
    ),
    responses={
        201: {
            "model": ItemEditEnvelope,
            "description": "상품 추가 성공",
        },
        400: error_response(
            "섹션 불일치 또는 수량/입력값 오류",
            "VALIDATION_ERROR",
            "입력값을 확인해 주세요.",
        ),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 조합 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response(
            "조합 또는 추가 대상 상품을 찾을 수 없음",
            "PRODUCT_NOT_FOUND",
            "상품을 찾을 수 없습니다.",
        ),
        409: error_response(
            "버전 충돌(VERSION_CONFLICT), 중복 상품(ALREADY_IN_COMBINATION) 또는 품절(PRODUCT_SOLD_OUT)",
            "ALREADY_IN_COMBINATION",
            "이미 조합에 포함된 상품입니다.",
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
async def add_product(
    combinationId: Annotated[str, Path(description="조합 ID")],
    change: Add,
    request: Request,
    owner: Owner,
    db: Database,
    catalog: Products,
):
    return await apply_change(combinationId, None, change, request, owner, db, catalog)


@router.patch(
    "/items/{itemId}",
    summary="CMB-017 상품 빼기 및 복원",
    description=(
        "조합 내 특정 항목(`itemId`)을 제외(`excluded: true`)하거나 다시 복원(`excluded: false`)합니다. "
        "모든 상품이 제외될 수는 없으며 `If-Match` 헤더에 현재 조합 `version`을 전달해야 합니다."
    ),
    openapi_extra=openapi_extra(
        headers=[IF_MATCH_REQUIRED_HEADER],
        examples={
            "exclude_item": {
                "summary": "조합에서 상품 제외",
                "value": {"excluded": True},
            },
            "restore_item": {
                "summary": "제외된 상품 복원",
                "value": {"excluded": False},
            },
        },
    ),
    responses={
        200: {
            "model": ItemEditEnvelope,
            "description": "상품 제외 또는 복원 성공",
        },
        400: error_response(
            "마지막 남은 상품 제외 시도 또는 입력값 오류",
            "VALIDATION_ERROR",
            "입력값을 확인해 주세요.",
        ),
        401: error_response("인증 필요", "UNAUTHORIZED", "로그인이 필요합니다."),
        403: error_response(
            "다른 사용자의 조합 접근 금지",
            "FORBIDDEN",
            "다른 사용자의 조합에는 접근할 수 없습니다.",
        ),
        404: error_response(
            "조합 또는 조합 항목을 찾을 수 없음",
            "ITEM_NOT_FOUND",
            "조합 상품을 찾을 수 없습니다.",
        ),
        409: error_response(
            "If-Match 버전 불일치",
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
async def exclude_product(
    combinationId: Annotated[str, Path(description="조합 ID")],
    itemId: Annotated[str, Path(description="제외/복원할 조합 항목 ID")],
    change: Exclude,
    request: Request,
    owner: Owner,
    db: Database,
    catalog: Products,
):
    return await apply_change(combinationId, itemId, change, request, owner, db, catalog)
