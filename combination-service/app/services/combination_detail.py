"""Assemble an existing complete composition at current prices; never select or rerank it."""

from dataclasses import dataclass
from typing import Any

from pydantic import ValidationError

from app.schemas.combination_detail import (
    CombinationDetail,
    CombinationItem,
    CurrentProduct,
    DetailContext,
    RecommendedSide,
)
from app.services.allergens import normalize_warning_state


class DetailAssemblyError(ValueError):
    def __init__(self, code: str, *, product_id: str | None = None):
        super().__init__(code)
        self.code, self.product_id = code, product_id


@dataclass(frozen=True)
class DetailReviewIssue:
    item_id: str
    product_id: str
    code: str


@dataclass(frozen=True)
class DetailAssembly:
    response: CombinationDetail
    review_issues: tuple[DetailReviewIssue, ...]


def _completed_items(calculation: dict[str, Any]) -> dict[str, dict]:
    if (
        not isinstance(calculation, dict)
        or calculation.get("status") != "SUCCEEDED"
        or calculation.get("error") is not None
        or calculation.get("unresolved") != []
    ):
        raise DetailAssemblyError("CALCULATION_NOT_COMPLETE")
    if (
        not {"items", "itemCount", "totalAmount", "error", "pantryExcludedIngredients"}
        <= calculation.keys()
    ):
        raise DetailAssemblyError("CALCULATION_INVALID")
    rows = calculation.get("items")
    if not isinstance(rows, list) or not rows:
        raise DetailAssemblyError("CALCULATION_EMPTY")
    indexed = {}
    for row in rows:
        if not isinstance(row, dict):
            raise DetailAssemblyError("CALCULATION_INVALID")
        product_id, quantity = row.get("productId"), row.get("quantity")
        price, amount = row.get("unitPrice"), row.get("amount")
        if (
            not isinstance(product_id, str)
            or not product_id.strip()
            or product_id != product_id.strip()
            or product_id in indexed
            or type(quantity) is not int
            or quantity < 1
            or type(price) is not int
            or price < 0
            or type(amount) is not int
            or amount != price * quantity
        ):
            raise DetailAssemblyError("CALCULATION_INVALID")
        indexed[product_id] = row
    if (
        type(calculation.get("itemCount")) is not int
        or calculation["itemCount"] != len(rows)
        or type(calculation.get("totalAmount")) is not int
        or calculation["totalAmount"] != sum(row["amount"] for row in rows)
    ):
        raise DetailAssemblyError("CALCULATION_INVALID")
    return indexed


def assemble_combination_detail(
    calculation: dict[str, Any],
    context: DetailContext,
    current_products: list[CurrentProduct],
) -> DetailAssembly:
    """Caller supplies stable item IDs, verified display roles and latest product/SKU snapshots.

    Raises on unresolved prices/status or incomplete composition. An unknown is never zero.
    Review issues are internal diagnostics, NOT extra fields in the CMB-011 HTTP contract.
    """
    calculated = _completed_items(calculation)
    assignments = context.items
    if (
        len({item.itemId for item in assignments}) != len(assignments)
        or len({item.productId for item in assignments}) != len(assignments)
        or {item.productId for item in assignments} != set(calculated)
    ):
        raise DetailAssemblyError("ITEM_ASSIGNMENT_MISMATCH")
    products = {}
    for product in current_products:
        key = (product.productId, product.skuId)
        if key in products:
            raise DetailAssemblyError("CURRENT_PRODUCT_DUPLICATE", product_id=product.productId)
        products[key] = product

    item_ids = {item.itemId for item in assignments}
    levels = {level.level: level for level in context.sliderLevels}
    if (
        len(levels) != len(context.sliderLevels)
        or context.sliderLevel not in levels
        or any(
            len(level.includedItemIds) != len(set(level.includedItemIds))
            or not set(level.includedItemIds) <= item_ids
            for level in levels.values()
        )
        or set(levels[context.sliderLevel].includedItemIds)
        != {item.itemId for item in assignments if not item.excluded}
    ):
        raise DetailAssemblyError("SLIDER_SNAPSHOT_INVALID")

    main, side, excluded, reviews = [], [], [], []
    for assignment in assignments:
        product_id = assignment.productId
        product = products.get((product_id, assignment.skuId))
        if product is None:
            raise DetailAssemblyError("CURRENT_PRODUCT_MISSING", product_id=product_id)
        if (product.saleStatus == "ON_SALE" and product.soldOut is True) or (
            product.saleStatus == "SOLD_OUT" and product.soldOut is False
        ):
            raise DetailAssemblyError("CURRENT_SALE_STATUS_CONFLICT", product_id=product_id)
        if product.saleStatus == "UNKNOWN" or product.soldOut is None:
            raise DetailAssemblyError("CURRENT_SALE_STATUS_UNKNOWN", product_id=product_id)
        if product.discountPrice is None:
            raise DetailAssemblyError("CURRENT_PRICE_UNKNOWN", product_id=product_id)
        quantity = calculated[product_id]["quantity"]
        warnings, allergy_names = normalize_warning_state(
            product.warnings, product.allergyNames
        )
        item = CombinationItem(
            itemId=assignment.itemId,
            productId=product_id,
            skuId=assignment.skuId,
            name=product.name,
            imageUrl=product.imageUrl,
            price=product.price,
            discountPrice=product.discountPrice,
            quantity=quantity,
            amount=product.discountPrice * quantity,
            soldOut=product.soldOut,
            warnings=warnings,
            allergyNames=allergy_names,
        )
        if not product.allergyChecked:
            reviews.append(DetailReviewIssue(item.itemId, product_id, "ALLERGY_NOT_VERIFIED"))
        target = excluded if assignment.excluded else main if assignment.role == "MAIN" else side
        target.append(item)

    pantry = calculation.get("pantryExcludedIngredients")
    if not isinstance(pantry, list):
        raise DetailAssemblyError("PANTRY_LABEL_MISSING")
    labels, seen_lines = [], set()
    for ingredient in pantry:
        line_id = ingredient.get("lineId") if isinstance(ingredient, dict) else None
        if (
            not isinstance(line_id, str)
            or line_id in seen_lines
            or line_id not in context.pantryLabels
        ):
            raise DetailAssemblyError("PANTRY_LABEL_MISSING")
        seen_lines.add(line_id)
        labels.append(context.pantryLabels[line_id])
    included = main + side
    all_items = {item.itemId: item for item in main + side + excluded}
    side_ids = {item.itemId for item in assignments if item.role == "SIDE"}
    reasons = context.sideRecommendations
    if (reasons or context.recommendationGeneration is not None) and (
        len({row.itemId for row in reasons}) != len(reasons)
        or not {row.itemId for row in reasons} <= side_ids
    ):
        raise DetailAssemblyError("SIDE_RECOMMENDATIONS_INVALID")
    recommendations = []
    for reason in reasons:
        added_at = min((level.level for level in context.sliderLevels
                        if reason.itemId in level.includedItemIds), default=0)
        if added_at < 1:
            raise DetailAssemblyError("SIDE_RECOMMENDATIONS_INVALID")
        recommendations.append(RecommendedSide(
            **reason.model_dump(), addedAtLevel=added_at, item=all_items[reason.itemId],
        ))
    response = CombinationDetail(
        combinationId=context.combinationId,
        title=context.title,
        imageUrl=context.imageUrl,
        saved=context.saved,
        version=context.version,
        draftSavedAt=context.draftSavedAt,
        itemCount=len(included),
        totalAmount=sum(item.amount for item in included if not item.soldOut),
        soldOutCount=sum(item.soldOut for item in included),
        sliderLevel=context.sliderLevel,
        sliderLevels=[level.model_copy(deep=True) for level in context.sliderLevels],
        mainItems=main,
        sideItems=side,
        excludedItems=excluded,
        pantryExcludedIngredients=labels,
        sideRecommendations=recommendations,
        recommendationGeneration=context.recommendationGeneration,
    )
    return DetailAssembly(response, tuple(reviews))


def parse_detail_inputs(context: dict, products: list[dict]):
    """Strict parsing at the adapter boundary, without changing invalid values or IDs."""
    try:
        if not isinstance(products, list):
            raise TypeError("products must be an array")
        return DetailContext.model_validate(context), [
            CurrentProduct.model_validate(row) for row in products
        ]
    except (ValidationError, ValueError, TypeError):
        raise DetailAssemblyError("DETAIL_INPUT_INVALID") from None
