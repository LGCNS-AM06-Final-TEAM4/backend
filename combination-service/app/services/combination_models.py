"""Internal worker calculation inputs, distinct from the public CMB-010 API."""
import re
from collections.abc import Mapping
from dataclasses import dataclass
from decimal import Decimal
from types import MappingProxyType

from app.services.quantity_policy import DEFAULT_POLICY, POLICIES


class CalculationInputError(ValueError):
    pass


def identifier(value, field):
    if not isinstance(value, str) or not value.strip() or value != value.strip():
        raise CalculationInputError(f'{field} must be a nonblank string without surrounding whitespace')
    return value


def decimal_quantity(value, field):
    if value is None:
        return None
    if isinstance(value, bool) or not isinstance(value, (str, int, Decimal)):
        raise CalculationInputError(f'{field} must be a positive decimal or null')
    if isinstance(value, str) and not re.fullmatch(r'[0-9]+(?:\.[0-9]+)?', value):
        raise CalculationInputError(f'{field} must be a plain decimal string')
    number = Decimal(value)
    if not number.is_finite() or number <= 0:
        raise CalculationInputError(f'{field} must be finite and positive')
    return number


def unit_value(value, field):
    return None if value is None else identifier(value, field)


def identifiers(value, field):
    if not isinstance(value, list):
        raise CalculationInputError(f'{field} must be an array')
    return frozenset(identifier(row, field) for row in value)


def object_fields(value, allowed, required, field):
    if not isinstance(value, dict) or set(value) - set(allowed) or set(required) - set(value):
        raise CalculationInputError(f'{field} has missing, unknown, or invalid fields')


@dataclass(frozen=True)
class RecipeIngredient:
    line_id: str
    name: str
    semantic_id: str | None
    quantity: Decimal | None
    unit: str | None
    pantry_eligible: bool
    tags: frozenset[str] = frozenset()


@dataclass(frozen=True)
class PackageSpec:
    semantic_ids: frozenset[str]
    quantity: Decimal | None
    unit: str | None
    verified: bool


@dataclass(frozen=True)
class CalculationInput:
    request_id: str
    event_card_id: str
    recipe_id: str
    catalog_version: str
    base_servings: Decimal | None
    headcount: int
    ingredients: tuple[RecipeIngredient, ...]
    pantry_semantic_ids: frozenset[str]
    package_specs: Mapping[str, PackageSpec]
    quantity_policy: str = DEFAULT_POLICY
    avoid_allergen_codes: frozenset[str] = frozenset()
    avoid_terms: frozenset[str] = frozenset()
    avoid_name_codes: frozenset[str] = frozenset()  # foods to look for in product names
    avoid_contained_codes: frozenset[str] = frozenset()  # foods to look for in what labels say is inside


def parse_calculation_input(data):
    keys = ('requestId', 'eventCardId', 'catalogVersion', 'headcount', 'recipe', 'pantrySemanticIds', 'packageSpecs')
    object_fields(data, (*keys, 'quantityPolicy', 'avoid'), keys, 'calculation input')
    policy = data.get('quantityPolicy', DEFAULT_POLICY)
    if policy not in POLICIES:
        raise CalculationInputError('quantityPolicy is not supported')
    avoid = data.get('avoid', {'allergenCodes': [], 'terms': []})
    # Jobs accepted before nameCodes existed do not have it. Only 조리모드 has containedCodes.
    object_fields(avoid, ('allergenCodes', 'terms', 'nameCodes', 'containedCodes'),
                  ('allergenCodes', 'terms'), 'avoid')
    headcount = data['headcount']
    if isinstance(headcount, bool) or not isinstance(headcount, int) or not 1 <= headcount <= 20:
        raise CalculationInputError('headcount must be an integer from 1 to 20')
    recipe = data['recipe']
    object_fields(recipe, ('recipeId', 'baseServings', 'ingredients'), ('recipeId', 'baseServings', 'ingredients'), 'recipe')
    if not isinstance(recipe['ingredients'], list) or not recipe['ingredients']:
        raise CalculationInputError('ingredients must be a non-empty array')
    ingredients, line_ids = [], set()
    for row in recipe['ingredients']:
        fields = ('lineId', 'name', 'semanticId', 'quantity', 'unit', 'pantryEligible')
        object_fields(row, (*fields, 'tags'), fields, 'ingredient')
        line_id = identifier(row['lineId'], 'lineId')
        if line_id in line_ids:
            raise CalculationInputError('Duplicate ingredient lineId')
        line_ids.add(line_id)
        if not isinstance(row['pantryEligible'], bool):
            raise CalculationInputError('pantryEligible must be boolean')
        ingredients.append(RecipeIngredient(line_id, identifier(row['name'], 'ingredient name'),
            None if row['semanticId'] is None else identifier(row['semanticId'], 'semanticId'),
            decimal_quantity(row['quantity'], 'ingredient quantity'), unit_value(row['unit'], 'ingredient unit'), row['pantryEligible'],
            identifiers(row.get('tags', []), 'ingredient tags')))
    pantry = identifiers(data['pantrySemanticIds'], 'pantrySemanticIds')
    if not isinstance(data['packageSpecs'], dict):
        raise CalculationInputError('packageSpecs must be an object keyed by string product ID')
    packages = {}
    for product_id, row in data['packageSpecs'].items():
        identifier(product_id, 'package productId')
        fields = ('semanticId', 'quantity', 'unit', 'verified')
        # A product can be linked to more than one ingredient, e.g. mixed-color peppers.
        object_fields(row, (*fields, 'otherSemanticIds'), fields, 'package spec')
        if not isinstance(row['verified'], bool):
            raise CalculationInputError('package verified must be boolean')
        packages[product_id] = PackageSpec(identifiers([row['semanticId']], 'package semanticId')
            | identifiers(row.get('otherSemanticIds', []), 'package otherSemanticIds'),
            decimal_quantity(row['quantity'], 'package quantity'), unit_value(row['unit'], 'package unit'), row['verified'])
    return CalculationInput(identifier(data['requestId'], 'requestId'), identifier(data['eventCardId'], 'eventCardId'),
        identifier(recipe['recipeId'], 'recipeId'), identifier(data['catalogVersion'], 'catalogVersion'),
        decimal_quantity(recipe['baseServings'], 'baseServings'), headcount, tuple(ingredients), pantry, MappingProxyType(packages),
        policy, identifiers(avoid['allergenCodes'], 'avoid allergenCodes'), identifiers(avoid['terms'], 'avoid terms'),
        identifiers(avoid.get('nameCodes', []), 'avoid nameCodes'),
        identifiers(avoid.get('containedCodes', []), 'avoid containedCodes'))
