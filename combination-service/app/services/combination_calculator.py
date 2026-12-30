"""Deterministic CMB-010 worker calculation. No HTTP, LLM, DB, or inventory mutation."""
from collections import defaultdict
from fractions import Fraction

from app.services.allergens import compact, labelled_spicy, product_has
from app.services.combination_catalog import CandidateProvider, CatalogError
from app.services.combination_models import CalculationInput
from app.services.quantity_policy import CONTAINER, ESTIMATED, one_unit_allowed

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


def avoid_exclusions(candidate, request):
    """Confirmed allergies and exclusions. Labels, the product name and linked ingredients are checked."""
    reasons = []
    if request.avoid_allergen_codes:
        if candidate.allergen_codes is None:
            reasons.append('ALLERGEN_DATA_MISSING')
        elif candidate.allergen_codes & request.avoid_allergen_codes:
            reasons.append('ALLERGEN_CONFLICT')
    terms = {compact(term) for term in request.avoid_terms}
    # A ready meal does not name all that is in it. What the factory also handles is not in it.
    contained = not getattr(candidate, 'contained_codes', frozenset()).isdisjoint(
        getattr(request, 'avoid_contained_codes', frozenset())
    )
    if contained or product_has(
        candidate.name, candidate.ingredient_names, terms, request.avoid_name_codes,
        getattr(candidate, 'allergen_codes', None),
    ) or labelled_spicy(getattr(candidate, 'attribute_values', ()), request.avoid_name_codes):
        reasons.append('EXCLUDED_TERM')
    return reasons


def required_amounts(request, lines):
    """({unit: known amount for the target servings}, {unit: its lines}, other lines, why or None)."""
    if request.base_servings is None:
        return {}, {}, lines, 'BASE_SERVINGS_UNKNOWN'
    scale = Fraction(request.headcount) / Fraction(request.base_servings)
    amounts, measured, others, problems = defaultdict(Fraction), defaultdict(list), [], set()
    for line in lines:
        if line.quantity is not None and line.unit in UNITS:
            unit, factor = UNITS[line.unit]
            amounts[unit] += Fraction(line.quantity) * factor * scale
            measured[unit].append(line)
            continue
        others.append(line)
        problems.add('QUANTITY_UNKNOWN' if line.quantity is None
                     else 'UNIT_UNKNOWN' if line.unit is None else 'UNIT_UNSUPPORTED')
    order = ('QUANTITY_UNKNOWN', 'UNIT_UNKNOWN', 'UNIT_UNSUPPORTED')
    return dict(amounts), dict(measured), others, next((code for code in order if code in problems), None)


def package_exclusions(package, semantic_id, units):
    if package is None or not package.verified:
        return ['PACKAGE_SPEC_UNVERIFIED']
    if semantic_id not in package.semantic_ids:
        return ['PACKAGE_SEMANTIC_MISMATCH']
    if package.quantity is None or package.unit is None:
        return ['PACKAGE_QUANTITY_OR_UNIT_UNKNOWN']
    if package.unit not in UNITS:
        return ['PACKAGE_UNIT_UNSUPPORTED']
    return [] if UNITS[package.unit][0] in units else ['PACKAGE_UNIT_MISMATCH']


def package_count(required, package):
    ratio = required / (Fraction(package.quantity) * UNITS[package.unit][1])
    return (ratio.numerator + ratio.denominator - 1) // ratio.denominator


def cheapest(rows):
    """(candidate, packages) with the lowest cost, then the lowest product ID."""
    return min(rows, key=lambda value: value[:2])[2:]


def quantity_basis(bases):
    """The least certain description when one product covers several ingredients."""
    bases = set(bases)
    if len(bases) == 1:
        return bases.pop()
    if bases <= {'CALCULATED', 'ESTIMATED_WEIGHT'}:
        return 'ESTIMATED_WEIGHT'
    if bases <= {'ONE_SALES_UNIT_CONTAINER', 'ONE_SALES_UNIT_UNCONVERTED'}:
        return 'ONE_SALES_UNIT_UNCONVERTED'
    return 'KNOWN_AMOUNT_ONLY'


def merge_same_product(items, package_specs):
    """One product bought for several ingredients is one item: the detail API needs unique IDs.

    All known amounts are added before packages are counted, so the order never matters.
    'extraPackage' marks an amount that no package can be compared with; it adds one package.
    """
    groups = defaultdict(list)
    for item in items:
        groups[item['productId']].append(item)
    merged = []
    for product_id, rows in sorted(groups.items()):
        extra = any(row.get('extraPackage') for row in rows)
        item = {**rows[0], 'recipeLineIds': [key for row in rows for key in row['recipeLineIds']]}
        item.pop('extraPackage', None)
        if len(rows) > 1:
            # Every known amount is already in the unit of this product's package.
            known = [row for row in rows if row['requiredUnit'] is not None]
            required = sum((Fraction(row['requiredQuantity']) for row in known), Fraction())
            basis = quantity_basis(row['quantityBasis'] for row in rows)
            item.update(
                requiredQuantity=exact_amount(required) if known else None,
                requiredUnit=known[0]['requiredUnit'] if known else None,
                quantity=package_count(required, package_specs[product_id]) + extra if known else 1,
                quantityBasis=basis, doseVerified=basis == 'CALCULATED',
            )
            item['amount'] = item['unitPrice'] * item['quantity']
        merged.append(item)
    return merged


def conflicting_product(candidates):
    """An ingredient that saw another price or revision of a product than an earlier one did."""
    seen = {}
    for semantic_id, rows in candidates.items():
        for row in rows:
            snapshot = (row.selling_price_krw, row.source_revision, row.sale_status, row.sold_out)
            if seen.setdefault(row.product_id, snapshot) != snapshot:
                return semantic_id
    return None


async def fetch_candidates(request, names, provider):
    """({semantic ID: candidates}, None) from one consistent view of Catalog, or (None, error).

    A product can be linked to several ingredients and change between two requests. Everything is
    then fetched once more; a combination never mixes two prices of one product.
    """
    for _ in range(2):
        candidates = {}
        for semantic_id, name in names.items():
            try:
                rows = await provider.candidates(semantic_id, name)
            except CatalogError as error:
                return None, {'code': error.code, 'semanticId': semantic_id}
            if any(row.catalog_version != request.catalog_version for row in rows):
                return None, {'code': 'CATALOG_VERSION_MISMATCH', 'semanticId': semantic_id}
            candidates[semantic_id] = rows
        conflict = conflicting_product(candidates)
        if conflict is None:
            return candidates, None
    return None, {'code': 'CATALOG_PRODUCT_CHANGED', 'semanticId': conflict}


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

    demands = {}
    for semantic_id, lines in sorted(groups.items()):
        container = all(CONTAINER in line.tags for line in lines)
        one_unit = all(one_unit_allowed(request.quantity_policy, line.tags) for line in lines)
        # A container is one bottle or bag whatever the recipe amount is.
        amounts, measured, others, problem = ({}, {}, lines, None) if container else required_amounts(request, lines)
        if problem and not one_unit:
            unresolved(lines, semantic_id, problem)
        else:
            demands[semantic_id] = lines, container, one_unit, amounts, measured, others

    fetched, error = await fetch_candidates(
        request, {semantic_id: demand[0][0].name for semantic_id, demand in demands.items()}, provider)
    if error:
        result.update(status='FAILED', items=[], itemCount=0, totalAmount=None, knownSubtotal=0, error=error)
        return result

    for semantic_id, (lines, container, one_unit, amounts, measured, others) in demands.items():
        candidates = fetched[semantic_id]
        if not candidates:
            unresolved(lines, semantic_id, 'NO_CANDIDATES')
            continue
        # One unit replaces an amount that cannot be converted, never a missing package size.
        # Grams and pieces are separate needs: the cheapest product is chosen for each unit.
        calculated, selectable, size_missing = defaultdict(list), [], False
        for candidate in sorted(candidates, key=lambda value: value.product_id):
            reasons = candidate_exclusions(candidate, semantic_id) + avoid_exclusions(candidate, request)
            package = request.package_specs.get(candidate.product_id)
            package_reasons = package_exclusions(package, semantic_id, amounts) if amounts else []
            if not reasons and package_reasons in ([], ['PACKAGE_UNIT_MISMATCH']):
                price, key = candidate.selling_price_krw, candidate.product_id
                selectable.append((price, key, candidate, 1))
                if amounts and not package_reasons:
                    unit = UNITS[package.unit][0]
                    packages = package_count(amounts[unit], package)
                    calculated[unit].append((price * packages, key, candidate, packages))
            elif not reasons:
                size_missing = True
            if reasons or package_reasons and (not one_unit or package_reasons != ['PACKAGE_UNIT_MISMATCH']):
                result['candidateExclusions'].append({'semanticId': semantic_id,
                    'productId': candidate.product_id, 'codes': sorted(reasons + package_reasons)})
        uncompared = sorted(amounts.keys() - calculated.keys())
        if not calculated and not (one_unit and selectable):
            unresolved(lines, semantic_id, 'PACKAGE_SIZE_MISSING' if size_missing else 'NO_SELECTABLE_CANDIDATES')
            continue
        if calculated and uncompared and not one_unit:
            unresolved(lines, semantic_id, 'INGREDIENT_UNIT_MISMATCH')
            continue
        choices = [(unit, *cheapest(rows), measured[unit]) for unit, rows in sorted(calculated.items())]
        if uncompared or not calculated:
            # Bought on its own as one sales unit, whatever was chosen for the other units.
            choices.append((None, *cheapest(selectable), [line for key in uncompared for line in measured[key]]))
        # Lines without an amount need no package of their own; they mark one of the products.
        rest = min(choices, key=lambda value: (value[0] is not None, value[1].selling_price_krw, value[1].product_id))
        for choice in choices:
            unit, candidate, packages, own = choice
            left = others if choice is rest else []
            basis = ('ONE_SALES_UNIT_CONTAINER' if container else 'ONE_SALES_UNIT_UNCONVERTED' if unit is None
                     else 'KNOWN_AMOUNT_ONLY' if left
                     else 'ESTIMATED_WEIGHT' if any(ESTIMATED in line.tags for line in own) else 'CALCULATED')
            covered = {line.line_id for line in [*own, *left]}
            item_row = {'productId': candidate.product_id, 'semanticId': semantic_id,
                'recipeLineIds': [line.line_id for line in lines if line.line_id in covered],
                'requiredQuantity': None if unit is None else exact_amount(amounts[unit]),
                'requiredUnit': unit, 'quantity': packages,
                'quantityBasis': basis, 'doseVerified': basis == 'CALCULATED',
                'unitPrice': candidate.selling_price_krw, 'amount': candidate.selling_price_krw * packages,
                'catalogVersion': candidate.catalog_version, 'sourceRevision': candidate.source_revision,
                'extraPackage': unit is None and bool(uncompared)}
            if candidate.category_id is not None:
                item_row['categoryId'] = candidate.category_id
            result['items'].append(item_row)
    result['items'] = merge_same_product(result['items'], request.package_specs)
    result['itemCount'] = len(result['items'])
    result['knownSubtotal'] = sum(item['amount'] for item in result['items'])
    result['status'] = 'PARTIAL' if result['unresolved'] else 'SUCCEEDED'
    result['totalAmount'] = None if result['unresolved'] else result['knownSubtotal']
    return result
