"""Read current product/SKU prices using the Catalog batch and detail contracts."""

import httpx
from pydantic import ValidationError

from app.schemas.combination_detail import CurrentProduct, DetailContext
from app.services.combination_editor import CombinationError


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
            data = body.get("data")
            if not isinstance(data, dict):
                raise TypeError("invalid batch data")
            rows = data.get("items")
            not_found = data.get("notFoundIds")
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
                raw_category = row.get("categoryId")
                category_id = (
                    raw_category.strip()
                    if isinstance(raw_category, str) and raw_category.strip()
                    else None
                )
                found[product_id] = {
                    "name": row["name"],
                    "imageUrl": row["imageUrls"][0] if row["imageUrls"] else None,
                    "price": row["price"],
                    "discountPrice": row["discountPrice"],
                    "saleStatus": status,
                    "soldOut": sold_out,
                    "categoryId": category_id,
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
                raw_review_cat = review.get("categoryId")
                review_category = (
                    raw_review_cat.strip()
                    if isinstance(raw_review_cat, str) and raw_review_cat.strip()
                    else None
                )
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
                data = snapshot
            else:
                data = found[item.productId]
                if item.skuId is not None:
                    try:
                        response = await self.client.get(
                            f"/api/v1/products/{item.productId}",
                            headers={"X-User-Id": owner},
                        )
                        if response.status_code == 404:
                            raw_review_cat = review.get("categoryId")
                            review_category = (
                                raw_review_cat.strip()
                                if isinstance(raw_review_cat, str) and raw_review_cat.strip()
                                else None
                            )
                            data = {
                                "name": review.get("name") or item.productId,
                                "imageUrl": review.get("imageUrl"),
                                "price": (review["price"] if review.get("price") is not None
                                          else review.get("discountPrice") or 0),
                                "discountPrice": review.get("discountPrice") or 0,
                                "saleStatus": "SOLD_OUT",
                                "soldOut": True,
                                "categoryId": data.get("categoryId") or review_category,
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
                            data = {
                                "name": row["name"],
                                "imageUrl": row["imageUrls"][0] if row["imageUrls"] else None,
                                "price": option["price"],
                                "discountPrice": option["price"],
                                "saleStatus": option["saleStatus"],
                                "soldOut": {"ON_SALE": False, "SOLD_OUT": True}.get(
                                    option["saleStatus"]
                                ),
                                "categoryId": data.get("categoryId"),
                            }
                    except (httpx.HTTPError, ValueError, TypeError, KeyError, IndexError, ValidationError):
                        raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
            try:
                name = data["name"]
                products.append(CurrentProduct(
                    productId=item.productId,
                    skuId=item.skuId,
                    name=name.strip() if isinstance(name, str) else name,
                    imageUrl=data["imageUrl"],
                    price=data["price"],
                    discountPrice=data["discountPrice"],
                    saleStatus=data["saleStatus"],
                    soldOut=data["soldOut"],
                    warnings=review["warnings"],
                    allergyChecked=review["allergyChecked"],
                    categoryId=data.get("categoryId"),
                ))
            except (ValidationError, ValueError, TypeError, KeyError):
                raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
        return products
