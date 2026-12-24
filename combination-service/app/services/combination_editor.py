"""Deterministic slider snapshots and transactional edits, with no AI dependency."""

import logging
from datetime import UTC, datetime
from uuid import uuid4

from sqlalchemy import select, update
from sqlalchemy.orm import Session

from app.models.combination import Combination, CombinationOutbox
from app.schemas.combination_detail import CurrentProduct, DetailContext, SliderLevel
from app.services.combination_detail import DetailAssemblyError, assemble_combination_detail


class CombinationError(ValueError):
    def __init__(self, status: int, code: str):
        super().__init__(code)
        self.status, self.code = status, code


def slider_context(context: DetailContext) -> DetailContext:
    """Keep every main item; add supplied side items in their saved recommendation order."""
    main = [item.itemId for item in context.items if item.role == "MAIN"]
    if not main or any(item.excluded for item in context.items if item.role == "MAIN"):
        raise DetailAssemblyError("MAIN_ITEMS_INVALID")
    side = [item.itemId for item in context.items if item.role == "SIDE"]
    reasons = {row.itemId: row.reasonMessage for row in context.sideRecommendations}
    levels = [
        SliderLevel(
            level=index,
            includedItemIds=main + side[:index],
            totalAmount=0,
            reasonMessage=("메인 상품을 유지한 기본 구성입니다." if index == 0 else
                           reasons.get(side[index - 1],
                                       f"메인 상품에 추천 사이드 {index}개를 더한 구성입니다.")),
        )
        for index in range(len(side) + 1)
    ]
    included = {item.itemId for item in context.items if not item.excluded}
    selected = next((level.level for level in levels if set(level.includedItemIds) == included), None)
    if selected is None:
        raise DetailAssemblyError("SLIDER_SNAPSHOT_INVALID")
    return context.model_copy(update={"sliderLevels": levels, "sliderLevel": selected})


def select_level(context: DetailContext, level: int) -> DetailContext:
    selected = next((row for row in context.sliderLevels if row.level == level), None)
    if selected is None:
        raise CombinationError(400, "INVALID_SLIDER_LEVEL")
    included = set(selected.includedItemIds)
    if not included:
        raise CombinationError(400, "VALIDATION_ERROR")
    main = {item.itemId for item in context.items if item.role == "MAIN"}
    # A main item explicitly removed by CMB-017 is absent from every level.
    active_main = main.intersection(*(set(s.includedItemIds) for s in context.sliderLevels))
    if not main or (main & included) != active_main:
        raise DetailAssemblyError("MAIN_ITEMS_INVALID")
    return context.model_copy(update={
        "sliderLevel": level,
        "items": [item.model_copy(update={"excluded": item.itemId not in included})
                  for item in context.items],
    })


def render(calculation: dict, context: DetailContext, products: list[CurrentProduct]):
    # Reprice all saved configurations from one current snapshot, never reselect products.
    levels = []
    for level in context.sliderLevels:
        result = assemble_combination_detail(
            calculation, select_level(context, level.level), products
        )
        levels.append(level.model_copy(update={"totalAmount": result.response.totalAmount}))
    result = assemble_combination_detail(
        calculation, context.model_copy(update={"sliderLevels": levels}), products
    )
    for issue in result.review_issues:
        logging.getLogger(__name__).warning(
            "Combination review required: combination=%s item=%s code=%s",
            context.combinationId, issue.item_id, issue.code,
        )
    return result.response


def append_draft_outbox(
    db: Session, owner: str, context: DetailContext, calculation: dict,
) -> CombinationOutbox:
    quantities = {
        row["productId"]: row["quantity"]
        for row in calculation.get("items", [])
        if isinstance(row, dict)
    }
    items = [
        {
            "productId": item.productId,
            "skuId": item.skuId,
            "quantity": quantities.get(item.productId, 1),
            "role": item.role,
        }
        for item in context.items
        if not item.excluded
    ]
    if not items:
        raise CombinationError(400, "VALIDATION_ERROR")
    occurred_at = datetime.now(UTC).replace(microsecond=0)
    event_id = str(uuid4())
    payload = {
        "eventId": event_id,
        "userId": owner,
        "combinationId": context.combinationId,
        "action": "DRAFT",
        "version": context.version,
        "situationKey": context.situationKey,
        "mode": context.mode,
        "servings": context.servings,
        "title": context.title,
        "imageUrl": context.imageUrl,
        "items": items,
        "occurredAt": occurred_at.isoformat().replace("+00:00", "Z"),
    }
    row = CombinationOutbox(
        event_id=event_id,
        event_type="CombinationSaveRequested",
        aggregate_type="Combination",
        aggregate_id=context.combinationId,
        aggregate_revision=context.version,
        schema_version="1",
        payload=payload,
        occurred_at=occurred_at,
        published_at=None,
        attempt_count=0,
    )
    db.add(row)
    return row


def store_completed_combination(
    db: Session, owner: str, calculation: dict, context: DetailContext,
    products: list[CurrentProduct],
) -> Combination:
    """#129 hook: context.combinationId MUST be its resultId. Caller commits result/outbox.

    Inputs contain main and ordered side candidates already selected by generation.
    No synthetic rows are created on server startup or on a missing GET.
    """
    context = slider_context(context)
    response = render(calculation, context, products)
    context = context.model_copy(update={"sliderLevels": response.sliderLevels})
    product_categories = {
        product.productId: product.categoryId
        for product in products
        if product.categoryId is not None
    }
    stored_calculation = calculation
    if product_categories and isinstance(calculation.get("items"), list):
        stored_items = []
        changed_calc = False
        for item in calculation["items"]:
            if (
                isinstance(item, dict)
                and not item.get("categoryId")
                and item.get("productId") in product_categories
            ):
                stored_items.append({**item, "categoryId": product_categories[item["productId"]]})
                changed_calc = True
            else:
                stored_items.append(item)
        if changed_calc:
            stored_calculation = {**calculation, "items": stored_items}
    row = Combination(
        id=context.combinationId, owner=owner, version=context.version,
        calculation=stored_calculation, context=context.model_dump(mode="json"),
        product_reviews=[{
            "productId": product.productId, "skuId": product.skuId,
            "warnings": product.warnings, "allergyChecked": product.allergyChecked,
            "name": product.name, "imageUrl": product.imageUrl,
            "price": product.price, "discountPrice": product.discountPrice,
            "saleStatus": product.saleStatus, "soldOut": product.soldOut,
            **({"categoryId": product.categoryId} if product.categoryId is not None else {}),
        } for product in products],
    )
    db.add(row)
    db.flush()
    append_draft_outbox(db, owner, context, stored_calculation)
    return row


def owned_combination(db: Session, combination_id: str, owner: str) -> Combination:
    row = db.scalar(select(Combination).where(Combination.id == combination_id))
    if row is None:
        raise CombinationError(404, "COMBINATION_NOT_FOUND")
    if row.owner != owner:
        raise CombinationError(403, "FORBIDDEN")
    return row


def owned_combination_snapshot(db: Session, combination_id: str, owner: str) -> Combination:
    """Release the read transaction before awaiting Catalog or Order.

    Detach before rollback so SQLAlchemy does not expire the loaded snapshot.
    Edits still use the snapshot version in their conditional UPDATE.
    """
    row = owned_combination(db, combination_id, owner)
    db.expunge(row)
    db.rollback()
    return row


def edit_combination(db: Session, row: Combination, change, products: list[CurrentProduct],
                     expected_version: int):
    if row.version != expected_version:
        raise CombinationError(409, "VERSION_CONFLICT")
    context = DetailContext.model_validate(row.context)
    if change.sliderLevel is not None:
        context = select_level(context, change.sliderLevel)
    if change.title is not None:
        context = context.model_copy(update={"title": change.title})
    return save_edit(db, row, context, products, row.calculation)


def save_edit(db, row, context, products, calculation):
    if not any(not item.excluded for item in context.items):
        raise CombinationError(400, "VALIDATION_ERROR")
    context = context.model_copy(update={
        "version": row.version + 1,
        "draftSavedAt": datetime.now(UTC).replace(microsecond=0).isoformat().replace("+00:00", "Z"),
    })
    response = render(calculation, context, products)
    context = context.model_copy(update={"sliderLevels": response.sliderLevels})
    changed = db.execute(
        update(Combination).where(Combination.id == row.id, Combination.owner == row.owner,
                                  Combination.version == row.version)
        .values(context=context.model_dump(mode="json"), version=context.version,
                calculation=calculation,
                product_reviews=[p.model_dump(mode="json") for p in products])
        .execution_options(synchronize_session=False)
    )
    if changed.rowcount != 1:
        db.rollback()
        raise CombinationError(409, "VERSION_CONFLICT")
    append_draft_outbox(db, row.owner, context, calculation)
    db.commit()
    return response
