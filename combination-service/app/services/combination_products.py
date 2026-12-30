"""Read current product/SKU prices using the Catalog batch and detail contracts."""

import httpx
from pydantic import ValidationError

from app.schemas.combination_detail import CurrentProduct, DetailContext
from app.services.allergens import normalize_warning_state
from app.services.combination_editor import CombinationError


def _normalize_category_id(raw) -> str | None:
    return raw.strip() if isinstance(raw, str) and raw.strip() else None


def extract_review_warning_state(review: dict) -> tuple[object, object]:
    raw_warnings = review["warnings"]
    raw_allergy_names = review.get("allergyNames")
    if raw_allergy_names is None:
        allergy_names: object = []
    elif (
        isinstance(raw_warnings, list)
        and all(isinstance(code, str) for code in raw_warnings)
        and isinstance(raw_allergy_names, list)
        and all(isinstance(name, str) for name in raw_allergy_names)
    ):
        raw_warnings, allergy_names = normalize_warning_state(raw_warnings, raw_allergy_names)
    else:
        allergy_names = raw_allergy_names
    return raw_warnings, allergy_names


class CatalogProducts:
    def __init__(self, client: httpx.AsyncClient, internal_key: str = ""):
        self.client = client
        self.internal_key = internal_key

    async def current(self, context: DetailContext, owner: str, reviews: list[dict]):
        reviewed = {(row["productId"], row["skuId"]): row for row in reviews}
        unique_ids = list(dict.fromkeys(item.productId for item in context.items))
        try:
            response = await self.client.post(
                "/internal/v1/products/batch",
                headers={"X-Internal-Key": self.internal_key},
                json={"productIds": unique_ids},
            )
            if response.status_code != 200:
                raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
            body = response.json()
            if (
                not isinstance(body, dict)
                or body.get("success") is not True
                or body.get("error") is not None
            ):
                raise ValueError("invalid envelope")
            batch_data = body.get("data")
            if not isinstance(batch_data, dict):
                raise TypeError("invalid batch data")
            rows = batch_data.get("items")
            not_found = batch_data.get("notFoundIds")
            if not isinstance(rows, list) or not isinstance(not_found, list):
                raise TypeError("invalid batch lists")
        except (httpx.HTTPError, ValueError, TypeError, KeyError):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None

        found = {}
        try:
            for row in rows:
                product_id = row["productId"]
                if product_id in found:
                    raise ValueError("duplicate batch product")
                sold_out = row["soldOut"]
                status = row["saleStatus"]
                if sold_out is not None:
                    status = "SOLD_OUT" if sold_out else status
                found[product_id] = {
                    "name": row["name"],
                    "imageUrl": row["imageUrls"][0] if row["imageUrls"] else None,
                    "price": row["price"],
                    "discountPrice": row["discountPrice"],
                    "saleStatus": status,
                    "soldOut": sold_out,
                    "categoryId": _normalize_category_id(row.get("categoryId")),
                }
        except (ValueError, TypeError, KeyError, IndexError, ValidationError):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None

        if any(not isinstance(product_id, str) for product_id in not_found):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
        missing = set(not_found)
        if (set(found) | missing != set(unique_ids) or set(found) & missing
                or len(missing) != len(not_found)):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")

        products = []
        for item in context.items:
            try:
                review = reviewed[(item.productId, item.skuId)]
            except KeyError:
                raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
            if item.productId in missing:
                review_category = _normalize_category_id(review.get("categoryId"))
                snapshot = {
                    "name": review.get("name") or item.productId,
                    "imageUrl": review.get("imageUrl"),
                    "price": review.get("price"),
                    "discountPrice": review.get("discountPrice"),
                    "saleStatus": "SOLD_OUT",
                    "soldOut": True,
                    "categoryId": review_category,
                }
                if snapshot["discountPrice"] is None:
                    snapshot["discountPrice"] = 0
                if snapshot["price"] is None:
                    snapshot["price"] = snapshot["discountPrice"]
                item_data = snapshot
            else:
                batch_item = found[item.productId]
                item_data = batch_item
                if item.skuId is not None:
                    try:
                        response = await self.client.get(
                            f"/api/v1/products/{item.productId}",
                            headers={"X-User-Id": owner},
                        )
                        if response.status_code == 404:
                            review_category = _normalize_category_id(review.get("categoryId"))
                            item_data = {
                                "name": review.get("name") or item.productId,
                                "imageUrl": review.get("imageUrl"),
                                "price": (review["price"] if review.get("price") is not None
                                          else review.get("discountPrice") or 0),
                                "discountPrice": review.get("discountPrice") or 0,
                                "saleStatus": "SOLD_OUT",
                                "soldOut": True,
                                "categoryId": batch_item.get("categoryId") or review_category,
                            }
                        elif response.status_code != 200:
                            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
                        else:
                            detail = response.json()
                            if (
                                not isinstance(detail, dict)
                                or detail.get("success") is not True
                                or detail.get("error") is not None
                            ):
                                raise ValueError("invalid detail envelope")
                            row = detail["data"]
                            matches = [option for option in row["options"]
                                       if option["skuId"] == item.skuId]
                            if len(matches) != 1:
                                raise ValueError("missing or duplicate SKU")
                            option = matches[0]
                            item_data = {
                                "name": row["name"],
                                "imageUrl": row["imageUrls"][0] if row["imageUrls"] else None,
                                "price": option["price"],
                                "discountPrice": option["price"],
                                "saleStatus": option["saleStatus"],
                                "soldOut": {"ON_SALE": False, "SOLD_OUT": True}.get(
                                    option["saleStatus"]
                                ),
                                "categoryId": (
                                    _normalize_category_id(row.get("categoryId"))
                                    or batch_item.get("categoryId")
                                ),
                            }
                    except (httpx.HTTPError, ValueError, TypeError, KeyError, IndexError, ValidationError):
                        raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
            try:
                name = item_data["name"]
                warnings, allergy_names = extract_review_warning_state(review)
                products.append(CurrentProduct(
                    productId=item.productId,
                    skuId=item.skuId,
                    name=name.strip() if isinstance(name, str) else name,
                    imageUrl=item_data["imageUrl"],
                    price=item_data["price"],
                    discountPrice=item_data["discountPrice"],
                    saleStatus=item_data["saleStatus"],
                    soldOut=item_data["soldOut"],
                    warnings=warnings,
                    allergyNames=allergy_names,
                    allergyChecked=review["allergyChecked"],
                    categoryId=item_data.get("categoryId"),
                ))
            except (ValidationError, ValueError, TypeError, KeyError):
                raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
        return products
