"""Private generation boundary for the CMB-010 worker; Gateway blocks /internal/**."""

from hmac import compare_digest
from typing import Annotated

from fastapi import APIRouter, Depends, Request

from app.api.combination_details import Database, DetailEnvelope, Products
from app.core.config import Settings, get_settings
from app.schemas.combination_detail import DetailContext
from app.schemas.combination_generation import CombinationGenerationInput
from app.services.combination_editor import CombinationError, render
from app.services.combination_generation import generate_completed_combination

router = APIRouter(prefix="/internal/v1/combinations", tags=["internal-combinations"])


def internal_settings(request: Request) -> Settings:
    settings = (
        getattr(request.app.state, "settings", None)
        or getattr(request.app.state, "combination_settings", None)
        or get_settings()
    )
    keys = request.headers.getlist("X-Internal-Key")
    configured = (settings.internal_key or settings.internal_api_key).strip()
    if (not configured or configured.startswith("replace-with-") or len(keys) != 1
            or not compare_digest(keys[0].encode(), configured.encode())):
        raise CombinationError(401, "UNAUTHORIZED")
    return settings


@router.post("", response_model=DetailEnvelope, summary="조합·간식·음료 및 추천 이유 일괄 생성·저장")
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
