from copy import deepcopy
from decimal import Decimal
import unittest

from app.data_pipeline.product_validation import assess_recommendation, duplicate_product_ids, validate_product
from app.data_pipeline.validation_models import SourceRow


def product(**overrides):
    return {'product_id': 'TEST-001', 'name': '가상 검증 상품', 'department': 'TEST',
            'price_krw': 1000, 'is_sold_out': False, 'recommendable': True,
            'allergen_codes_contained': [], 'allergen_codes_may_contain': [],
            'allergen_verification_status': 'UNVERIFIED', **overrides}


class ProductValidationTests(unittest.TestCase):
    def assess(self, value, duplicates=None):
        result = validate_product(SourceRow(1, value), duplicates or set())
        assess_recommendation(result, value)
        return result

    def test_normal_preserves_source_and_leading_zero(self):
        value = product(product_id='000123')
        before = deepcopy(value)
        result = self.assess(value)
        self.assertTrue(result.loadable)
        self.assertTrue(result.recommendable)
        self.assertEqual(result.product_id, '000123')
        self.assertEqual(value, before)

    def test_sale_state_does_not_determine_loadability(self):
        for sale, expected, code in [(False, True, None), (True, False, 'SOLD_OUT'), (None, False, 'SALE_STATUS_UNKNOWN')]:
            with self.subTest(sale=sale):
                result = self.assess(product(is_sold_out=sale))
                self.assertTrue(result.loadable)
                self.assertEqual(result.recommendable, expected)
                if code:
                    self.assertIn(code, [item.code for item in result.recommendation_exclusions])

    def test_invalid_ids_prices_and_boolean_types(self):
        cases = [product(product_id=value) for value in [None, '', ' ', ' TEST-001', 'TEST-001 ', 123]]
        cases += [product(price_krw=value) for value in [None, True, '1000', -1, float('inf'), Decimal('NaN')]]
        cases += [product(**{field: 'false'}) for field in ['recommendable', 'is_sold_out', 'soldOut', 'project_candidate_eligible']]
        for value in cases:
            with self.subTest(value=value):
                result = self.assess(value)
                self.assertFalse(result.loadable)
                self.assertFalse(result.recommendable)
                self.assertTrue(result.errors)
        missing = product()
        del missing['price_krw']
        self.assertFalse(self.assess(missing).loadable)

    def test_duplicate_groups_are_all_invalid(self):
        rows = [SourceRow(1, product()), SourceRow(3, product())]
        duplicates = duplicate_product_ids(rows)
        for row in rows:
            result = validate_product(row, duplicates)
            self.assertIn('DUPLICATE_PRODUCT_ID', [item.code for item in result.errors])

    def test_zero_price_and_policy_denial_are_not_load_errors(self):
        for value, code in [(product(price_krw=0), 'NON_POSITIVE_PRICE'),
                            (product(recommendable=False, project_candidate_eligible=True), 'NOT_RECOMMENDATION_CANDIDATE')]:
            result = self.assess(value)
            self.assertTrue(result.loadable)
            self.assertFalse(result.recommendable)
            self.assertIn(code, [item.code for item in result.recommendation_exclusions])

    def test_conflicting_sale_aliases_are_errors(self):
        result = self.assess(product(is_sold_out=False, soldOut=True))
        self.assertFalse(result.loadable)
        self.assertIn('SALE_STATUS_CONFLICT', [item.code for item in result.errors])
