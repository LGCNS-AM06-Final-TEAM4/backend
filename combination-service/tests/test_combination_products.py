import httpx
import pytest

from app.services.combination_editor import CombinationError
from app.services.combination_products import CatalogProducts


def product_payload(item):
    return {"success": True, "error": None, "data": {
        "productId": item.productId, "name": item.name, "imageUrls": [],
        "price": item.price, "discountPrice": item.discountPrice,
        "saleStatus": item.saleStatus, "soldOut": item.soldOut,
        "options": [{"skuId": "sku-001", "price": 321, "saleStatus": "ON_SALE"}],
    }}


def batch_payload(items, not_found=None):
    return {"success": True, "error": None, "data": {
        "items": [{
            "productId": item.productId,
            "name": item.name,
            "imageUrls": [],
            "price": item.price,
            "discountPrice": item.discountPrice,
            "saleStatus": item.saleStatus,
            "soldOut": item.soldOut,
        } for item in items],
        "notFoundIds": not_found or [],
    }}


@pytest.mark.asyncio
async def test_catalog_contract_preserves_ids_and_sku_prices(completed):
    _, context, products = completed
    context = context.model_copy(update={"items": [
        item.model_copy(update={"skuId": "sku-001"}) for item in context.items
    ]})
    reviews = [{"productId": item.productId, "skuId": "sku-001", "warnings": ["ALLERGY"],
                "allergyChecked": False} for item in products]

    def respond(request):
        if request.method == "POST":
            assert request.url.path == "/internal/v1/products/batch"
            assert request.headers["X-Internal-Key"] == "test-key"
            return httpx.Response(200, json=batch_payload(products))
        assert request.headers["X-User-Id"] == "user-1"
        item = next(item for item in products if request.url.path.endswith(item.productId))
        return httpx.Response(200, json=product_payload(item))

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 base_url="http://catalog") as client:
        result = await CatalogProducts(client, "test-key").current(context, "user-1", reviews)
    assert result[0].productId == "0001002"
    assert result[0].skuId == "sku-001" and result[0].discountPrice == 321
    assert result[0].warnings == ["ALLERGY"] and not result[0].allergyChecked


@pytest.mark.asyncio
@pytest.mark.parametrize("case", ["wrong-id", "malformed", "timeout", "bad-sku", "invalid-not-found"])
async def test_catalog_failures_never_fall_back_to_generation_price(completed, case):
    _, context, products = completed
    reviews = [p.model_dump() for p in products]

    def respond(request):
        if case == "timeout":
            raise httpx.ReadTimeout("timeout")
        if request.method == "POST":
            payload = batch_payload([products[0]])
            if case == "wrong-id":
                payload["data"]["items"][0]["productId"] = "wrong"
            if case == "malformed":
                payload = {"success": True}
            if case == "invalid-not-found":
                payload["data"]["notFoundIds"] = [{}]
            return httpx.Response(200, json=payload)
        payload = product_payload(products[0])
        if case == "wrong-id":
            payload["data"]["productId"] = "wrong"
        if case == "malformed":
            payload = {"success": True}
        return httpx.Response(200, json=payload)

    if case == "bad-sku":
        context = context.model_copy(update={"items": [
            item.model_copy(update={"skuId": "missing"}) for item in context.items
        ]})
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 base_url="http://catalog") as client:
        with pytest.raises(CombinationError, match="CURRENT_PRODUCT_UNAVAILABLE"):
            await CatalogProducts(client, "test-key").current(context, "user-1", reviews)


@pytest.mark.asyncio
@pytest.mark.parametrize("batch_body", [None, [], {}])
async def test_catalog_batch_non_object_uses_unavailable(completed, batch_body):
    _, context, _ = completed
    reviews = []

    def respond(request):
        return httpx.Response(200, json=batch_body)

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 base_url="http://catalog") as client:
        with pytest.raises(CombinationError, match="CURRENT_PRODUCT_UNAVAILABLE"):
            await CatalogProducts(client, "test-key").current(context, "user-1", reviews)


@pytest.mark.asyncio
@pytest.mark.parametrize("detail_body", [None, [], {}])
async def test_catalog_detail_non_object_uses_unavailable(completed, detail_body):
    _, context, products = completed
    context = context.model_copy(update={"items": [
        item.model_copy(update={"skuId": "sku-001"}) for item in context.items
    ]})
    reviews = [{"productId": item.productId, "skuId": "sku-001",
                "warnings": [], "allergyChecked": True} for item in products]

    def respond(request):
        if request.method == "POST":
            return httpx.Response(200, json=batch_payload(products))
        return httpx.Response(200, json=detail_body)

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 base_url="http://catalog") as client:
        with pytest.raises(CombinationError, match="CURRENT_PRODUCT_UNAVAILABLE"):
            await CatalogProducts(client, "test-key").current(context, "user-1", reviews)


@pytest.mark.asyncio
@pytest.mark.parametrize("sku_id", [None, "sku-001"])
@pytest.mark.parametrize("name", ["  가상 상품  ", "   ", None, 123])
async def test_catalog_display_names_are_normalized_or_rejected(completed, sku_id, name):
    _, context, products = completed
    context = context.model_copy(update={"items": [
        item.model_copy(update={"skuId": sku_id}) for item in context.items
    ]})
    reviews = [{"productId": p.productId, "skuId": sku_id,
                "warnings": [], "allergyChecked": True} for p in products]

    def respond(request):
        if request.method == "POST":
            body = batch_payload(products)
            for row in body["data"]["items"]:
                row["name"] = name
        else:
            body = product_payload(products[0])
            body["data"]["name"] = name
        return httpx.Response(200, json=body)

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 base_url="http://catalog") as client:
        if name == "  가상 상품  ":
            result = await CatalogProducts(client).current(context, "user-1", reviews)
            assert all(p.name == "가상 상품" for p in result)
        else:
            with pytest.raises(CombinationError, match="CURRENT_PRODUCT_UNAVAILABLE"):
                await CatalogProducts(client).current(context, "user-1", reviews)


@pytest.mark.asyncio
async def test_deleted_product_does_not_block_the_whole_combination(completed):
    _, context, products = completed
    deleted_id = context.items[-1].productId
    reviews = [dict(p.model_dump(), name=p.name) for p in products]

    def respond(request):
        assert request.method == "POST"
        return httpx.Response(200, json=batch_payload(
            [p for p in products if p.productId != deleted_id],
            not_found=[deleted_id],
        ))

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 base_url="http://catalog") as client:
        result = await CatalogProducts(client, "test-key").current(context, "user-1", reviews)
    deleted = next(p for p in result if p.productId == deleted_id)
    assert deleted.soldOut is True
    assert deleted.saleStatus == "SOLD_OUT"


@pytest.mark.asyncio
async def test_sku_detail_404_on_first_item_preserves_review_category(completed):
    _, context, products = completed
    context = context.model_copy(update={"items": [
        item.model_copy(update={"skuId": "sku-001"}) for item in context.items
    ]})
    first_id = context.items[0].productId
    reviews = [
        {
            **p.model_dump(),
            "skuId": "sku-001",
            "categoryId": " cat-first " if p.productId == first_id else "cat-other",
        }
        for p in products
    ]

    def respond(request):
        if request.method == "POST":
            body = batch_payload(products)
            for row in body["data"]["items"]:
                row["categoryId"] = None if row["productId"] == first_id else "cat-other"
            return httpx.Response(200, json=body)
        if request.url.path.endswith(f"/{first_id}"):
            return httpx.Response(404, json={"success": False, "error": {"code": "PRODUCT_NOT_FOUND"}})
        item = next(p for p in products if request.url.path.endswith(f"/{p.productId}"))
        return httpx.Response(200, json=product_payload(item))

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 base_url="http://catalog") as client:
        result = await CatalogProducts(client, "test-key").current(context, "user-1", reviews)

    assert result[0].productId == first_id
    assert result[0].soldOut is True
    assert result[0].saleStatus == "SOLD_OUT"
    assert result[0].categoryId == "cat-first"
    assert result[1].categoryId == "cat-other"


@pytest.mark.asyncio
async def test_sku_detail_404_preserves_batch_category_when_review_category_is_none(completed):
    _, context, products = completed
    context = context.model_copy(update={"items": [
        item.model_copy(update={"skuId": "sku-001"}) for item in context.items
    ]})
    first_id = context.items[0].productId
    reviews = [
        {
            **p.model_dump(),
            "skuId": "sku-001",
            "categoryId": None if p.productId == first_id else "cat-other",
        }
        for p in products
    ]

    def respond(request):
        if request.method == "POST":
            body = batch_payload(products)
            for row in body["data"]["items"]:
                row["categoryId"] = "cat-batch" if row["productId"] == first_id else "cat-other"
            return httpx.Response(200, json=body)
        if request.url.path.endswith(f"/{first_id}"):
            return httpx.Response(404, json={"success": False, "error": {"code": "PRODUCT_NOT_FOUND"}})
        item = next(p for p in products if request.url.path.endswith(f"/{p.productId}"))
        return httpx.Response(200, json=product_payload(item))

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 base_url="http://catalog") as client:
        result = await CatalogProducts(client, "test-key").current(context, "user-1", reviews)

    assert result[0].productId == first_id
    assert result[0].soldOut is True
    assert result[0].saleStatus == "SOLD_OUT"
    assert result[0].categoryId == "cat-batch"
    assert result[1].categoryId == "cat-other"


@pytest.mark.asyncio
@pytest.mark.parametrize("second_review_category", ["cat-B", None])
async def test_sku_detail_404_second_item_does_not_inherit_first_item_category(
    completed, second_review_category
):
    _, context, products = completed
    context = context.model_copy(update={"items": [
        item.model_copy(update={"skuId": "sku-001"}) for item in context.items
    ]})
    first_id = context.items[0].productId
    second_id = context.items[1].productId
    reviews = [
        {
            **p.model_dump(),
            "skuId": "sku-001",
            "categoryId": (
                "cat-A"
                if p.productId == first_id
                else (second_review_category if p.productId == second_id else "cat-C")
            ),
        }
        for p in products
    ]

    def respond(request):
        if request.method == "POST":
            body = batch_payload(products)
            for row in body["data"]["items"]:
                if row["productId"] == first_id:
                    row["categoryId"] = "cat-A"
                elif row["productId"] == second_id:
                    row["categoryId"] = None
                else:
                    row["categoryId"] = "cat-C"
            return httpx.Response(200, json=body)
        if request.url.path.endswith(f"/{second_id}"):
            return httpx.Response(404, json={"success": False, "error": {"code": "PRODUCT_NOT_FOUND"}})
        item = next(p for p in products if request.url.path.endswith(f"/{p.productId}"))
        payload = product_payload(item)
        if item.productId == first_id:
            payload["data"]["categoryId"] = "cat-A"
        return httpx.Response(200, json=payload)

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 base_url="http://catalog") as client:
        result = await CatalogProducts(client, "test-key").current(context, "user-1", reviews)

    assert result[0].productId == first_id
    assert result[0].categoryId == "cat-A"
    assert result[1].productId == second_id
    assert result[1].soldOut is True
    assert result[1].saleStatus == "SOLD_OUT"
    assert result[1].categoryId == second_review_category


@pytest.mark.asyncio
async def test_catalog_current_preserves_and_normalizes_allergy_names_and_legacy_reviews(completed):
    _, context, products = completed
    reviews = [
        {
            "productId": products[0].productId,
            "skuId": None,
            "warnings": ["ALLERGY", "CANNOT_EAT", "ALLERGY"],
            "allergyNames": ["땅콩", "우유", "땅콩"],
            "allergyChecked": False,
        },
        # Legacy JSONB review without allergyNames key
        {
            "productId": products[1].productId,
            "skuId": None,
            "warnings": ["ALLERGY"],
            "allergyChecked": False,
        },
        # Explicit None allergyNames and non-allergy warning
        {
            "productId": products[2].productId,
            "skuId": None,
            "warnings": ["CANNOT_EAT"],
            "allergyNames": None,
            "allergyChecked": True,
        },
    ]

    def respond(request):
        return httpx.Response(200, json=batch_payload(products))

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(respond), base_url="http://catalog"
    ) as client:
        result = await CatalogProducts(client, "test-key").current(context, "user-1", reviews)

    assert result[0].warnings == ["ALLERGY", "CANNOT_EAT"]
    assert result[0].allergyNames == ["땅콩", "우유"]
    assert result[1].warnings == ["ALLERGY"]
    assert result[1].allergyNames == []
    assert result[2].warnings == ["CANNOT_EAT"]
    assert result[2].allergyNames == []


@pytest.mark.asyncio
@pytest.mark.parametrize("bad_names", ["땅콩", [123], ["  "]])
async def test_catalog_current_rejects_malformed_allergy_names(completed, bad_names):
    _, context, products = completed
    reviews = [
        {
            "productId": p.productId,
            "skuId": None,
            "warnings": ["ALLERGY"],
            "allergyNames": bad_names,
            "allergyChecked": False,
        }
        for p in products
    ]

    def respond(request):
        return httpx.Response(200, json=batch_payload(products))

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(respond), base_url="http://catalog"
    ) as client:
        with pytest.raises(CombinationError, match="CURRENT_PRODUCT_UNAVAILABLE"):
            await CatalogProducts(client, "test-key").current(context, "user-1", reviews)
