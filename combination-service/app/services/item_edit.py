"""CMB-014/016/017: edit a detached snapshot and atomically publish its next version."""

from uuid import uuid4

from app.schemas.combination_detail import DetailContext, ItemAssignment
from app.services.combination_editor import CombinationError, save_edit


def find_item(context, item_id):
    for item in context.items:
        if item.itemId == item_id:
            return item
    raise CombinationError(404, "ITEM_NOT_FOUND")


def change_items(context, target, *, replace=False):
    items = [target if i.itemId == target.itemId else i for i in context.items]
    if target not in items:
        items.append(target)
    old_reason = next(
        (r.reasonMessage for r in context.sideRecommendations if r.itemId == target.itemId),
        None,
    )
    raw_levels = []
    prev_ids: set[str] = set()
    for level in sorted(context.sliderLevels, key=lambda row: row.level):
        original_ids = list(level.includedItemIds)
        ids = list(original_ids)
        if not replace:
            if target.excluded and target.itemId in ids:
                ids.remove(target.itemId)
            if not target.excluded and target.itemId not in ids:
                ids.append(target.itemId)
        reason_message = level.reasonMessage
        composition_changed = frozenset(ids) != frozenset(original_ids)
        if composition_changed or (
            replace
            and (
                (level.level >= 1 and target.itemId in ids and target.itemId not in prev_ids)
                or (old_reason is not None and reason_message == old_reason)
            )
        ):
            reason_message = None
        raw_levels.append(
            level.model_copy(update={"includedItemIds": ids, "reasonMessage": reason_message})
        )
        prev_ids = set(original_ids)

    base_empty = bool(raw_levels) and not raw_levels[0].includedItemIds
    no_active_main = not any(i.role == "MAIN" and not i.excluded for i in items)
    levels = []
    seen_sets: set[frozenset[str]] = set()
    next_level = 1 if (base_empty or no_active_main) else 0
    for level in raw_levels:
        if not level.includedItemIds:
            continue
        key = frozenset(level.includedItemIds)
        if key in seen_sets:
            continue
        seen_sets.add(key)
        levels.append(level.model_copy(update={"level": next_level}))
        next_level += 1

    active = frozenset(i.itemId for i in items if not i.excluded)
    selected_level = next(
        (level.level for level in levels if frozenset(level.includedItemIds) == active),
        context.sliderLevel,
    )
    level_zero_ids = set(levels[0].includedItemIds) if levels and levels[0].level == 0 else set()
    # A manually chosen side must not inherit an AI explanation for a different product.
    reasons = [
        r
        for r in context.sideRecommendations
        if r.itemId != target.itemId
        and r.itemId not in level_zero_ids
        and any(level.level >= 1 and r.itemId in level.includedItemIds for level in levels)
    ]
    return context.model_copy(
        update={
            "items": items,
            "sliderLevel": selected_level,
            "sliderLevels": levels,
            "sideRecommendations": reasons,
            "recommendationGeneration": context.recommendationGeneration if reasons else None,
        }
    )


async def prepare(row, catalog, owner, item_id, change, safety):
    context = DetailContext.model_validate(row.context)
    old = find_item(context, item_id) if item_id is not None else None
    reviews = list(row.product_reviews)
    replacing = old is not None and hasattr(change, "productId")
    if hasattr(change, "productId"):
        if any(i.productId == change.productId for i in context.items):
            raise CombinationError(409, "ALREADY_IN_COMBINATION")
        product = await catalog.lookup(change.productId)
        if product.soldOut or product.saleStatus == "SOLD_OUT":
            raise CombinationError(409, "PRODUCT_SOLD_OUT")
        if old:
            source = await catalog.lookup(old.productId)
            if not source.categoryId or source.categoryId != product.categoryId:
                raise CombinationError(400, "VALIDATION_ERROR")
            reviews = [r for r in reviews if r["productId"] != old.productId]
        elif product.section != change.section:
            raise CombinationError(400, "VALIDATION_ERROR")
        target = ItemAssignment(
            itemId=old.itemId if old else str(uuid4()),
            productId=product.productId,
            skuId=None,
            role=old.role if old else change.section,
            excluded=old.excluded if old else False,
        )
        reviews.append(product.review(safety))
    else:
        target = old.model_copy(update={"excluded": change.excluded})
    context = change_items(context, target, replace=replacing)
    if not any(not i.excluded for i in context.items):
        raise CombinationError(400, "VALIDATION_ERROR")
    products = await catalog.current(context, owner, reviews)
    live = {p.productId: p for p in products}
    if hasattr(change, "productId") and live[target.productId].soldOut:
        raise CombinationError(409, "PRODUCT_SOLD_OUT")
    records = {r["productId"]: r for r in row.calculation["items"]}
    if replacing:
        records[target.productId] = {
            **records.pop(old.productId),
            "productId": target.productId,
            "semanticId": product.semanticId,
            "catalogVersion": product.catalogVersion,
            "sourceRevision": product.sourceRevision,
        }
    elif old is None:
        records[target.productId] = {
            "productId": target.productId,
            "quantity": change.quantity,
            "semanticId": product.semanticId,
            "catalogVersion": product.catalogVersion,
            "sourceRevision": product.sourceRevision,
        }
    lines = []
    for item in context.items:
        line = records[item.productId]
        price = live[item.productId].discountPrice
        if price is None:
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
        lines.append({**line, "unitPrice": price, "amount": price * line["quantity"]})
    total = sum(line["amount"] for line in lines)
    calculation = {
        **row.calculation,
        "items": lines,
        "itemCount": len(lines),
        "totalAmount": total,
        "knownSubtotal": total,
    }
    return context, products, calculation, target.itemId


def commit_items(db, row, prepared):
    context, products, calculation, item_id = prepared
    detail = save_edit(db, row, context, products, calculation)
    included = detail.mainItems + detail.sideItems
    item = next(i for i in included + detail.excludedItems if i.itemId == item_id)
    return {
        "item": item,
        "itemCount": detail.itemCount,
        "totalAmount": detail.totalAmount,
        "remainingWarningCount": sum(bool(i.warnings) for i in included),
        "sliderLevels": detail.sliderLevels,
        "version": detail.version,
        "draftSavedAt": detail.draftSavedAt,
    }
