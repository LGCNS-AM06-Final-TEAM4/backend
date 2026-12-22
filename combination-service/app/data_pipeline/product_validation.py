"""Structural loadability and recommendation eligibility are separate decisions."""
from collections import Counter
from decimal import Decimal
from math import isfinite

from app.data_pipeline.product_eligibility import is_candidate
from app.data_pipeline.validation_models import Finding, ProductResult, SourceRow

REQUIRED_FIELDS = ('product_id', 'name', 'department', 'price_krw', 'is_sold_out',
                   'recommendable', 'allergen_codes_contained', 'allergen_codes_may_contain',
                   'allergen_verification_status')


def valid_id(value):
    return isinstance(value, str) and bool(value.strip()) and value == value.strip()


def id_error(value, prefix):
    if not isinstance(value, str) or not value.strip():
        return f'INVALID_{prefix}_ID'
    if value != value.strip():
        return 'ID_HAS_SURROUNDING_WHITESPACE'
    return None


def is_price(value):
    if isinstance(value, bool):
        return False
    if isinstance(value, Decimal):
        return value.is_finite() and value >= 0
    return isinstance(value, (int, float)) and (not isinstance(value, float) or isfinite(value)) and value >= 0


def duplicate_product_ids(rows):
    counts = Counter(row.value['product_id'] for row in rows
                     if row.value is not None and valid_id(row.value.get('product_id')))
    return {identifier for identifier, count in counts.items() if count > 1}


def validate_product(row: SourceRow, duplicate_ids: set[str]) -> ProductResult:
    product = row.value
    identifier = product.get('product_id') if product else None
    result = ProductResult(row.line, identifier if isinstance(identifier, str) else None)

    def error(code, field=None):
        finding = Finding('product', row.line, code, field, result.product_id)
        if finding not in result.errors:
            result.errors.append(finding)

    if row.error or product is None:
        error(row.error or 'INVALID_RECORD')
        return result
    for field in REQUIRED_FIELDS:
        if field not in product:
            error('REQUIRED_FIELD_MISSING', field)
    code = id_error(identifier, 'PRODUCT')
    if code:
        error(code, 'product_id')
    elif identifier in duplicate_ids:
        error('DUPLICATE_PRODUCT_ID', 'product_id')
    for field in ('name', 'department', 'allergen_verification_status'):
        if not isinstance(product.get(field), str) or not product[field].strip():
            error('INVALID_TEXT_FIELD', field)
    if not is_price(product.get('price_krw')):
        error('INVALID_PRICE', 'price_krw')
    if product.get('list_price_krw') is not None and not is_price(product['list_price_krw']):
        error('INVALID_PRICE', 'list_price_krw')
    for field in ('is_sold_out', 'soldOut', 'recommendable', 'project_candidate_eligible'):
        if product.get(field) is not None and not isinstance(product[field], bool):
            error('INVALID_BOOLEAN', field)
    flags = [product[field] for field in ('is_sold_out', 'soldOut')
             if isinstance(product.get(field), bool)]
    if True in flags and False in flags:
        error('SALE_STATUS_CONFLICT', 'is_sold_out/soldOut')
    # The source contract requires is_sold_out. API aliases may diagnose a
    # conflict, but must not turn an unknown source state into a known state.
    if product.get('is_sold_out') is True:
        result.sale_status = 'SOLD_OUT'
    elif product.get('is_sold_out') is False:
        result.sale_status = 'AVAILABLE'
    return result


def assess_recommendation(result, product):
    result.loadable = not result.errors
    if not result.loadable:
        return
    reasons = []
    if result.sale_status == 'UNKNOWN':
        reasons.append('SALE_STATUS_UNKNOWN')
    elif result.sale_status == 'SOLD_OUT':
        reasons.append('SOLD_OUT')
    if product['price_krw'] == 0:
        reasons.append('NON_POSITIVE_PRICE')
    # Do not call the older candidate policy until structure and sale status
    # have been checked. Unknown sale status never reaches recommendation.
    if result.sale_status == 'AVAILABLE' and not is_candidate(product):
        reasons.append('NOT_RECOMMENDATION_CANDIDATE')
    result.recommendation_exclusions = [Finding('product', result.source_line, code,
        product_id=result.product_id) for code in reasons]
    result.recommendable = not reasons
