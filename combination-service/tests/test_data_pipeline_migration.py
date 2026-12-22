"""Tests use authored fixtures only; no private catalog or demo server is needed."""
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from app.data_pipeline.ingredient_aliases import canonical_name, entry_for, entries, semantic_id_for
from app.data_pipeline.product_eligibility import is_candidate

ROOT = Path(__file__).resolve().parents[1]


class DataPipelineMigrationTests(unittest.TestCase):
    def test_aliases_preserve_reviewed_semantic_ids(self):
        for entry in json.loads((ROOT / 'data/curated/ingredient_synonyms.json').read_text(encoding='utf-8'))['entries']:
            for alias in [entry['canonical_name'], *entry['aliases']]:
                self.assertEqual(semantic_id_for(alias), entry['semantic_id'])
        self.assertEqual(canonical_name(' 계란 '), '달걀')
        self.assertEqual(semantic_id_for('쇠고기'), semantic_id_for('소고기'))

    def test_unknown_name_is_not_a_reviewed_concept(self):
        self.assertIsNone(entry_for('검증용미등록재료'))
        self.assertEqual(semantic_id_for('검증용미등록재료'), semantic_id_for('검증용 미등록재료'))
        self.assertTrue(entries())

    def test_explicit_denial_overrides_demo_eligibility(self):
        self.assertFalse(is_candidate({'recommendable': False, 'project_candidate_eligible': True}))
        self.assertFalse(is_candidate({'recommendable': True, 'is_sold_out': True}))
        self.assertFalse(is_candidate({}))
        self.assertTrue(is_candidate({'recommendable': None, 'project_candidate_eligible': True}))

    @unittest.skipUnless(shutil.which('node'), 'Node is required for the recipe exporter')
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
            self.assertTrue((output / 'erdcloud_recipe_mysql.sql').is_file())


if __name__ == '__main__':
    unittest.main()
