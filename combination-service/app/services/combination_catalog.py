"""Catalog product boundary. CAT-I02 and the product batch return the same fields."""
import re
from collections import defaultdict
from dataclasses import dataclass, replace
from decimal import Decimal
from typing import Protocol

import httpx


class CatalogError(Exception):
    def __init__(self, code):
        super().__init__(code)
        self.code = code


@dataclass(frozen=True)
class CombinationCandidate:
    product_id: str
    semantic_ids: frozenset[str]
    sale_status: str
    sold_out: bool | None
    selling_price_krw: int | None
    catalog_version: str
    source_revision: str
    category_id: str | None = None
    name: str = ''
    allergen_codes: frozenset[str] | None = None  # None: the response had no allergen field
    contained_codes: frozenset[str] = frozenset()  # of those, without what the factory also handles
    ingredient_names: tuple[str, ...] = ()
    attribute_values: frozenset[str] = frozenset()
    image_url: str | None = None


class CandidateProvider(Protocol):
    async def candidates(self, semantic_id: str, ingredient_name: str) -> tuple[CombinationCandidate, ...]: ...


def _identifier(value):
    if not isinstance(value, str) or not value.strip() or value != value.strip():
        raise CatalogError('CATALOG_RESPONSE_INVALID')
    return value


def _allergen_codes(rows, leave_out=None):
    if rows is None:
        return None
    if not isinstance(rows, list) or any(not isinstance(row, dict) for row in rows):
        raise CatalogError('CATALOG_RESPONSE_INVALID')
    # An unknown relation is treated as a conflict instead of being ignored.
    return frozenset(
        _identifier(row.get('allergenCode')).upper() for row in rows
        if leave_out is None or row.get('relationType') != leave_out
    )


def _first_image(urls):
    return urls[0] if isinstance(urls, list) and urls and isinstance(urls[0], str) else None


def parse_cat_i02_response(http_status, body):
    if isinstance(http_status, bool) or not isinstance(http_status, int):
        raise CatalogError('CATALOG_RESPONSE_INVALID')
    if http_status == 503:
        error = body.get('error') if isinstance(body, dict) else None
        code = 'CATALOG_DATA_NOT_READY' if isinstance(error, dict) and error.get('code') == 'INGREDIENT_DATA_NOT_READY' else 'CATALOG_UNAVAILABLE'
        raise CatalogError(code)
    if http_status != 200:
        raise CatalogError('CATALOG_UNAVAILABLE')
    if (not isinstance(body, dict) or not {'success', 'data', 'error'} <= set(body)
            or body.get('success') is not True or body.get('error') is not None):
        raise CatalogError('CATALOG_RESPONSE_INVALID')
    data = body.get('data')
    if not isinstance(data, dict) or not isinstance(data.get('items'), list):
        raise CatalogError('CATALOG_RESPONSE_INVALID')
    result, seen = [], set()
    for row in data['items']:
        if not isinstance(row, dict):
            raise CatalogError('CATALOG_RESPONSE_INVALID')
        required = {'productId', 'semanticId', 'ingredients', 'saleStatus', 'soldOut', 'discountPrice', 'catalogVersion', 'sourceRevision'}
        if not required <= set(row):
            raise CatalogError('CATALOG_RESPONSE_INVALID')
        product_id = _identifier(row['productId'])
        if product_id in seen:
            raise CatalogError('CATALOG_RESPONSE_INVALID')
        seen.add(product_id)
        semantic_ids = set()
        if row['semanticId'] is not None:
            semantic_ids.add(_identifier(row['semanticId']))
        if not isinstance(row['ingredients'], list):
            raise CatalogError('CATALOG_RESPONSE_INVALID')
        for ingredient in row['ingredients']:
            if not isinstance(ingredient, dict) or 'semanticId' not in ingredient:
                raise CatalogError('CATALOG_RESPONSE_INVALID')
            if ingredient['semanticId'] is not None:
                semantic_ids.add(_identifier(ingredient['semanticId']))
        if row['saleStatus'] not in ('ON_SALE', 'SOLD_OUT', 'UNKNOWN'):
            raise CatalogError('CATALOG_RESPONSE_INVALID')
        sold_out = row['soldOut']
        if sold_out is not None and not isinstance(sold_out, bool):
            raise CatalogError('CATALOG_RESPONSE_INVALID')
        price = row['discountPrice']
        if price is not None:
            if isinstance(price, bool) or not isinstance(price, (int, Decimal)):
                raise CatalogError('CATALOG_RESPONSE_INVALID')
            if isinstance(price, Decimal) and (not price.is_finite() or price != price.to_integral_value()):
                raise CatalogError('CATALOG_RESPONSE_INVALID')
            if price < 0:
                raise CatalogError('CATALOG_RESPONSE_INVALID')
            price = int(price)
        revision = row['sourceRevision']
        if not isinstance(revision, str) or not re.fullmatch(r'[0-9]+', revision):
            raise CatalogError('CATALOG_RESPONSE_INVALID')
        raw_category = row.get('categoryId')
        category_id = _identifier(raw_category) if raw_category is not None else None
        result.append(CombinationCandidate(product_id, frozenset(semantic_ids), row['saleStatus'], sold_out,
            price, _identifier(row['catalogVersion']), revision, category_id=category_id,
            name=row['name'] if isinstance(row.get('name'), str) else '',
            allergen_codes=_allergen_codes(row.get('allergens')),
            contained_codes=_allergen_codes(row.get('allergens'), leave_out='MAY_CONTAIN') or frozenset(),
            ingredient_names=tuple(
                i['name'] for i in row['ingredients'] if isinstance(i.get('name'), str)
            ),
            attribute_values=frozenset(
                a['value'] for a in row.get('attributes') or ()
                if isinstance(a, dict) and isinstance(a.get('value'), str)
            ),
            image_url=_first_image(row.get('imageUrls'))))
    return tuple(result)


def parse_product_batch(response, ids):
    """Rows of POST /internal/v1/products/batch. Every ID is accounted for once: a product Catalog
    no longer has is not a candidate."""
    try:
        body = response.json()
    except ValueError:
        body = None
    rows = parse_cat_i02_response(response.status_code, body)
    missing = body['data'].get('notFoundIds')
    if not isinstance(missing, list) or sorted([row.product_id for row in rows] + missing, key=str) != sorted(ids):
        raise CatalogError('CATALOG_RESPONSE_INVALID')
    return rows


class SampleCandidateProvider:
    """Author-supplied contract fixtures only; an absent fixture is NOT a verified empty result."""
    def __init__(self, responses):
        self.responses = responses

    async def candidates(self, semantic_id, ingredient_name):
        response = self.responses.get(semantic_id)
        if response is None:
            raise CatalogError('CATALOG_DATA_NOT_READY')
        if not isinstance(response, dict) or 'httpStatus' not in response or 'body' not in response:
            raise CatalogError('CATALOG_RESPONSE_INVALID')
        return parse_cat_i02_response(response['httpStatus'], response['body'])


class CatalogCandidateProvider:
    """Current facts of the products linked to an ingredient, for the generation worker.

    The links come from the private data file. Catalog is asked only for those product IDs
    (POST /internal/v1/products/batch), so it needs no ingredient dictionary of its own.
    Errors are codes only: no key, URL or body.
    """
    BATCH_SIZE = 200  # most product IDs in one request

    def __init__(self, client: httpx.AsyncClient, internal_key: str, ingredients):
        """ingredients: {semantic ID: row with name and productIds}."""
        self.client, self.internal_key = client, internal_key
        self.ingredient_names = {key: row.name for key, row in ingredients.items()}
        self.product_ids = {key: list(dict.fromkeys(row.productIds)) for key, row in ingredients.items()}
        self.links = defaultdict(dict)  # {product ID: {semantic ID: ingredient name}}
        for semantic_id, row in ingredients.items():
            for product_id in row.productIds:
                self.links[product_id][semantic_id] = row.name

    async def candidates(self, semantic_id, ingredient_name):
        ids = self.product_ids.get(semantic_id)
        if not ids:  # the job was accepted with another data file
            raise CatalogError('CATALOG_DATA_NOT_READY')
        return tuple(self._linked(row) for row in await self._batch(ids))

    def _linked(self, row):
        """Links decide what the product is bought for. Names from both sides can rule it out."""
        links = self.links[row.product_id]
        return replace(row, semantic_ids=frozenset(links),
            ingredient_names=tuple(dict.fromkeys([*links.values(), *row.ingredient_names])))

    async def _batch(self, ids):
        for last in (False, True):
            try:
                response = await self.client.post(
                    '/internal/v1/products/batch',
                    headers={'X-Internal-Key': self.internal_key}, json={'productIds': ids},
                )
            except httpx.HTTPError:
                if last:
                    raise CatalogError('CATALOG_UNAVAILABLE') from None
                continue
            try:
                return parse_product_batch(response, ids)
            except CatalogError as error:
                if last or error.code != 'CATALOG_UNAVAILABLE' or response.status_code < 500:
                    raise
