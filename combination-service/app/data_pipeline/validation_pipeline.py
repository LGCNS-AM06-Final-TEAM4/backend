"""Read local inputs without rewriting them; retain every nonblank source row."""
import hashlib
import json
from collections import Counter
from decimal import Decimal
from pathlib import Path

from app.data_pipeline.allergen_validation import allergen_codes, evidence_index, validate_allergens
from app.data_pipeline.ingredient_aliases import dictionary_path, load_entries
from app.data_pipeline.product_validation import (
    assess_recommendation,
    duplicate_product_ids,
    id_error,
    valid_id,
    validate_product,
)
from app.data_pipeline.validation_models import Finding, SourceRow, ValidationRun

VERSION = 'catalog-validation-v1.1'


def _object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('Duplicate JSON key')
        result[key] = value
    return result


def _constant(_value):
    raise ValueError('Non-finite JSON constant')


def read_rows(path):
    rows = []
    digest = hashlib.sha256()
    with Path(path).open('rb') as source:
        for number, raw in enumerate(source, 1):
            digest.update(raw)
            try:
                text = raw.decode('utf-8-sig')
            except UnicodeDecodeError:
                rows.append(SourceRow(number, None, 'INVALID_ENCODING'))
                continue
            if not text.strip():
                continue
            try:
                value = json.loads(text, parse_float=Decimal, parse_constant=_constant, object_pairs_hook=_object)
            except ValueError:
                rows.append(SourceRow(number, None, 'INVALID_JSON'))
                continue
            rows.append(SourceRow(number, value if isinstance(value, dict) else None,
                                  None if isinstance(value, dict) else 'INVALID_RECORD'))
    return rows, {'sha256': digest.hexdigest(), 'records': len(rows)}


def read_reference(path):
    raw = Path(path).read_bytes()
    try:
        value = json.loads(raw.decode('utf-8-sig'), parse_constant=_constant, object_pairs_hook=_object)
    except (ValueError, UnicodeDecodeError) as error:
        raise ValueError(f'Invalid reference JSON: {Path(path).name}') from error
    return value, {'sha256': hashlib.sha256(raw).hexdigest()}


def validate_recipes(rows):
    errors = []
    ids = Counter(row.value['recipe_id'] for row in rows if row.value and valid_id(row.value.get('recipe_id')))
    for row in rows:
        recipe_id = row.value.get('recipe_id') if row.value else None
        code = row.error or id_error(recipe_id, 'RECIPE')
        if not code and ids[recipe_id] > 1:
            code = 'DUPLICATE_RECIPE_ID'
        if code:
            errors.append(Finding('recipe', row.line, code, 'recipe_id', recipe_id=recipe_id if isinstance(recipe_id, str) else None))
    return {identifier for identifier, count in ids.items() if count == 1}, errors


def validate_ingredient_links(rows, semantic_ids, recipe_ids, product_ids, loadable_product_ids):
    errors, reviews = [], []
    for row in rows:
        entry = row.value
        recipe_id = entry.get('recipe_id') if entry else None
        identifier = recipe_id if isinstance(recipe_id, str) else None

        def finding(code, field=None, product_id=None, *, line=row.line, recipe_id=identifier):
            return Finding('ingredient_link', line, code, field, product_id, recipe_id)

        if row.error or entry is None:
            errors.append(finding(row.error or 'INVALID_RECORD'))
            continue
        code = id_error(recipe_id, 'RECIPE')
        if code:
            errors.append(finding(code, 'recipe_id'))
        elif recipe_ids is not None and recipe_id not in recipe_ids:
            errors.append(finding('RECIPE_REFERENCE_NOT_FOUND', 'recipe_id'))
        if 'product_id' in entry:
            product_id = entry['product_id']
            if not valid_id(product_id) or product_id not in product_ids:
                errors.append(finding('PRODUCT_REFERENCE_NOT_FOUND', 'product_id'))
            elif product_id not in loadable_product_ids:
                errors.append(finding('PRODUCT_REFERENCE_NOT_LOADABLE', 'product_id', product_id))
        semantic_id = entry.get('semantic_id')
        if semantic_id is None:
            reviews.append(finding('INGREDIENT_UNMAPPED', 'semantic_id'))
        elif not valid_id(semantic_id):
            errors.append(finding('INVALID_SEMANTIC_ID', 'semantic_id'))
        elif semantic_id not in semantic_ids:
            reviews.append(finding('INGREDIENT_MAPPING_UNKNOWN', 'semantic_id'))
    return errors, reviews


def run_validation(products_path, allergen_dictionary_path, evidence_path=None,
                   recipes_path=None, ingredient_links_path=None, ingredient_dictionary_path=None,
                   attribute_dictionary_path=None):
    products, product_source = read_rows(products_path)
    if not products:
        raise ValueError('Empty product input is not allowed')
    dictionary, dictionary_source = read_reference(allergen_dictionary_path)
    codes = allergen_codes(dictionary)
    duplicate_ids = duplicate_product_ids(products)
    product_ids = {row.value['product_id'] for row in products if row.value and valid_id(row.value.get('product_id'))}
    sources = {'products': product_source, 'allergen_dictionary': dictionary_source}
    if attribute_dictionary_path is not None:
        attributes, sources['attribute_dictionary'] = read_reference(attribute_dictionary_path)
        if not isinstance(attributes, list) or not attributes:
            raise ValueError('Attribute dictionary must be a nonempty JSON array')
        ids = set()
        for entry in attributes:
            if (not isinstance(entry, dict) or type(entry.get('id')) is not int
                    or entry['id'] <= 0 or entry['id'] in ids):
                raise ValueError('Attribute dictionary contains an invalid or duplicate ID')
            ids.add(entry['id'])
        sources['attribute_dictionary']['records'] = len(attributes)
    extra_errors, extra_reviews = [], []
    evidence_rows = []
    if evidence_path is not None:
        evidence_rows, sources['allergen_evidence'] = read_rows(evidence_path)
        if not evidence_rows:
            raise ValueError('Provided allergen evidence input is empty')
    evidence, evidence_reviews = evidence_index(evidence_rows, codes, product_ids)
    extra_reviews.extend(evidence_reviews)
    results = []
    for row in products:
        result = validate_product(row, duplicate_ids)
        if row.value is not None and row.error is None:
            validate_allergens(row.value, result, codes, evidence, evidence_path is not None)
            assess_recommendation(result, row.value)
        results.append(result)
    loadable_product_ids = {result.product_id for result in results if result.loadable}
    recipe_ids = None
    if recipes_path is not None:
        recipe_rows, sources['recipes'] = read_rows(recipes_path)
        if not recipe_rows:
            raise ValueError('Provided recipe input is empty')
        recipe_ids, errors = validate_recipes(recipe_rows)
        extra_errors.extend(errors)
    if ingredient_links_path is not None:
        links, sources['ingredient_links'] = read_rows(ingredient_links_path)
        if not links:
            raise ValueError('Provided ingredient link input is empty')
        ingredients, sources['ingredient_dictionary'] = read_reference(ingredient_dictionary_path or dictionary_path())
        semantic_ids = {entry['semantic_id'] for entry in load_entries(ingredients).values()}
        errors, reviews = validate_ingredient_links(links, semantic_ids, recipe_ids, product_ids, loadable_product_ids)
        extra_errors.extend(errors)
        extra_reviews.extend(reviews)
        if recipes_path is None:
            extra_reviews.append(Finding('run', 0, 'RECIPE_REFERENCE_NOT_CHECKED'))
    coverage = {'products': 'CHECKED', 'allergen_codes': 'CHECKED',
        'allergen_evidence': 'CHECKED' if evidence_path is not None else 'NOT_PROVIDED',
        'recipe_ids': 'CHECKED' if recipes_path is not None else 'NOT_PROVIDED',
        'ingredient_mapping': 'CHECKED' if ingredient_links_path is not None else 'NOT_PROVIDED'}
    for check, state in coverage.items():
        if state == 'NOT_PROVIDED':
            extra_reviews.append(Finding('run', 0, 'CHECK_NOT_PROVIDED', check))
    errors = [finding for result in results for finding in result.errors] + extra_errors
    exclusions = [finding for result in results for finding in result.recommendation_exclusions]
    reviews = [finding for result in results for finding in result.review_required] + extra_reviews
    loadable = sum(result.loadable for result in results)
    recommendable = sum(result.recommendable for result in results)
    counts = {'input': len(results), 'loadable': loadable, 'invalid': len(results) - loadable,
        'recommendable': recommendable, 'recommendation_excluded': loadable - recommendable}
    assert counts['input'] == counts['loadable'] + counts['invalid']
    assert counts['loadable'] == counts['recommendable'] + counts['recommendation_excluded']
    summary = {'validator_version': VERSION, 'coverage': coverage, 'sources': sources, 'products': counts,
        'finding_counts': {'errors': len(errors), 'recommendation_exclusions': len(exclusions), 'review_required': len(reviews)},
        'reasons': {name: dict(sorted(Counter(f'{finding.scope}:{finding.code}' for finding in findings).items()))
                    for name, findings in [('errors', errors), ('recommendation_exclusions', exclusions), ('review_required', reviews)]},
        'reconciliation': {'input_equals_loadable_plus_invalid': True,
                          'loadable_equals_recommendable_plus_excluded': True},
        'recommendation_is_allergy_safety_approval': False}
    return ValidationRun(results, extra_errors, extra_reviews, summary)
