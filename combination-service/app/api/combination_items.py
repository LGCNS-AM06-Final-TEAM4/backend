"""CMB-013 through CMB-017."""

from typing import Annotated, Literal

from fastapi import APIRouter, Query, Request
from pydantic import Field
from starlette.concurrency import run_in_threadpool

from app.api.combination_details import Database, Owner, Products, expected_version
from app.api.common import ok, settings
from app.schemas.combination_detail import DetailContext, DetailModel, Identifier
from app.services.combination_editor import CombinationError
from app.services.edit_catalog import EditCatalog, purchases, snapshot, stored_category_id
from app.services.item_edit import commit_items, find_item, prepare

router = APIRouter(prefix="/api/v1/combinations/{combinationId}", tags=["combinations"])
Section = Literal["MAIN", "SIDE"]
AddQuantity = Annotated[int, Field(strict=True, ge=1, le=99)]


class Replace(DetailModel):
    productId: Identifier


class Add(Replace):
    section: Section
    quantity: AddQuantity = 1


class Exclude(DetailModel):
    excluded: bool


@router.get("/items/{itemId}/alternatives", summary="CMB-013 대체 상품 조회")
async def alternatives(
    combinationId: str,
    itemId: str,
    request: Request,
    owner: Owner,
    db: Database,
    catalog: Products,
    sort: Literal["POPULAR", "PRICE_ASC"] = "POPULAR",
    size: int = Query(20, ge=1, le=30),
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


@router.get("/addable-products", summary="CMB-015 추가 상품 검색")
async def search(
    combinationId: str,
    owner: Owner,
    db: Database,
    catalog: Products,
    keyword: str = Query(min_length=1),
    section: Section | None = None,
    cursor: str | None = Query(None, min_length=1),
    size: int = Query(20, ge=1, le=30),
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


@router.put("/items/{itemId}/product", summary="CMB-014 상품 교체")
async def replace_product(
    combinationId: str,
    itemId: str,
    change: Replace,
    request: Request,
    owner: Owner,
    db: Database,
    catalog: Products,
):
    return await apply_change(combinationId, itemId, change, request, owner, db, catalog)


@router.post("/items", status_code=201, summary="CMB-016 상품 추가")
async def add_product(
    combinationId: str, change: Add, request: Request, owner: Owner, db: Database, catalog: Products
):
    return await apply_change(combinationId, None, change, request, owner, db, catalog)


@router.patch("/items/{itemId}", summary="CMB-017 상품 빼기 및 복원")
async def exclude_product(
    combinationId: str,
    itemId: str,
    change: Exclude,
    request: Request,
    owner: Owner,
    db: Database,
    catalog: Products,
):
    return await apply_change(combinationId, itemId, change, request, owner, db, catalog)
