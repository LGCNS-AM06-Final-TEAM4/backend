from pathlib import Path
import shutil
import tempfile
import unittest

from scripts.check_build_context import ALLOWED, BLOCKED, verify_export, write_fixture


class BuildContextVerifierTests(unittest.TestCase):
    def test_leak_and_missing_required_file_are_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            context = Path(temporary) / 'context'
            write_fixture(context)
            with self.assertRaisesRegex(RuntimeError, 'unexpected='):
                verify_export(context)
            for relative in BLOCKED:
                (context / relative).unlink()
            result = verify_export(context)
            self.assertEqual(len(result['allowed_files']), len(ALLOWED))
            self.assertFalse(result['real_product_data_used'])
            (context / ALLOWED[0]).unlink()
            with self.assertRaisesRegex(RuntimeError, 'missing='):
                verify_export(context)

    def test_changed_file_contents_are_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            context = Path(temporary) / 'context'
            write_fixture(context)
            exported = Path(temporary) / 'exported'
            for relative in ALLOWED:
                file = exported / relative
                file.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(context / relative, file)
            (exported / ALLOWED[0]).write_text('wrong generation', encoding='utf-8')
            with self.assertRaisesRegex(RuntimeError, 'Unexpected exported contents'):
                verify_export(exported)


if __name__ == '__main__':
    unittest.main()
