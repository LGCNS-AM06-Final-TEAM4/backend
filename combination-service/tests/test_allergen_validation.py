import unittest

from app.data_pipeline.allergen_validation import allergen_codes, evidence_index, validate_allergens
from app.data_pipeline.product_validation import assess_recommendation, validate_product
from app.data_pipeline.validation_models import SourceRow
from tests.test_product_validation import product


class AllergenValidationTests(unittest.TestCase):
    def test_missing_evidence_is_review_not_structure_error(self):
        value = product(allergen_codes_contained=['EGG'])
        result = validate_product(SourceRow(1, value), set())
        validate_allergens(value, result, {'EGG'}, set(), False)
        assess_recommendation(result, value)
        self.assertTrue(result.loadable)
        self.assertIn('ALLERGEN_EVIDENCE_MISSING', [item.code for item in result.review_required])
        self.assertIn('ALLERGEN_SAFETY_NOT_VERIFIED', [item.code for item in result.review_required])

    def test_matching_evidence_must_have_correct_role_and_nonblank_text(self):
        rows = [SourceRow(1, {'product_id': 'TEST-001', 'role': 'MAY_CONTAIN', 'codes': ['EGG'], 'text': '가상 근거'}),
                SourceRow(2, {'product_id': 'TEST-001', 'role': 'CONTAINED', 'codes': ['EGG'], 'text': ' '})]
        index, reviews = evidence_index(rows, {'EGG'}, {'TEST-001'})
        self.assertEqual(index, {('TEST-001', 'MAY_CONTAIN', 'EGG')})
        self.assertEqual(reviews[0].code, 'INVALID_ALLERGEN_EVIDENCE')
        value = product(allergen_codes_contained=['EGG'])
        result = validate_product(SourceRow(1, value), set())
        validate_allergens(value, result, {'EGG'}, index, True)
        self.assertIn('ALLERGEN_EVIDENCE_MISSING', [item.code for item in result.review_required])

    def test_unknown_codes_and_duplicate_codes_are_structural_errors(self):
        for codes in [['UNKNOWN'], ['EGG', 'EGG'], 'EGG', [123]]:
            value = product(allergen_codes_contained=codes)
            result = validate_product(SourceRow(1, value), set())
            validate_allergens(value, result, {'EGG'}, set(), True)
            assess_recommendation(result, value)
            self.assertFalse(result.loadable)

    def test_empty_declaration_is_not_proof_of_safety(self):
        value = product()
        result = validate_product(SourceRow(1, value), set())
        validate_allergens(value, result, {'EGG'}, set(), True)
        self.assertIn('ALLERGEN_NO_DECLARATION', [item.code for item in result.review_required])

    def test_invalid_dictionary_and_orphan_evidence(self):
        for dictionary in [None, [], [{'code': 'EGG'}, {'code': 'EGG'}], [{'code': ' EGG'}]]:
            with self.assertRaises(ValueError):
                allergen_codes(dictionary)
        _, reviews = evidence_index([SourceRow(1, {'product_id': 'OTHER', 'role': 'CONTAINED', 'codes': ['EGG'], 'text': '가상'})], {'EGG'}, {'TEST-001'})
        self.assertEqual(reviews[0].code, 'ORPHAN_ALLERGEN_EVIDENCE')
