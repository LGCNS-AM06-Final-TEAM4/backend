"""Deterministic slider snapshots and transactional edits, with no AI dependency."""

import hashlib
import json
import logging
import re
from datetime import UTC, datetime, timedelta
from uuid import uuid4

from pydantic import ValidationError
from sqlalchemy import select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session

from app.models.combination import (
    Combination,
    CombinationOutbox,
    CombinationSaveCommand,
)
from app.schemas.combination_detail import (
    CombinationSnapshot,
    CurrentProduct,
    DetailContext,
    SliderLevel,
    SnapshotItem,
)
from app.services.allergens import normalize_warning_state
from app.services.card_images import rejected_urls
from app.services.combination_detail import DetailAssemblyError, assemble_combination_detail
from app.services.withdrawal_guard import (
    ensure_user_not_withdrawn,
    is_user_withdrawn,
    user_withdrawal_lock,
)

MAX_SAVE_CLOCK_SKEW_SECONDS = 5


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
            reasonMessage=(None if index == 0 else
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


def _serialize_product_review(product: CurrentProduct) -> dict:
    warnings, allergy_names = normalize_warning_state(product.warnings, product.allergyNames)
    return {
        "productId": product.productId,
        "skuId": product.skuId,
        "warnings": warnings,
        "allergyNames": allergy_names,
        "allergyChecked": product.allergyChecked,
        "name": product.name,
        "imageUrl": product.imageUrl,
        "price": product.price,
        "discountPrice": product.discountPrice,
        "saleStatus": product.saleStatus,
        "soldOut": product.soldOut,
        **({"categoryId": product.categoryId} if product.categoryId is not None else {}),
    }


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
        product_reviews=[_serialize_product_review(product) for product in products],
    )
    db.add(row)
    db.flush()
    append_draft_outbox(db, owner, context, stored_calculation)
    return row


def owned_combination(
    db: Session,
    combination_id: str,
    owner: str,
    *,
    check_withdrawn: bool = True,
) -> Combination:
    if check_withdrawn:
        ensure_user_not_withdrawn(
            db, owner, error_factory=lambda: CombinationError(401, "UNAUTHORIZED")
        )
    row = db.scalar(select(Combination).where(Combination.id == combination_id))
    if row is None:
        raise CombinationError(404, "COMBINATION_NOT_FOUND")
    if row.owner != owner:
        raise CombinationError(403, "FORBIDDEN")
    return row


def without_rejected_image(db: Session, context: dict) -> dict:
    """The stored context, without its image when that did not pass the review."""
    url = context.get("imageUrl") if isinstance(context, dict) else None
    if isinstance(url, str) and rejected_urls(db, [url]):
        return {**context, "imageUrl": None}
    return context


def owned_combination_snapshot(db: Session, combination_id: str, owner: str) -> Combination:
    """Release the read transaction before awaiting Catalog or Order.

    Detach before rollback so SQLAlchemy does not expire the loaded snapshot.
    Edits still use the snapshot version in their conditional UPDATE.
    """
    row = owned_combination(db, combination_id, owner)
    context = without_rejected_image(db, row.context)
    db.expunge(row)
    db.rollback()
    row.context = context
    return row


def utc_now_seconds() -> datetime:
    return datetime.now(UTC).replace(microsecond=0)


def normalize_utc_seconds(value: datetime | None) -> datetime | None:
    if value is None:
        return None
    if value.tzinfo is None:
        return value.replace(tzinfo=UTC, microsecond=0)
    return value.astimezone(UTC).replace(microsecond=0)


def format_utc_seconds(value: datetime | None) -> str | None:
    normalized = normalize_utc_seconds(value)
    if normalized is None:
        return None
    return normalized.isoformat().replace("+00:00", "Z")


def save_request_hash(combination_id: str, version: int, saved: bool) -> str:
    payload = {
        "combinationId": combination_id,
        "saved": saved,
        "version": version,
    }
    encoded = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def append_save_outbox(
    db: Session,
    owner: str,
    context: DetailContext,
    calculation: dict,
    occurred_at: datetime | None = None,
) -> CombinationOutbox:
    quantities: dict[str, int] = {}
    if isinstance(calculation.get("items"), list):
        for calculation_item in calculation["items"]:
            if not isinstance(calculation_item, dict):
                raise CombinationError(400, "VALIDATION_ERROR")
            product_id = calculation_item.get("productId")
            quantity = calculation_item.get("quantity")
            if (
                not isinstance(product_id, str)
                or not 1 <= len(product_id) <= 64
                or type(quantity) is not int
                or quantity < 1
            ):
                raise CombinationError(400, "VALIDATION_ERROR")
            quantities[product_id] = quantities.get(product_id, 0) + quantity
    else:
        raise CombinationError(400, "VALIDATION_ERROR")
    for item in context.items:
        if item.excluded:
            continue
        if item.productId not in quantities:
            raise CombinationError(400, "VALIDATION_ERROR")
        if item.skuId is not None and len(item.skuId) > 64:
            raise CombinationError(400, "VALIDATION_ERROR")
    items = [
        {
            "productId": item.productId,
            "skuId": item.skuId,
            "quantity": quantities[item.productId],
            "role": item.role,
        }
        for item in context.items
        if not item.excluded
    ]
    if not items:
        raise CombinationError(400, "VALIDATION_ERROR")
    event_occurred_at = (
        utc_now_seconds() if occurred_at is None else normalize_utc_seconds(occurred_at)
    )
    event_id = str(uuid4())
    payload = {
        "eventId": event_id,
        "userId": owner,
        "combinationId": context.combinationId,
        "action": "SAVE",
        "version": context.version,
        "situationKey": context.situationKey,
        "mode": context.mode,
        "servings": context.servings,
        "title": context.title,
        "imageUrl": context.imageUrl,
        "items": items,
        "occurredAt": event_occurred_at.isoformat().replace("+00:00", "Z"),
    }
    row = CombinationOutbox(
        event_id=event_id,
        event_type="CombinationSaveRequested",
        aggregate_type="Combination",
        aggregate_id=context.combinationId,
        aggregate_revision=context.version,
        schema_version="1",
        payload=payload,
        occurred_at=event_occurred_at,
        published_at=None,
        attempt_count=0,
    )
    db.add(row)
    return row


def save_combination(
    db: Session,
    combination_id: str,
    owner: str,
    key: str,
    expected_version: int,
    saved: bool,
) -> dict:
    with user_withdrawal_lock(db, owner):
        ensure_user_not_withdrawn(
            db, owner, error_factory=lambda: CombinationError(401, "UNAUTHORIZED")
        )
        row = db.scalar(
            select(Combination)
            .where(Combination.id == combination_id)
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        if row is None:
            db.rollback()
            raise CombinationError(404, "COMBINATION_NOT_FOUND")
        if row.owner != owner:
            db.rollback()
            raise CombinationError(403, "FORBIDDEN")

        request_hash = save_request_hash(combination_id, expected_version, saved)
        prior = db.get(CombinationSaveCommand, (owner, key))
        if prior is not None:
            if prior.request_hash != request_hash or prior.combination_id != combination_id:
                db.rollback()
                raise CombinationError(422, "COMMAND_PAYLOAD_MISMATCH")
            replay = dict(prior.response)
            db.rollback()
            return replay
        if not saved:
            db.rollback()
            raise CombinationError(400, "VALIDATION_ERROR")
        if row.version != expected_version:
            db.rollback()
            raise CombinationError(409, "VERSION_CONFLICT")

        try:
            context = DetailContext.model_validate(without_rejected_image(db, row.context))
        except ValidationError:
            db.rollback()
            raise CombinationError(400, "VALIDATION_ERROR") from None
        now_sec = utc_now_seconds()
        previous_save_at = normalize_utc_seconds(row.last_save_occurred_at)
        if (
            previous_save_at is not None
            and now_sec < previous_save_at <= now_sec + timedelta(seconds=MAX_SAVE_CLOCK_SKEW_SECONDS)
        ):
            occurred_at = previous_save_at
        else:
            occurred_at = now_sec
        context = context.model_copy(update={"saved": True})
        response = {
            "combinationId": combination_id,
            "saved": True,
            "version": row.version,
        }
        try:
            outbox = append_save_outbox(
                db, owner, context, row.calculation, occurred_at=occurred_at
            )
        except Exception:
            db.rollback()
            raise
        event_id = outbox.event_id
        response["eventId"] = event_id

        row.context = context.model_dump(mode="json")
        row.last_save_occurred_at = occurred_at
        db.add(CombinationSaveCommand(
            owner=owner,
            key=key,
            request_hash=request_hash,
            combination_id=combination_id,
            event_id=event_id,
            response=response,
        ))
        try:
            db.commit()
        except IntegrityError:
            db.rollback()
            prior = db.get(CombinationSaveCommand, (owner, key))
            if prior is not None:
                if prior.request_hash != request_hash or prior.combination_id != combination_id:
                    db.rollback()
                    raise CombinationError(422, "COMMAND_PAYLOAD_MISMATCH")
                replay = dict(prior.response)
                db.rollback()
                return replay
            raise
        return response


def combination_snapshot(
    db: Session,
    combination_id: str,
    owner: str,
) -> CombinationSnapshot:
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,128}", owner):
        raise CombinationError(400, "VALIDATION_ERROR")
    row = owned_combination(db, combination_id, owner, check_withdrawn=False)
    if is_user_withdrawn(db, row.owner):
        raise CombinationError(404, "COMBINATION_NOT_FOUND")
    try:
        context = DetailContext.model_validate(without_rejected_image(db, row.context))
    except ValidationError:
        raise CombinationError(400, "VALIDATION_ERROR") from None

    quantities: dict[str, int] = {}
    if isinstance(row.calculation, dict) and isinstance(row.calculation.get("items"), list):
        for calculation_item in row.calculation["items"]:
            if not isinstance(calculation_item, dict):
                raise CombinationError(400, "VALIDATION_ERROR")
            product_id = calculation_item.get("productId")
            quantity = calculation_item.get("quantity")
            if (
                isinstance(product_id, str)
                and 1 <= len(product_id) <= 64
                and type(quantity) is int
                and quantity >= 1
            ):
                quantities[product_id] = quantities.get(product_id, 0) + quantity
            else:
                raise CombinationError(400, "VALIDATION_ERROR")
    else:
        raise CombinationError(400, "VALIDATION_ERROR")

    warnings = {
        review["productId"]: set(review.get("warnings") or [])
        for review in row.product_reviews
        if isinstance(review, dict) and isinstance(review.get("productId"), str)
    }
    items = []
    allergy_count = 0
    cannot_eat_count = 0
    for item in context.items:
        if item.excluded:
            continue
        if item.productId not in quantities:
            raise CombinationError(400, "VALIDATION_ERROR")
        if item.skuId is not None and len(item.skuId) > 64:
            raise CombinationError(400, "VALIDATION_ERROR")
        item_warnings = warnings.get(item.productId, set())
        items.append(SnapshotItem(
            productId=item.productId,
            skuId=item.skuId,
            quantity=quantities[item.productId],
            role=item.role,
        ))
        if "ALLERGY" in item_warnings:
            allergy_count += 1
        if "CANNOT_EAT" in item_warnings:
            cannot_eat_count += 1

    if not items:
        raise CombinationError(400, "VALIDATION_ERROR")

    return CombinationSnapshot(
        combinationId=row.id,
        title=context.title,
        imageUrl=context.imageUrl,
        version=row.version,
        situationKey=context.situationKey,
        mode=context.mode,
        servings=context.servings,
        items=items,
        allergyWarningCount=allergy_count,
        cannotEatWarningCount=cannot_eat_count,
    )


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
    row_id, row_owner, expected_version = row.id, row.owner, row.version
    with user_withdrawal_lock(db, row_owner):
        ensure_user_not_withdrawn(
            db, row_owner, error_factory=lambda: CombinationError(401, "UNAUTHORIZED")
        )
        latest = db.scalar(
            select(Combination)
            .where(Combination.id == row_id, Combination.owner == row_owner)
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        if latest is None:
            db.rollback()
            raise CombinationError(404, "COMBINATION_NOT_FOUND")
        if latest.owner != row_owner or latest.version != expected_version:
            db.rollback()
            raise CombinationError(409, "VERSION_CONFLICT")
        latest_context = DetailContext.model_validate(latest.context)
        context = context.model_copy(update={"saved": latest_context.saved})
        context = context.model_copy(update={
            "version": latest.version + 1,
            "draftSavedAt": datetime.now(UTC).replace(microsecond=0).isoformat().replace("+00:00", "Z"),
        })
        try:
            response = render(calculation, context, products)
        except Exception:
            db.rollback()
            raise
        context = context.model_copy(update={"sliderLevels": response.sliderLevels})
        # Update only edit columns; last_save_occurred_at lives in its own DB column and is preserved.
        changed = db.execute(
            update(Combination).where(Combination.id == row_id, Combination.owner == row_owner,
                                      Combination.version == expected_version)
            .values(context=context.model_dump(mode="json"), version=context.version,
                    calculation=calculation,
                    product_reviews=[_serialize_product_review(p) for p in products])
            .execution_options(synchronize_session=False)
        )
        if changed.rowcount != 1:
            db.rollback()
            raise CombinationError(409, "VERSION_CONFLICT")
        append_draft_outbox(db, row_owner, context, calculation)
        db.commit()
        return response
