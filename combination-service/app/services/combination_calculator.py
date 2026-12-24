"""Deterministic CMB-010 worker calculation. No HTTP, LLM, DB, or inventory mutation."""
from collections import defaultdict
from fractions import Fraction

from app.services.combination_catalog import CandidateProvider, CatalogError
from app.services.combination_models import CalculationInput
from app.services.quantity_policy import CONTAINER, ESTIMATED, one_unit_allowed

SELECTION_POLICY = 'MIN_PURCHASE_COST_THEN_PRODUCT_ID_V1'
UNITS = {'g': ('g', 1), 'kg': ('g', 1000), 'ml': ('ml', 1), 'mL': ('ml', 1),
         'l': ('ml', 1000), 'L': ('ml', 1000), 'ea': ('ea', 1), '개': ('ea', 1)}


def exact_amount(value):
    return str(value.numerator) if value.denominator == 1 else f'{value.numerator}/{value.denominator}'


def _compact(text):
    return ''.join(text.split())


def candidate_exclusions(candidate, semantic_id):
    reasons = []
    if semantic_id not in candidate.semantic_ids:
        reasons.append('SEMANTIC_ID_MISMATCH')
    if ((candidate.sale_status == 'ON_SALE' and candidate.sold_out is True)
            or (candidate.sale_status == 'SOLD_OUT' and candidate.sold_out is False)):
        reasons.append('SALE_STATUS_CONFLICT')
    elif candidate.sale_status == 'SOLD_OUT':
        reasons.append('SOLD_OUT')
    elif candidate.sale_status != 'ON_SALE' or candidate.sold_out is not False:
        reasons.append('SALE_STATUS_UNKNOWN')
    if candidate.selling_price_krw is None:
        reasons.append('PRICE_UNKNOWN')
    elif candidate.selling_price_krw <= 0:
        reasons.append('PRICE_NOT_POSITIVE')
    return reasons


def avoid_exclusions(candidate, request):
    """Confirmed allergies and exclusions. Only declared labels and the product name are checked."""
    reasons = []
    if request.avoid_allergen_codes:
        if candidate.allergen_codes is None:
            reasons.append('ALLERGEN_DATA_MISSING')
        elif candidate.allergen_codes & request.avoid_allergen_codes:
            reasons.append('ALLERGEN_CONFLICT')
    name = _compact(candidate.name)
    if any(_compact(term) in name for term in request.avoid_terms):
        reasons.append('EXCLUDED_TERM')
    return reasons


def required_amount(request, lines):
    """(amount, unit, None) for the target servings, or (None, None, reason)."""
    if request.base_servings is None:
        return None, None, 'BASE_SERVINGS_UNKNOWN'
    if any(line.quantity is None for line in lines):
        return None, None, 'QUANTITY_UNKNOWN'
    if any(line.unit is None for line in lines):
        return None, None, 'UNIT_UNKNOWN'
    if any(line.unit not in UNITS for line in lines):
        return None, None, 'UNIT_UNSUPPORTED'
    dimensions = {UNITS[line.unit][0] for line in lines}
    if len(dimensions) != 1:
        return None, None, 'INGREDIENT_UNIT_MISMATCH'
    amount = sum((Fraction(line.quantity) * UNITS[line.unit][1] for line in lines), Fraction())
    return amount * Fraction(request.headcount) / Fraction(request.base_servings), dimensions.pop(), None


def package_exclusions(package, semantic_id, unit):
    if package is None or not package.verified:
        return ['PACKAGE_SPEC_UNVERIFIED']
    if semantic_id not in package.semantic_ids:
        return ['PACKAGE_SEMANTIC_MISMATCH']
    if package.quantity is None or package.unit is None:
        return ['PACKAGE_QUANTITY_OR_UNIT_UNKNOWN']
    if package.unit not in UNITS:
        return ['PACKAGE_UNIT_UNSUPPORTED']
    return [] if UNITS[package.unit][0] == unit else ['PACKAGE_UNIT_MISMATCH']


def package_count(required, package):
    ratio = required / (Fraction(package.quantity) * UNITS[package.unit][1])
    return (ratio.numerator + ratio.denominator - 1) // ratio.denominator


def merge_same_product(items, package_specs):
    """One product bought for two ingredients is one item: the detail API needs unique IDs."""
    merged = {}
    for item in items:
        first = merged.setdefault(item['productId'], item)
        if first is item:
            continue
        first['recipeLineIds'] += item['recipeLineIds']
        if first['doseVerified'] or item['requiredUnit'] is None:  # keep the least certain label
            first['quantityBasis'] = item['quantityBasis']
        first['doseVerified'] = first['doseVerified'] and item['doseVerified']
        if first['requiredUnit'] is not None and first['requiredUnit'] == item['requiredUnit']:
            required = Fraction(first['requiredQuantity']) + Fraction(item['requiredQuantity'])
            first['requiredQuantity'] = exact_amount(required)
            first['quantity'] = package_count(required, package_specs[item['productId']])
        else:
            first['requiredQuantity'] = first['requiredUnit'] = None
            first['quantity'] = max(first['quantity'], item['quantity'])
        first['amount'] = first['unitPrice'] * first['quantity']
    return sorted(merged.values(), key=lambda value: value['productId'])


async def calculate_combination(request: CalculationInput, provider: CandidateProvider):
    result = {'requestId': request.request_id, 'eventCardId': request.event_card_id,
        'recipeId': request.recipe_id, 'headcount': request.headcount,
        'catalogVersion': request.catalog_version, 'selectionPolicy': SELECTION_POLICY,
        'quantityPolicy': request.quantity_policy,
        'status': 'SUCCEEDED', 'items': [], 'itemCount': 0, 'totalAmount': 0,
        'knownSubtotal': 0, 'pantryExcludedIngredients': [], 'unresolved': [],
        'candidateExclusions': [], 'error': None,
        'allergyAssessment': 'DECLARED_LABELS_ONLY' if request.avoid_allergen_codes else 'NOT_PERFORMED'}
    groups = defaultdict(list)

    def unresolved(lines, semantic_id, code):
        result['unresolved'].append({'lineIds': [line.line_id for line in lines], 'semanticId': semantic_id, 'code': code})

    for line in request.ingredients:
        if line.semantic_id is None:
            unresolved([line], None, 'INGREDIENT_UNMAPPED')
        elif line.pantry_eligible and line.semantic_id in request.pantry_semantic_ids:
            result['pantryExcludedIngredients'].append({'lineId': line.line_id, 'semanticId': line.semantic_id})
        else:
            groups[line.semantic_id].append(line)

    for semantic_id, lines in sorted(groups.items()):
        container = all(CONTAINER in line.tags for line in lines)
        one_unit = all(one_unit_allowed(request.quantity_policy, line.tags) for line in lines)
        required, unit, problem = required_amount(request, lines)
        if problem and not one_unit:
            unresolved(lines, semantic_id, problem)
            continue
        try:
            candidates = await provider.candidates(semantic_id, lines[0].name)
        except CatalogError as error:
            result.update(status='FAILED', items=[], itemCount=0, totalAmount=None, knownSubtotal=0,
                          error={'code': error.code, 'semanticId': semantic_id})
            return result
        if any(candidate.catalog_version != request.catalog_version for candidate in candidates):
            result.update(status='FAILED', items=[], itemCount=0, totalAmount=None, knownSubtotal=0,
                          error={'code': 'CATALOG_VERSION_MISMATCH', 'semanticId': semantic_id})
            return result
        if not candidates:
            unresolved(lines, semantic_id, 'NO_CANDIDATES')
            continue
        # A product without a usable package can only be bought as one unit, never counted.
        calculated, single = [], []
        for candidate in sorted(candidates, key=lambda value: value.product_id):
            reasons = candidate_exclusions(candidate, semantic_id) + avoid_exclusions(candidate, request)
            package = request.package_specs.get(candidate.product_id)
            package_reasons = package_exclusions(package, semantic_id, unit)
            if not reasons:
                single.append((candidate.selling_price_krw, candidate.product_id, candidate, 1))
                if not problem and not container and not package_reasons:
                    packages = package_count(required, package)
                    calculated.append((candidate.selling_price_krw * packages, candidate.product_id, candidate, packages))
            if reasons or package_reasons and not one_unit:
                result['candidateExclusions'].append({'semanticId': semantic_id,
                    'productId': candidate.product_id, 'codes': sorted(reasons + package_reasons)})
        selectable = calculated or (single if one_unit else [])
        if not selectable:
            unresolved(lines, semantic_id, 'NO_SELECTABLE_CANDIDATES')
            continue
        amount, _, candidate, packages = min(selectable, key=lambda value: (value[0], value[1]))
        estimated = any(ESTIMATED in line.tags for line in lines)
        basis = ('ONE_SALES_UNIT_CONTAINER' if container else 'ONE_SALES_UNIT_UNCONVERTED' if not calculated
                 else 'ESTIMATED_WEIGHT' if estimated else 'CALCULATED')
        item_row = {'productId': candidate.product_id, 'semanticId': semantic_id,
            'recipeLineIds': [line.line_id for line in lines],
            'requiredQuantity': exact_amount(required) if calculated else None,
            'requiredUnit': unit if calculated else None, 'quantity': packages,
            'quantityBasis': basis, 'doseVerified': basis == 'CALCULATED',
            'unitPrice': candidate.selling_price_krw,
            'amount': amount, 'catalogVersion': candidate.catalog_version, 'sourceRevision': candidate.source_revision}
        if candidate.category_id is not None:
            item_row['categoryId'] = candidate.category_id
        result['items'].append(item_row)
    result['items'] = merge_same_product(result['items'], request.package_specs)
    result['itemCount'] = len(result['items'])
    result['knownSubtotal'] = sum(item['amount'] for item in result['items'])
    result['status'] = 'PARTIAL' if result['unresolved'] else 'SUCCEEDED'
    result['totalAmount'] = None if result['unresolved'] else result['knownSubtotal']
    return result
