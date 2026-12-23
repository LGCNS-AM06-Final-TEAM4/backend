"""Path override checks use authored dictionaries and recipes, not product data."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from app.data_pipeline import ingredient_aliases
from app.data_pipeline.product_eligibility import is_candidate

ROOT = Path(__file__).resolve().parents[1]


def clean_environment():
    env = dict(os.environ)
    env.pop('INGREDIENT_SYNONYMS_PATH', None)
    env.pop('COMBINATION_DATA_ROOT', None)
    return env


class DataPathTests(unittest.TestCase):
    def tearDown(self):
        ingredient_aliases.entries.cache_clear()

    def test_python_override_precedence_and_loading(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            first = directory / 'ingredient_synonyms.json'
            second = directory / 'override.json'
            for file, identifier in [(first, 'SEM-ROOT'), (second, 'SEM-FILE')]:
                file.write_text(json.dumps({'entries': [{'canonical_name': '검증재료', 'aliases': [], 'semantic_id': identifier}]}), encoding='utf-8')
            env = clean_environment()
            env['COMBINATION_DATA_ROOT'] = str(directory)
            with patch.dict(os.environ, env, clear=True):
                ingredient_aliases.entries.cache_clear()
                self.assertEqual(ingredient_aliases.dictionary_path(), first)
                self.assertEqual(ingredient_aliases.semantic_id_for('검증재료'), 'SEM-ROOT')
                with patch.dict(os.environ, {'INGREDIENT_SYNONYMS_PATH': str(second)}):
                    ingredient_aliases.entries.cache_clear()
                    self.assertEqual(ingredient_aliases.dictionary_path(), second)
                    self.assertEqual(ingredient_aliases.semantic_id_for('검증재료'), 'SEM-FILE')

    def test_python_default_path_does_not_depend_on_working_directory(self):
        with tempfile.TemporaryDirectory() as temp, patch.dict(os.environ, clean_environment(), clear=True):
            previous = Path.cwd()
            try:
                os.chdir(temp)
                self.assertEqual(ingredient_aliases.dictionary_path(), ROOT / 'data/curated/ingredient_synonyms.json')
                ingredient_aliases.entries.cache_clear()
                self.assertIsNotNone(ingredient_aliases.semantic_id_for('계란'))
            finally:
                os.chdir(previous)

    def test_exporter_paths_work_outside_project_and_support_overrides(self):
        self.assertIsNotNone(shutil.which('node'), 'Node is required for exporter path tests')
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            source = directory / 'recipe.jsonl'
            source.write_text(json.dumps({'recipe_id': 'TEST-001', 'base_servings': 2,
                'ingredients': [{'key': '계란', 'quantity': 1, 'unit': '개'}]}) + '\n', encoding='utf-8')
            data_root = directory / 'references'
            data_root.mkdir()
            for name, identifier in [('ingredient_synonyms.json', 'SEM-ROOT'), ('custom.json', 'SEM-FILE')]:
                (data_root / name).write_text(json.dumps({'entries': [{'canonical_name': '달걀', 'aliases': ['계란'], 'semantic_id': identifier}]}), encoding='utf-8')
            (data_root / 'recipe_review_policy.json').write_text(json.dumps({'version': 'test-policy', 'excluded_recipe_ids': {}}), encoding='utf-8')
            for mode, identifier in [('default', ingredient_aliases.semantic_id_for('계란')), ('root', 'SEM-ROOT'), ('file', 'SEM-FILE')]:
                env = clean_environment()
                if mode != 'default':
                    env['COMBINATION_DATA_ROOT'] = str(data_root)
                if mode == 'file':
                    env['INGREDIENT_SYNONYMS_PATH'] = str(data_root / 'custom.json')
                out = directory / mode
                result = subprocess.run(['node', str(ROOT / 'scripts/export_final_recipe_schema.mjs'), str(source), str(out)],
                    cwd=directory, env=env, capture_output=True, text=True, encoding='utf-8')
                self.assertEqual(result.returncode, 0, result.stderr)
                item = json.loads((out / 'recipe_ingredient.jsonl').read_text(encoding='utf-8'))
                self.assertEqual(item['semantic_id'], identifier)
                if mode != 'default':
                    self.assertEqual(json.loads((out / 'manifest.json').read_text(encoding='utf-8'))['review_policy_version'], 'test-policy')

    def test_candidate_flags_reject_non_boolean_values(self):
        for field in ['is_sold_out', 'soldOut', 'recommendable', 'project_candidate_eligible']:
            for value in ['false', 'true', 0, 1, [], {}]:
                with self.subTest(field=field, value=value):
                    with self.assertRaisesRegex(ValueError, field):
                        is_candidate({'recommendable': True, 'project_candidate_eligible': True, field: value})
        self.assertFalse(is_candidate({'recommendable': False, 'project_candidate_eligible': True}))
        self.assertTrue(is_candidate({'recommendable': None, 'project_candidate_eligible': True}))
        self.assertFalse(is_candidate({'recommendable': None, 'project_candidate_eligible': None}))


if __name__ == '__main__':
    unittest.main()
