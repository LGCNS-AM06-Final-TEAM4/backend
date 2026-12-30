"""Compose a calculated main recipe plus snacks/drinks and one batch of LLM reasons."""

from copy import deepcopy

from sqlalchemy.dialects.postgresql import insert as pg_insert
from sqlalchemy.dialects.sqlite import insert as sqlite_insert
from sqlalchemy.orm import Session
from starlette.concurrency import run_in_threadpool

from app.core.config import Settings
from app.models.combination import Combination, CombinationGenerationCommand
from app.schemas.combination_detail import ItemAssignment, RecommendationGeneration
from app.schemas.combination_generation import CombinationGenerationInput
from app.services.combination_editor import (
    CombinationError,
    render,
    slider_context,
    store_completed_combination,
)
from app.services.preference_context import load_context
from app.services.side_recommendations import PROMPT_VERSION, explain_sides, select_sides
from app.services.withdrawal_guard import (
    acquire_user_withdrawal_lock,
    ensure_user_not_withdrawn,
)


async def generate_completed_combination(
    db: Session, request: CombinationGenerationInput, settings: Settings,
) -> Combination:
    """Worker hook: caller owns commit, including its result/status/outbox transaction.

    The reservation is held until commit/rollback, including during the single LLM call.
    Concurrent retries with the same resultId wait then reuse the committed result.
    """
    context = request.context
    if (any(item.role != "MAIN" or item.excluded for item in context.items)
            or context.sideRecommendations or context.recommendationGeneration is not None):
        raise CombinationError(400, "MAIN_COMPOSITION_INVALID")
    # Validate the actual calculated main and current prices before reserving or calling AI.
    render(request.calculation, slider_context(context), request.mainProducts)
    payload = request.model_dump(mode="json")
    # Include generation settings in the idempotency comparison; never persist the API key.
    payload["generationSettings"] = {"mode": settings.llm_mode,
                                     "model": settings.resolved_recommendation_model,
                                     "promptVersion": PROMPT_VERSION}
    insert = pg_insert if db.get_bind().dialect.name == "postgresql" else sqlite_insert
    statement = insert(CombinationGenerationCommand).values(
        id=context.combinationId, payload=payload,
    ).on_conflict_do_nothing(index_elements=["id"]).returning(
        CombinationGenerationCommand.id
    )
    def _reserve_and_guard():
        acquire_user_withdrawal_lock(db, request.owner)
        ensure_user_not_withdrawn(
            db, request.owner, error_factory=lambda: CombinationError(401, "UNAUTHORIZED")
        )
        return db.execute(statement).scalar_one_or_none()

    # A concurrent retry may wait on this reservation while the first request awaits OpenAI.
    # Keep the event loop free so the first request can finish and release its transaction.
    inserted_id = await run_in_threadpool(_reserve_and_guard)
    if inserted_id is None:
        command = db.get(CombinationGenerationCommand, context.combinationId)
        row = db.get(Combination, context.combinationId)
        if command.payload != payload:
            raise CombinationError(409, "COMBINATION_GENERATION_CONFLICT")
        if row is None or row.owner != request.owner:
            raise CombinationError(409, "COMBINATION_GENERATION_CONFLICT")
        return row
    if db.get(Combination, context.combinationId) is not None:
        raise CombinationError(409, "COMBINATION_GENERATION_CONFLICT")
    preference = await load_context(settings, request.owner)
    selected = select_sides(request.sideCandidates, request.profile,
                            {item.productId for item in context.items}, preference)
    reasons = await explain_sides(selected, request.profile, settings)
    generation = RecommendationGeneration(
        provider="OPENAI" if settings.llm_mode == "live" else "MOCK",
        model=settings.resolved_recommendation_model, promptVersion=PROMPT_VERSION,
        **({"preferenceEpoch": preference.versions.preferenceEpoch,
            "preferenceRevision": preference.versions.authorityRevision,
            "catalogVersion": preference.versions.catalogVersion,
            "dictionaryVersion": preference.versions.dictionaryVersion} if preference else {}),
    ) if reasons else None
    calculation, context, products = compose_sides(
        request.calculation, context, list(request.mainProducts), selected, reasons, generation,
    )
    context = context.model_copy(update={"situationKey": request.profile.situation})
    ensure_user_not_withdrawn(
        db, request.owner, error_factory=lambda: CombinationError(401, "UNAUTHORIZED")
    )
    return store_completed_combination(db, request.owner, calculation, context, products)


def compose_sides(calculation, context, products, selected, reasons, generation):
    """Pure assembly shared by the private hook and the durable generation worker."""
    calculation = deepcopy(calculation)
    main_categories = {
        p.productId: p.categoryId for p in products if p.categoryId is not None
    }
    for row in calculation.get("items", []):
        if isinstance(row, dict) and not row.get("categoryId"):
            category_id = main_categories.get(row.get("productId"))
            if category_id is not None:
                row["categoryId"] = category_id
    products = list(products)
    items = list(context.items)
    for candidate, _ in selected:
        product = candidate.product
        side_category = product.categoryId or candidate.categoryId
        if side_category is not None and product.categoryId is None:
            product = product.model_copy(update={"categoryId": side_category})
        items.append(ItemAssignment(itemId="side-" + product.productId,
                                    productId=product.productId, skuId=product.skuId,
                                    role="SIDE", excluded=True))
        side_item = {
            "productId": product.productId, "quantity": candidate.quantity,
            "unitPrice": product.discountPrice,
            "amount": product.discountPrice * candidate.quantity,
        }
        if side_category is not None:
            side_item["categoryId"] = side_category
        calculation["items"].append(side_item)
        products.append(product)
    calculation["itemCount"] = len(calculation["items"])
    calculation["totalAmount"] = sum(item["amount"] for item in calculation["items"])
    calculation["knownSubtotal"] = calculation["totalAmount"]
    context = context.model_copy(update={
        "items": items, "sliderLevel": 0, "sideRecommendations": reasons,
        "recommendationGeneration": generation,
    })
    return calculation, context, products
