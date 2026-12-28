import asyncio
import json
import subprocess
import sys
import unittest
from copy import deepcopy
from decimal import Decimal
from pathlib import Path

from app.services.combination_calculator import calculate_combination
from app.services.combination_catalog import (
    CatalogError,
    SampleCandidateProvider,
    parse_cat_i02_response,
)
from app.services.combination_models import CalculationInputError, parse_calculation_input

ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / 'tests/fixtures/combination'
RICE = 'SEM-SAMPLE-RICE'


class CombinationCalculatorTests(unittest.TestCase):
    def setUp(self):
        self.fixture = json.loads((FIXTURE / 'sample.json').read_text(encoding='utf-8'))
        self.input = self.fixture['calculationInput']
        self.responses = self.fixture['catalogResponses']

    def calculate(self, provider=None):
        return asyncio.run(calculate_combination(parse_calculation_input(self.input),
            provider or SampleCandidateProvider(self.responses)))

    def rice_items(self):
        return self.responses[RICE]['body']['data']['items']

    def test_representative_card_exact_result_and_source_preservation(self):
        before = deepcopy(self.fixture)
        expected = json.loads((FIXTURE / 'expected.json').read_text(encoding='utf-8'))
        self.assertEqual(self.calculate(), expected)
        self.assertEqual(self.fixture, before)
        self.rice_items().reverse()
        self.assertEqual(self.calculate(), expected)
        self.assertEqual(self.calculate(), self.calculate())

    def test_sample_cli_reproduces_checked_in_example(self):
        process = subprocess.run(
            [sys.executable, '-B', str(ROOT / 'scripts/calculate_combination.py'), '--fixture', str(FIXTURE / 'sample.json')],
            capture_output=True,
            text=True,
            encoding='utf-8',
            check=False,
        )
        self.assertEqual(process.returncode, 0, process.stderr)
        self.assertEqual(json.loads(process.stdout), json.loads((FIXTURE / 'expected.json').read_text(encoding='utf-8')))

    def test_same_semantic_lines_are_summed_before_package_rounding(self):
        self.input['recipe']['ingredients'][0]['quantity'] = '100'
        self.input['recipe']['ingredients'].append({**self.input['recipe']['ingredients'][0], 'lineId': 'rice-second'})
        result = self.calculate()
        rice = next(item for item in result['items'] if item['semanticId'] == RICE)
        self.assertEqual(rice['requiredQuantity'], '300')
        self.assertEqual(rice['productId'], '0001001')
        self.assertEqual(rice['quantity'], 1)
        self.assertEqual(rice['recipeLineIds'], ['rice', 'rice-second'])

    def test_compatible_metric_units_and_exact_fraction_scaling(self):
        self.input['recipe']['ingredients'][0].update(quantity='0.4', unit='kg')
        self.assertEqual(self.calculate()['totalAmount'], 7500)
        self.input['recipe']['baseServings'] = '3'
        self.input['headcount'] = 1
        rice = next(item for item in self.calculate()['items'] if item['semanticId'] == RICE)
        self.assertEqual(rice['requiredQuantity'], '400/3')
        self.assertEqual(rice['quantity'], 1)

    def test_pantry_excludes_only_eligible_lines_and_does_not_query_provider(self):
        class RecordingProvider(SampleCandidateProvider):
            def __init__(self, responses):
                super().__init__(responses)
                self.calls = []

            async def candidates(self, semantic_id, ingredient_name):
                self.calls.append((semantic_id, ingredient_name))
                return await super().candidates(semantic_id, ingredient_name)

        self.input['pantrySemanticIds'].append(RICE)
        provider = RecordingProvider(self.responses)
        result = self.calculate(provider)
        self.assertEqual(len(result['pantryExcludedIngredients']), 1)
        self.assertIn(RICE, [item['semanticId'] for item in result['items']])
        self.assertNotIn('SEM-SAMPLE-SALT', [call[0] for call in provider.calls])

    def test_verified_empty_and_unprepared_catalog_are_different(self):
        self.responses[RICE] = {'httpStatus': 200, 'body': {'success': True, 'data': {'items': []}, 'error': None}}
        empty = self.calculate()
        self.assertEqual(empty['status'], 'PARTIAL')
        self.assertIn('NO_CANDIDATES', [item['code'] for item in empty['unresolved']])
        self.assertIsNone(empty['totalAmount'])
        self.assertEqual(empty['knownSubtotal'], 4500)
        self.responses[RICE] = {'httpStatus': 503, 'body': {'success': False, 'data': None, 'error': {'code': 'INGREDIENT_DATA_NOT_READY'}}}
        missing = self.calculate()
        self.assertEqual(missing['status'], 'FAILED')
        self.assertEqual(missing['error']['code'], 'CATALOG_DATA_NOT_READY')
        self.assertEqual(missing['items'], [])
        del self.responses[RICE]
        self.assertEqual(self.calculate()['error']['code'], 'CATALOG_DATA_NOT_READY')

    def test_unknown_quantities_units_and_mapping_are_not_filled(self):
        self.input['quantityPolicy'] = 'CALCULATED_ONLY'
        scenarios = [({'semanticId': None}, 'INGREDIENT_UNMAPPED'), ({'quantity': None}, 'QUANTITY_UNKNOWN'),
            ({'unit': None}, 'UNIT_UNKNOWN'), ({'unit': '큰술'}, 'UNIT_UNSUPPORTED')]
        original = deepcopy(self.input['recipe']['ingredients'][0])
        for changes, code in scenarios:
            with self.subTest(code=code):
                self.input['recipe']['ingredients'][0] = {**original, **changes}
                result = self.calculate()
                self.assertEqual(result['status'], 'PARTIAL')
                self.assertIn(code, [item['code'] for item in result['unresolved']])
                self.assertIsNone(result['totalAmount'])
        self.input['recipe']['ingredients'][0] = original
        self.input['recipe']['baseServings'] = None
        self.assertIn('BASE_SERVINGS_UNKNOWN', [item['code'] for item in self.calculate()['unresolved']])

    def test_unknown_sale_price_soldout_and_semantic_mismatch_are_excluded(self):
        original = deepcopy(self.rice_items())
        scenarios = [({'saleStatus': 'SOLD_OUT', 'soldOut': True}, 'SOLD_OUT'),
            ({'saleStatus': 'UNKNOWN', 'soldOut': None}, 'SALE_STATUS_UNKNOWN'),
            ({'saleStatus': 'ON_SALE', 'soldOut': None}, 'SALE_STATUS_UNKNOWN'),
            ({'saleStatus': 'ON_SALE', 'soldOut': True}, 'SALE_STATUS_CONFLICT'),
            ({'discountPrice': None}, 'PRICE_UNKNOWN'), ({'discountPrice': 0}, 'PRICE_NOT_POSITIVE'),
            ({'semanticId': 'SEM-OTHER', 'ingredients': []}, 'SEMANTIC_ID_MISMATCH')]
        for changes, code in scenarios:
            with self.subTest(code=code):
                self.responses[RICE]['body']['data']['items'] = [{**item, **changes} for item in original]
                result = self.calculate()
                self.assertIn('NO_SELECTABLE_CANDIDATES', [item['code'] for item in result['unresolved']])
                self.assertTrue(all(code in item['codes'] for item in result['candidateExclusions']))

    def test_unverified_or_incompatible_package_metadata_is_unresolved(self):
        self.input['quantityPolicy'] = 'CALCULATED_ONLY'
        original = deepcopy(self.input['packageSpecs'])
        for changes in [{'verified': False}, {'quantity': None}, {'unit': 'ml'}, {'semanticId': 'SEM-OTHER'}]:
            with self.subTest(changes=changes):
                self.input['packageSpecs'] = {key: {**value, **changes} for key, value in original.items()}
                self.assertEqual(self.calculate()['status'], 'PARTIAL')

    def test_tie_breaks_by_original_string_id_and_catalog_version_is_pinned(self):
        self.input['recipe']['ingredients'][0]['quantity'] = '100'
        self.rice_items()[0]['discountPrice'] = 1000
        rice = next(item for item in self.calculate()['items'] if item['semanticId'] == RICE)
        self.assertEqual(rice['productId'], '0001001')
        self.rice_items()[0]['catalogVersion'] = 'other-version'
        self.assertEqual(self.calculate()['error']['code'], 'CATALOG_VERSION_MISMATCH')

    def test_bad_catalog_ids_duplicates_prices_or_envelopes_fail_closed(self):
        original = deepcopy(self.rice_items())
        for changes in [{'productId': 1001}, {'soldOut': 'false'}, {'discountPrice': True},
                        {'discountPrice': Decimal('NaN')}, {'sourceRevision': 1}]:
            with self.subTest(changes=changes):
                self.responses[RICE]['body']['data']['items'] = [{**original[0], **changes}]
                self.assertEqual(self.calculate()['error']['code'], 'CATALOG_RESPONSE_INVALID')
        self.responses[RICE]['body']['data']['items'] = [original[0], original[0]]
        self.assertEqual(self.calculate()['error']['code'], 'CATALOG_RESPONSE_INVALID')
        for body in [None, {}, {'success': True, 'data': {}, 'error': None}, {'success': True, 'data': {'items': []}}]:
            with self.assertRaises(CatalogError):
                parse_cat_i02_response(200, body)
        with self.assertRaises(CatalogError) as caught:
            parse_cat_i02_response(503, {'error': {'code': 'INTERNAL_ERROR'}})
        self.assertEqual(caught.exception.code, 'CATALOG_UNAVAILABLE')

    def test_invalid_worker_input_is_rejected(self):
        before = deepcopy(self.input)
        for count in [0, 21, True, '3']:
            self.input['headcount'] = count
            with self.assertRaises(CalculationInputError):
                parse_calculation_input(self.input)
        self.input = deepcopy(before)
        for value in ['-1', 'NaN', True, 0, float('inf')]:
            self.input['recipe']['ingredients'][0]['quantity'] = value
            with self.assertRaises(CalculationInputError):
                parse_calculation_input(self.input)
        self.input = deepcopy(before)
        self.input['recipe']['ingredients'].append(deepcopy(self.input['recipe']['ingredients'][0]))
        with self.assertRaises(CalculationInputError):
            parse_calculation_input(self.input)

    def test_incompatible_recipe_dimensions_do_not_produce_partial_quantity(self):
        self.input['quantityPolicy'] = 'CALCULATED_ONLY'
        extra = {**self.input['recipe']['ingredients'][0], 'lineId': 'rice-volume', 'quantity': '1', 'unit': 'ml'}
        self.input['recipe']['ingredients'].append(extra)
        result = self.calculate()
        self.assertIn('INGREDIENT_UNIT_MISMATCH', [item['code'] for item in result['unresolved']])
        self.assertNotIn(RICE, [item['semanticId'] for item in result['items']])

    def test_all_owned_condiments_can_complete_with_zero_purchases(self):
        self.input['recipe']['ingredients'] = [self.input['recipe']['ingredients'][-1]]
        result = self.calculate()
        self.assertEqual(result['status'], 'SUCCEEDED')
        self.assertEqual(result['totalAmount'], 0)
        self.assertEqual(result['items'], [])
        self.assertEqual(len(result['pantryExcludedIngredients']), 1)

    def test_missing_package_metadata_is_unresolved_when_amounts_are_required(self):
        self.input['quantityPolicy'] = 'CALCULATED_ONLY'
        self.input['packageSpecs'] = {}
        result = self.calculate()
        self.assertEqual(result['status'], 'PARTIAL')
        self.assertEqual(result['items'], [])
        self.assertIsNone(result['totalAmount'])
        self.assertTrue(all('PACKAGE_SPEC_UNVERIFIED' in item['codes'] for item in result['candidateExclusions']))

    def test_preserves_optional_category_id_from_catalog_candidates(self):
        for item in self.rice_items():
            item['categoryId'] = 'cat-rice'
        result = self.calculate()
        by_pid = {row['productId']: row for row in result['items']}
        self.assertEqual(by_pid['0001002']['categoryId'], 'cat-rice')
        self.assertNotIn('categoryId', by_pid['0002001'])
