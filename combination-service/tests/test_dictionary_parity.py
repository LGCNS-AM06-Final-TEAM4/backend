"""The same authored dictionaries must be accepted/rejected by both runtimes."""
import json
from pathlib import Path
import shutil
import subprocess
import unittest

from app.data_pipeline.ingredient_aliases import load_entries, compact


class DictionaryParityTests(unittest.TestCase):
    def test_python_and_node_agree_on_dictionary_validation(self):
        self.assertIsNotNone(shutil.which('node'), 'Node is required for dictionary parity tests')
        good = {'canonical_name': '달걀', 'semantic_id': 'SEM-TEST-1', 'aliases': ['계란']}
        cases = [
            ({'entries': [good]}, True),
            ({'entries': [good, dict(good)]}, True),
            ({'entries': []}, True),
            ({'entries': [good, {**good, 'semantic_id': 'SEM-TEST-2'}]}, False),
            ({'entries': [good, {**good, 'canonical_name': '다른재료'}]}, False),
            ({}, False), (None, False), ({'entries': {}}, False),
            ({'entries': [None]}, False), ({'entries': [[]]}, False),
        ]
        for field, values in {
            'canonical_name': [None, '', '  ', 123, [], '\ufeff'],
            'semantic_id': [None, '', '  ', 123, [], '\ufeff'],
            'aliases': [None, '계란', {}, 123],
        }.items():
            without = dict(good)
            del without[field]
            cases.append(({'entries': [without]}, False))
            cases.extend(({'entries': [{**good, field: value}]}, False) for value in values)
        for alias in [None, '', ' \t\n', 123, {}, [], '\ufeff']:
            cases.append(({'entries': [{**good, 'aliases': [alias]}]}, False))
        cases.append(({'entries': [good, {**good, 'canonical_name': '다른재료', 'aliases': [' 계 란 ']}]}, False))
        cases.append(({'entries': [{**good, 'aliases': ['Straße', 'STRASSE', '\ufeffEgg\u00a0']} ]}, True))

        module = (Path(__file__).resolve().parents[1] / 'scripts/ingredient_dictionary.mjs').as_uri()
        runner = '''
            import fs from 'node:fs';
            const {ingredientLookup} = await import(process.argv[1]);
            const results = JSON.parse(fs.readFileSync(0, 'utf8')).map(dictionary => {
                try { return {accepted: true, keys: [...ingredientLookup(dictionary).keys()].sort()}; }
                catch { return {accepted: false}; }
            });
            console.log(JSON.stringify(results));
        '''
        result = subprocess.run(['node', '--input-type=module', '-e', runner, module],
            input=json.dumps([case[0] for case in cases]), capture_output=True, text=True, encoding='utf-8')
        self.assertEqual(result.returncode, 0, result.stderr)
        node_results = json.loads(result.stdout)
        for (dictionary, expected), node in zip(cases, node_results, strict=True):
            with self.subTest(dictionary=dictionary):
                self.assertEqual(node['accepted'], expected)
                if expected:
                    lookup = load_entries(dictionary)
                    self.assertEqual(sorted(lookup), node['keys'])
                    self.assertNotIn('', lookup)
                else:
                    with self.assertRaises(ValueError):
                        load_entries(dictionary)

    def test_normalization_keeps_unreviewed_names_distinct(self):
        self.assertEqual(compact('\ufeff EGG\u00a0'), 'egg')
        self.assertNotEqual(compact('Straße'), compact('STRASSE'))


if __name__ == '__main__':
    unittest.main()
