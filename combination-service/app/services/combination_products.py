"""Read current product/SKU prices using the existing Catalog product-detail contract."""

from urllib.parse import quote

import httpx
from pydantic import ValidationError

from app.schemas.combination_detail import CurrentProduct, DetailContext
from app.services.combination_editor import CombinationError


class CatalogProducts:
    def __init__(self, client: httpx.AsyncClient):
        self.client = client

    async def current(self, context: DetailContext, owner: str, reviews: list[dict]):
        reviewed = {(row["productId"], row["skuId"]): row for row in reviews}
        products = []
        for item in context.items:
            try:
                response = await self.client.get(
                    f"/api/v1/products/{quote(item.productId, safe='')}",
                    headers={"X-User-Id": owner},
                )
                if response.status_code != 200:
                    raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
                body = response.json()
                if body["success"] is not True or body["error"] is not None:
                    raise ValueError("invalid envelope")
                data = body["data"]
                if data["productId"] != item.productId:
                    raise ValueError("wrong product")
                status, sold_out = data["saleStatus"], data["soldOut"]
                price, discount = data["price"], data["discountPrice"]
                if item.skuId is not None:
                    matches = [option for option in data["options"]
                               if option["skuId"] == item.skuId]
                    if len(matches) != 1:
                        raise ValueError("missing or duplicate SKU")
                    option = matches[0]
                    # Option.price is the SKU's selling price in ProductQueryService.
                    price = discount = option["price"]
                    status = option["saleStatus"]
                    sold_out = {"ON_SALE": False, "SOLD_OUT": True}.get(status)
                review = reviewed[(item.productId, item.skuId)]
                products.append(CurrentProduct(
                    productId=item.productId, skuId=item.skuId, name=data["name"],
                    imageUrl=data["imageUrls"][0] if data["imageUrls"] else None,
                    price=price, discountPrice=discount, saleStatus=status, soldOut=sold_out,
                    warnings=review["warnings"], allergyChecked=review["allergyChecked"],
                ))
            except (httpx.HTTPError, ValueError, TypeError, KeyError, IndexError, ValidationError):
                raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
        return products
