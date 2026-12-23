import re
from collections.abc import AsyncIterator
from typing import Annotated

import httpx
from fastapi import APIRouter, Depends, Request
from sqlalchemy.orm import Session

from app.core.config import get_settings
from app.core.database import get_db
from app.schemas.combination_detail import (
    CombinationDetail,
    CombinationUpdate,
    DetailContext,
    DetailModel,
)
from app.services.combination_editor import (
    CombinationError,
    edit_combination,
    owned_combination,
    render,
)
from app.services.combination_products import CatalogProducts

router = APIRouter(prefix="/api/v1/combinations", tags=["combinations"])


def combination_owner(request: Request) -> str:
    # Gateway strips external X-User-Id and injects the authenticated member ID.
    # Deploy on a private service port, as required by AGENTS.md.
    values = request.headers.getlist("X-User-Id")
    if len(values) != 1 or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", values[0]):
        raise CombinationError(401, "UNAUTHORIZED")
    return values[0]


async def current_products(request: Request) -> AsyncIterator[CatalogProducts]:
    settings = request.app.state.combination_settings or get_settings()
    async with httpx.AsyncClient(
        base_url=settings.catalog_service_url, timeout=5.0, trust_env=False,
    ) as client:
        yield CatalogProducts(client)


class DetailEnvelope(DetailModel):
    success: bool = True
    data: CombinationDetail
    error: None = None


Owner = Annotated[str, Depends(combination_owner)]
Database = Annotated[Session, Depends(get_db)]
Products = Annotated[CatalogProducts, Depends(current_products)]


@router.get("/{combination_id}", response_model=DetailEnvelope, summary="CMB-011 조합 상세 조회")
async def combination_detail(combination_id: str, owner: Owner, db: Database, catalog: Products):
    row = owned_combination(db, combination_id, owner)
    context = DetailContext.model_validate(row.context)
    products = await catalog.current(context, owner, row.product_reviews)
    return DetailEnvelope(data=render(row.calculation, context, products))


@router.patch("/{combination_id}", response_model=DetailEnvelope,
              summary="CMB-012 슬라이더 단계·조합 이름 변경")
async def update_combination(
    combination_id: str, change: CombinationUpdate, owner: Owner, db: Database, catalog: Products,
):
    row = owned_combination(db, combination_id, owner)
    if row.version != change.version:
        raise CombinationError(409, "COMBINATION_VERSION_CONFLICT")
    context = DetailContext.model_validate(row.context)
    products = await catalog.current(context, owner, row.product_reviews)
    return DetailEnvelope(data=edit_combination(db, row, change, products))
