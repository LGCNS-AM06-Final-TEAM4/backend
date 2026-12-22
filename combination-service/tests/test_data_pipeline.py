"""Tests use authored fixtures only; no private catalog or demo server is needed."""
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from app.data_pipeline.ingredient_aliases import canonical_name, entry_for, entries, semantic_id_for
from app.data_pipeline.product_eligibility import is_candidate

ROOT = Path(__file__).resolve().parents[1]


class DataPipelineTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not shutil.which('node'):
            raise RuntimeError('Node.js is required: exporter regression tests must not be skipped')

    def test_aliases_preserve_reviewed_semantic_ids(self):
        for entry in json.loads((ROOT / 'data/curated/ingredient_synonyms.json').read_text(encoding='utf-8'))['entries']:
            for alias in [entry['canonical_name'], *entry['aliases']]:
                self.assertEqual(semantic_id_for(alias), entry['semantic_id'])
        self.assertEqual(canonical_name(' 계란 '), '달걀')
        self.assertEqual(semantic_id_for('쇠고기'), semantic_id_for('소고기'))

    def test_unknown_name_is_not_a_reviewed_concept(self):
        self.assertIsNone(entry_for('검증용미등록재료'))
        self.assertIsNone(semantic_id_for('검증용미등록재료'))
        self.assertIsNone(semantic_id_for('검증용 미등록재료'))
        self.assertIsNone(semantic_id_for(''))
        self.assertIsNone(semantic_id_for('   '))
        self.assertTrue(entries())

    def test_missing_node_is_a_failure_instead_of_a_skip(self):
        with patch('shutil.which', return_value=None):
            with self.assertRaisesRegex(RuntimeError, 'must not be skipped'):
                type(self).setUpClass()

    def test_explicit_denial_overrides_demo_eligibility(self):
        self.assertFalse(is_candidate({'recommendable': False, 'project_candidate_eligible': True}))
        self.assertFalse(is_candidate({'recommendable': True, 'is_sold_out': True}))
        self.assertFalse(is_candidate({}))
        self.assertTrue(is_candidate({'recommendable': None, 'project_candidate_eligible': True}))

    def test_recipe_export_preserves_quantities_and_separates_unknown_concepts(self):
        fixture = {
            'recipe_id': 'TEST-RECIPE-001', 'name': '검증용 달걀 요리',
            'source_kind': 'SYNTHETIC_TEST', 'base_servings': 2,
            'servings_basis': 'TEST', 'servings_evidence': None,
            'ingredients': [
                {'key': '계란', 'name': '계란', 'quantity': 2, 'unit': '개'},
                {'key': '검증용미등록재료', 'quantity': None, 'unit': None},
            ],
        }
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            input_file = directory / 'recipes.jsonl'
            input_file.write_text(json.dumps(fixture, ensure_ascii=False) + '\n', encoding='utf-8')
            output = directory / 'output'
            result = subprocess.run(['node', str(ROOT / 'scripts/export_final_recipe_schema.mjs'), str(input_file), str(output)], capture_output=True, text=True, encoding='utf-8')
            self.assertEqual(result.returncode, 0, result.stderr)
            rows = [json.loads(line) for line in (output / 'recipe_ingredient.jsonl').read_text(encoding='utf-8').splitlines()]
            self.assertEqual(rows[0]['semantic_id'], semantic_id_for('달걀'))
            self.assertEqual(rows[0]['quantity'], 2)
            self.assertIsNone(rows[1]['semantic_id'])
            manifest = json.loads((output / 'manifest.json').read_text(encoding='utf-8'))
            self.assertEqual(manifest['recipes'], 1)
            self.assertEqual(manifest['unmapped_ingredient_rows'], 1)
            self.assertEqual({p.name for p in output.iterdir()}, {'recipe.jsonl', 'recipe_ingredient.jsonl', 'referenced_ingredient_concepts.jsonl', 'manifest.json'})


    def test_export_rejects_invalid_ids_and_fields_before_writing(self):
        base = {'recipe_id': 'TEST-001', 'base_servings': 2, 'ingredients': [{'key': '계란', 'quantity': 1, 'unit': '개'}]}
        missing = dict(base)
        del missing['recipe_id']
        cases = [(missing, 'recipe_id must be a non-empty string')]
        cases += [({**base, 'recipe_id': value}, 'recipe_id must be a non-empty string') for value in [None, '', '   ', 123]]
        cases += [({**base, 'recipe_id': value}, 'recipe_id must not have surrounding whitespace') for value in [' TEST-001', 'TEST-001 ']]
        cases += [({**base, 'recipe_id': 'TEST-002', 'unexpected': True}, 'unexpected')]
        for invalid, message in cases:
            with self.subTest(invalid=invalid), tempfile.TemporaryDirectory() as temp:
                directory = Path(temp)
                source = directory / 'input.jsonl'
                source.write_text(json.dumps(base) + '\n' + json.dumps(invalid) + '\n', encoding='utf-8')
                output = directory / 'output'
                result = subprocess.run(['node', str(ROOT / 'scripts/export_final_recipe_schema.mjs'), str(source), str(output)], capture_output=True, text=True, encoding='utf-8')
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(message, result.stderr)
                self.assertFalse(output.exists())

    def test_export_duplicate_id_preserves_existing_output(self):
        base = {'recipe_id': 'TEST-001', 'base_servings': 2, 'ingredients': [{'key': '계란', 'quantity': 1, 'unit': '개'}]}
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            source = directory / 'input.jsonl'
            source.write_text((json.dumps(base) + '\n') * 2, encoding='utf-8')
            output = directory / 'output'
            output.mkdir()
            sentinel = output / 'recipe.jsonl'
            sentinel.write_text('existing output', encoding='utf-8')
            result = subprocess.run(['node', str(ROOT / 'scripts/export_final_recipe_schema.mjs'), str(source), str(output)], capture_output=True, text=True, encoding='utf-8')
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('duplicate recipe_id: TEST-001', result.stderr)
            self.assertEqual(sentinel.read_text(encoding='utf-8'), 'existing output')
            self.assertEqual([p.name for p in output.iterdir()], ['recipe.jsonl'])

    def test_review_policy_files_are_available(self):
        for name in ['recipe_review_policy.json', 'recipe_manual_classification_decisions.json']:
            with self.subTest(name=name):
                policy = json.loads((ROOT / 'data/curated' / name).read_text(encoding='utf-8'))
                self.assertIsInstance(policy, dict)
                self.assertTrue(policy.get('version'))

    def test_shared_api_sold_out_alias_blocks_candidates(self):
        for fields in [{'soldOut': True}, {'soldOut': True, 'is_sold_out': False}, {'soldOut': False, 'is_sold_out': True}]:
            with self.subTest(fields=fields):
                self.assertFalse(is_candidate({'recommendable': True, **fields}))
        self.assertTrue(is_candidate({'recommendable': True, 'soldOut': False}))
        for field in ['soldOut', 'is_sold_out']:
            with self.assertRaises(ValueError):
                is_candidate({'recommendable': True, field: 'false'})

    def test_invalid_recipe_values_do_not_replace_output(self):
        base = {'recipe_id': 'TEST-001', 'base_servings': 2, 'ingredients': [{'key': '계란', 'quantity': 1, 'unit': '개'}]}
        invalid = [{**base, 'base_servings': value} for value in [None, True, '2', 0, -1, float('inf')]]
        invalid += [{**base, 'ingredients': value} for value in [None, [], {}, [None], [{'key': ' ', 'quantity': 1}], [{'key': '계란', 'quantity': True}], [{'key': '계란', 'quantity': -1}], [{'key': '계란', 'quantity': 0}], [{'key': '계란', 'quantity': '1'}], [{'key': '계란', 'quantity': 1, 'unit': 3}]]]
        for value in ['', '\n  \n', *[json.dumps(row) for row in invalid]]:
            with self.subTest(value=value), tempfile.TemporaryDirectory() as temp:
                source = Path(temp) / 'input.jsonl'
                source.write_text(value, encoding='utf-8')
                output = Path(temp) / 'output'
                output.mkdir()
                marker = output / 'recipe.jsonl'
                marker.write_text('previous generation', encoding='utf-8')
                result = subprocess.run(['node', str(ROOT / 'scripts/export_final_recipe_schema.mjs'), str(source), str(output)], capture_output=True, text=True, encoding='utf-8')
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(marker.read_text(encoding='utf-8'), 'previous generation')
                self.assertEqual(list(output.iterdir()), [marker])

    def test_reviewed_exclusions_are_applied_before_export(self):
        policy = json.loads((ROOT / 'data/curated/recipe_review_policy.json').read_text(encoding='utf-8'))
        excluded = next(iter(policy['excluded_recipe_ids']))
        base = {'recipe_id': 'TEST-KEEP', 'base_servings': 2, 'ingredients': [{'key': '계란', 'quantity': 1, 'unit': '개'}]}
        with tempfile.TemporaryDirectory() as temp:
            source = Path(temp) / 'input.jsonl'
            output = Path(temp) / 'output'
            source.write_text(json.dumps(base) + '\n' + json.dumps({**base, 'recipe_id': excluded}) + '\n', encoding='utf-8')
            command = ['node', str(ROOT / 'scripts/export_final_recipe_schema.mjs'), str(source), str(output)]
            result = subprocess.run(command, capture_output=True, text=True, encoding='utf-8')
            self.assertEqual(result.returncode, 0, result.stderr)
            manifest = json.loads((output / 'manifest.json').read_text(encoding='utf-8'))
            self.assertEqual((manifest['input_recipe_rows'], manifest['excluded_recipe_rows'], manifest['recipes']), (2, 1, 1))
            self.assertEqual(manifest['review_policy_version'], policy['version'])
            before = {p.name: p.read_bytes() for p in output.iterdir()}
            source.write_text(json.dumps({**base, 'recipe_id': excluded}) + '\n', encoding='utf-8')
            result = subprocess.run(command, capture_output=True, text=True, encoding='utf-8')
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('no recipes remain', result.stderr)
            self.assertEqual({p.name: p.read_bytes() for p in output.iterdir()}, before)


if __name__ == '__main__':
    unittest.main()
