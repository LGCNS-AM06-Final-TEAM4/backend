"""CAT-I02 boundary. Future HTTP adapters must query ingredient=name, not a new API parameter."""
import re
from dataclasses import dataclass
from decimal import Decimal
from typing import Protocol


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


class CandidateProvider(Protocol):
    async def candidates(self, semantic_id: str, ingredient_name: str) -> tuple[CombinationCandidate, ...]: ...


def _identifier(value):
    if not isinstance(value, str) or not value.strip() or value != value.strip():
        raise CatalogError('CATALOG_RESPONSE_INVALID')
    return value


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
            price, _identifier(row['catalogVersion']), revision, category_id=category_id))
    return tuple(result)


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
