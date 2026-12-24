import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from app.data_pipeline.validation_pipeline import read_rows, run_validation
from app.data_pipeline.validation_reports import publish_reports
from tests.test_product_validation import product

ROOT = Path(__file__).resolve().parents[1]


class CatalogValidationTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.products = self.write_rows('products.jsonl', [product(allergen_codes_contained=['EGG'])])
        self.dictionary = self.write_json('allergens.json', [{'code': 'EGG'}])
        self.evidence = self.write_rows('evidence.jsonl', [{'product_id': 'TEST-001', 'role': 'CONTAINED', 'codes': ['EGG'], 'text': 'PRIVATE_EVIDENCE_NOT_FOR_REPORT'}])
        self.recipes = self.write_rows('recipes.jsonl', [{'recipe_id': 'R-1'}])
        self.links = self.write_rows('links.jsonl', [{'recipe_id': 'R-1', 'semantic_id': 'SEM-TEST'}])
        self.ingredients = self.write_json('ingredients.json', {'entries': [{'canonical_name': '가상 재료', 'aliases': [], 'semantic_id': 'SEM-TEST'}]})
        self.output = self.root / 'report'

    def write_json(self, name, value):
        path = self.root / name
        path.write_text(json.dumps(value, ensure_ascii=False), encoding='utf-8')
        return path

    def write_rows(self, name, rows):
        path = self.root / name
        path.write_text(''.join(json.dumps(row, ensure_ascii=False) + '\n' for row in rows), encoding='utf-8')
        return path

    def run_full(self):
        return run_validation(self.products, self.dictionary, self.evidence, self.recipes, self.links, self.ingredients)

    def test_complete_run_counts_and_reports_preserve_sources(self):
        self.write_rows('products.jsonl', [product(name='PRIVATE_PRODUCT_NAME', image_url='PRIVATE_IMAGE',
            allergens_text='PRIVATE_SOURCE_TEXT', allergen_codes_contained=['EGG'])])
        paths = [self.products, self.dictionary, self.evidence, self.recipes, self.links, self.ingredients]
        before = {path: path.read_bytes() for path in paths}
        run = self.run_full()
        self.assertTrue(all(state == 'CHECKED' for state in run.summary['coverage'].values()))
        self.assertEqual(run.summary['products'], {'input': 1, 'loadable': 1, 'invalid': 0, 'recommendable': 1, 'recommendation_excluded': 0})
        self.assertFalse(run.summary['recommendation_is_allergy_safety_approval'])
        publish_reports(run, self.output)
        report = '\n'.join(path.read_text(encoding='utf-8') for path in self.output.iterdir())
        for secret in ['PRIVATE_PRODUCT_NAME', 'PRIVATE_IMAGE', 'PRIVATE_SOURCE_TEXT', 'PRIVATE_EVIDENCE_NOT_FOR_REPORT']:
            self.assertNotIn(secret, report)
        self.assertEqual({path: path.read_bytes() for path in paths}, before)
        first = {path.name: path.read_bytes() for path in self.output.iterdir()}
        publish_reports(self.run_full(), self.output)
        self.assertEqual({path.name: path.read_bytes() for path in self.output.iterdir()}, first)

    def test_row_counts_duplicates_invalid_json_and_recommendation_exclusion(self):
        self.write_rows('products.jsonl', [product(), product(product_id='UNKNOWN', is_sold_out=None),
            product(product_id='SOLD', is_sold_out=True), product(product_id='DUP'), product(product_id='DUP')])
        with self.products.open('a', encoding='utf-8') as file:
            file.write('\nnot-json-PRIVATE\n{"product_id":"x","product_id":"y"}\n[]\n')
        run = self.run_full()
        self.assertEqual(run.summary['products'], {'input': 8, 'loadable': 3, 'invalid': 5, 'recommendable': 1, 'recommendation_excluded': 2})
        self.assertEqual(run.products[5].source_line, 7)
        self.assertTrue(all(run.summary['reconciliation'].values()))
        self.assertEqual(run.summary['reasons']['errors']['product:DUPLICATE_PRODUCT_ID'], 2)

    def test_ingredient_unmapped_and_allergen_evidence_missing_remain_separate(self):
        self.write_rows('links.jsonl', [{'recipe_id': 'R-1', 'semantic_id': None}, {'recipe_id': 'R-1', 'semantic_id': 'SEM-UNKNOWN'}])
        run = run_validation(self.products, self.dictionary, None, self.recipes, self.links, self.ingredients)
        self.assertTrue(run.products[0].loadable)
        self.assertIn('ALLERGEN_EVIDENCE_MISSING', [item.code for item in run.products[0].review_required])
        self.assertIn('INGREDIENT_UNMAPPED', [item.code for item in run.additional_reviews])
        self.assertIn('INGREDIENT_MAPPING_UNKNOWN', [item.code for item in run.additional_reviews])

    def test_recipe_whitespace_and_reference_errors_are_not_silently_fixed(self):
        self.write_rows('recipes.jsonl', [{'recipe_id': ' R-1 '}])
        before = self.recipes.read_bytes()
        run = self.run_full()
        self.assertIn('ID_HAS_SURROUNDING_WHITESPACE', [item.code for item in run.additional_errors])
        self.assertIn('RECIPE_REFERENCE_NOT_FOUND', [item.code for item in run.additional_errors])
        self.assertEqual(self.recipes.read_bytes(), before)

    def test_empty_input_or_bad_reference_cannot_replace_old_report(self):
        publish_reports(self.run_full(), self.output)
        before = {path.name: path.read_bytes() for path in self.output.iterdir()}
        self.products.write_text('\n', encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'Empty product'):
            self.run_full()
        self.assertEqual({path.name: path.read_bytes() for path in self.output.iterdir()}, before)
        self.write_rows('products.jsonl', [product()])
        self.dictionary.write_text('{PRIVATE_BROKEN_REFERENCE', encoding='utf-8')
        with self.assertRaisesRegex(ValueError, 'Invalid reference JSON'):
            self.run_full()

    def test_report_publication_rollback_and_protection_of_unrelated_files(self):
        import os
        run = self.run_full()
        publish_reports(run, self.output)
        before = {path.name: path.read_bytes() for path in self.output.iterdir()}
        original = os.replace

        def fail_publication(source, destination):
            if Path(source).name == 'next':
                raise OSError('simulated publish failure')
            return original(source, destination)

        with patch('app.data_pipeline.validation_reports.os.replace', side_effect=fail_publication):
            with self.assertRaises(OSError):
                publish_reports(run, self.output)
        self.assertEqual({path.name: path.read_bytes() for path in self.output.iterdir()}, before)
        self.assertFalse(self.output.with_name('report.lock').exists())
        self.assertFalse(list(self.root.glob('.report.tmp-*')))
        (self.output / 'private-source.json').write_text('keep', encoding='utf-8')
        with self.assertRaises(ValueError):
            publish_reports(run, self.output)
        self.assertEqual((self.output / 'private-source.json').read_text(encoding='utf-8'), 'keep')

    def test_staging_write_failure_preserves_previous_generation(self):
        run = self.run_full()
        publish_reports(run, self.output)
        before = {path.name: path.read_bytes() for path in self.output.iterdir()}
        original = Path.write_text

        def fail_second_file(file, *args, **kwargs):
            if file.parent.name == 'next' and file.name == 'validation-errors.jsonl':
                raise OSError('simulated disk full')
            return original(file, *args, **kwargs)

        with patch.object(Path, 'write_text', fail_second_file):
            with self.assertRaises(OSError):
                publish_reports(run, self.output)
        self.assertEqual({path.name: path.read_bytes() for path in self.output.iterdir()}, before)
        self.assertFalse(self.output.with_name('report.lock').exists())
        self.assertFalse(list(self.root.glob('.report.tmp-*')))

    def test_cli_exit_codes_and_optional_coverage(self):
        command = [sys.executable, '-B', str(ROOT / 'scripts/validate_catalog.py'), '--products', str(self.products),
            '--allergen-dictionary', str(self.dictionary), '--output', str(self.output)]
        result = subprocess.run(command, cwd=self.root, capture_output=True, text=True, encoding='utf-8')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout)['coverage']['ingredient_mapping'], 'NOT_PROVIDED')
        self.write_rows('products.jsonl', [product(product_id=' INVALID ')])
        result = subprocess.run(command, capture_output=True, text=True, encoding='utf-8')
        self.assertEqual(result.returncode, 1)
        self.assertTrue((self.output / 'validation-errors.jsonl').exists())
        bad_output = command[:-1] + [str(self.root)]
        result = subprocess.run(bad_output, capture_output=True, text=True, encoding='utf-8')
        self.assertEqual(result.returncode, 2)
        self.assertTrue(self.products.exists())

    def test_decimal_reader_does_not_round_prices(self):
        self.products.write_text('{"price_krw": 1234.56}\n', encoding='utf-8')
        rows, _ = read_rows(self.products)
        self.assertEqual(str(rows[0].value['price_krw']), '1234.56')

    def test_empty_evidence_file_fails_without_replacing_report(self):
        publish_reports(self.run_full(), self.output)
        before = {path.name: path.read_bytes() for path in self.output.iterdir()}
        for contents in ['', '\n \t\n', '\ufeff\n']:
            with self.subTest(contents=contents):
                self.evidence.write_text(contents, encoding='utf-8')
                with self.assertRaisesRegex(ValueError, 'allergen evidence input is empty'):
                    self.run_full()
                command = [sys.executable, '-B', str(ROOT / 'scripts/validate_catalog.py'),
                    '--products', str(self.products), '--allergen-dictionary', str(self.dictionary),
                    '--allergen-evidence', str(self.evidence), '--output', str(self.output)]
                result = subprocess.run(command, capture_output=True, text=True, encoding='utf-8')
                self.assertEqual(result.returncode, 2)
                self.assertEqual({path.name: path.read_bytes() for path in self.output.iterdir()}, before)

    def test_ingredient_references_distinguish_invalid_and_missing_products(self):
        values = [product(product_id='DUP'), product(product_id='DUP'),
            product(product_id='BAD-PRICE', price_krw=None),
            product(product_id='BAD-ALLERGEN', allergen_codes_contained=['UNKNOWN']),
            product(product_id='VALID-BUT-UNKNOWN', is_sold_out=None)]
        self.write_rows('products.jsonl', values)
        targets = ['DUP', 'BAD-PRICE', 'BAD-ALLERGEN', 'MISSING', 'VALID-BUT-UNKNOWN']
        self.write_rows('links.jsonl', [{'recipe_id': 'R-1', 'semantic_id': 'SEM-TEST', 'product_id': identifier} for identifier in targets])
        run = self.run_full()
        errors = {item.source_line: item.code for item in run.additional_errors if item.field == 'product_id'}
        self.assertEqual(errors, {1: 'PRODUCT_REFERENCE_NOT_LOADABLE', 2: 'PRODUCT_REFERENCE_NOT_LOADABLE',
            3: 'PRODUCT_REFERENCE_NOT_LOADABLE', 4: 'PRODUCT_REFERENCE_NOT_FOUND'})
        self.assertTrue(run.products[-1].loadable)
        self.assertFalse(run.products[-1].recommendable)
        self.assertTrue(all(run.summary['reconciliation'].values()))
