"""Deterministic CMB-010 worker calculation. No HTTP, LLM, DB, or inventory mutation."""
from collections import defaultdict
from fractions import Fraction

from app.services.combination_catalog import CandidateProvider, CatalogError
from app.services.combination_models import CalculationInput

SELECTION_POLICY = 'MIN_PURCHASE_COST_THEN_PRODUCT_ID_V1'
UNITS = {'g': ('g', 1), 'kg': ('g', 1000), 'ml': ('ml', 1), 'mL': ('ml', 1),
         'l': ('ml', 1000), 'L': ('ml', 1000), 'ea': ('ea', 1), '개': ('ea', 1)}


def exact_amount(value):
    return str(value.numerator) if value.denominator == 1 else f'{value.numerator}/{value.denominator}'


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


async def calculate_combination(request: CalculationInput, provider: CandidateProvider):
    result = {'requestId': request.request_id, 'eventCardId': request.event_card_id,
        'recipeId': request.recipe_id, 'headcount': request.headcount,
        'catalogVersion': request.catalog_version, 'selectionPolicy': SELECTION_POLICY,
        'status': 'SUCCEEDED', 'items': [], 'itemCount': 0, 'totalAmount': 0,
        'knownSubtotal': 0, 'pantryExcludedIngredients': [], 'unresolved': [],
        'candidateExclusions': [], 'error': None, 'allergyAssessment': 'NOT_PERFORMED'}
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
        if request.base_servings is None:
            unresolved(lines, semantic_id, 'BASE_SERVINGS_UNKNOWN')
            continue
        if any(line.quantity is None for line in lines):
            unresolved(lines, semantic_id, 'QUANTITY_UNKNOWN')
            continue
        if any(line.unit is None for line in lines):
            unresolved(lines, semantic_id, 'UNIT_UNKNOWN')
            continue
        if any(line.unit not in UNITS for line in lines):
            unresolved(lines, semantic_id, 'UNIT_UNSUPPORTED')
            continue
        dimensions = {UNITS[line.unit][0] for line in lines}
        if len(dimensions) != 1:
            unresolved(lines, semantic_id, 'INGREDIENT_UNIT_MISMATCH')
            continue
        unit = next(iter(dimensions))
        required = sum((Fraction(line.quantity) * UNITS[line.unit][1] for line in lines), Fraction())
        required *= Fraction(request.headcount) / Fraction(request.base_servings)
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
        selectable = []
        for candidate in sorted(candidates, key=lambda value: value.product_id):
            reasons = candidate_exclusions(candidate, semantic_id)
            package = request.package_specs.get(candidate.product_id)
            if package is None or not package.verified:
                reasons.append('PACKAGE_SPEC_UNVERIFIED')
            elif package.semantic_id != semantic_id:
                reasons.append('PACKAGE_SEMANTIC_MISMATCH')
            elif package.quantity is None or package.unit is None:
                reasons.append('PACKAGE_QUANTITY_OR_UNIT_UNKNOWN')
            elif package.unit not in UNITS:
                reasons.append('PACKAGE_UNIT_UNSUPPORTED')
            elif UNITS[package.unit][0] != unit:
                reasons.append('PACKAGE_UNIT_MISMATCH')
            if reasons:
                result['candidateExclusions'].append({'semanticId': semantic_id,
                    'productId': candidate.product_id, 'codes': sorted(reasons)})
                continue
            package_amount = Fraction(package.quantity) * UNITS[package.unit][1]
            ratio = required / package_amount
            packages = (ratio.numerator + ratio.denominator - 1) // ratio.denominator
            selectable.append((candidate.selling_price_krw * packages, candidate.product_id, candidate, packages))
        if not selectable:
            unresolved(lines, semantic_id, 'NO_SELECTABLE_CANDIDATES')
            continue
        amount, _, candidate, packages = min(selectable, key=lambda value: (value[0], value[1]))
        item_row = {'productId': candidate.product_id, 'semanticId': semantic_id,
            'recipeLineIds': [line.line_id for line in lines], 'requiredQuantity': exact_amount(required),
            'requiredUnit': unit, 'quantity': packages, 'unitPrice': candidate.selling_price_krw,
            'amount': amount, 'catalogVersion': candidate.catalog_version, 'sourceRevision': candidate.source_revision}
        if candidate.category_id is not None:
            item_row['categoryId'] = candidate.category_id
        result['items'].append(item_row)
    result['items'].sort(key=lambda value: value['productId'])
    result['itemCount'] = len(result['items'])
    result['knownSubtotal'] = sum(item['amount'] for item in result['items'])
    result['status'] = 'PARTIAL' if result['unresolved'] else 'SUCCEEDED'
    result['totalAmount'] = None if result['unresolved'] else result['knownSubtotal']
    return result
