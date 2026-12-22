import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest
import zipfile

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
spec = importlib.util.spec_from_file_location('adapter_isolation_smoke', TOOLS / 'adapter_isolation_smoke.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class AdapterIsolationTest(unittest.TestCase):
    def test_only_debug_constant_changes_and_other_entries_remain_exact(self):
        with tempfile.TemporaryDirectory() as directory:
            source, target = Path(directory) / 'original.jar', Path(directory) / 'unknown.jar'
            name = b'\x01' + len(module.SOURCE).to_bytes(2, 'big') + module.SOURCE
            original = b'header' + name + b'unchanged bytecode'
            with zipfile.ZipFile(source, 'w') as archive:
                archive.writestr(module.CLASS, original)
                archive.writestr('META-INF/neoforge.mods.toml', 'mod metadata')
                archive.writestr('LICENSE', 'license text')
            result = module.unsupported_copy(source, target)
            self.assertNotEqual(result['originalClassSha256'], result['testClassSha256'])
            with zipfile.ZipFile(source) as before, zipfile.ZipFile(target) as after:
                self.assertEqual(original, before.read(module.CLASS))
                self.assertEqual(len(original), len(after.read(module.CLASS)))
                self.assertEqual(before.read('LICENSE'), after.read('LICENSE'))
                self.assertEqual(before.read('META-INF/neoforge.mods.toml'), after.read('META-INF/neoforge.mods.toml'))
                self.assertEqual(before.namelist(), after.namelist())

    def test_changed_fixture_layout_is_rejected_without_producing_a_jar(self):
        for data in (b'missing', (b'\x01' + len(module.SOURCE).to_bytes(2, 'big') + module.SOURCE) * 2):
            with self.subTest(data=data), tempfile.TemporaryDirectory() as directory:
                source, target = Path(directory) / 'original.jar', Path(directory) / 'unknown.jar'
                with zipfile.ZipFile(source, 'w') as archive:
                    archive.writestr(module.CLASS, data)
                with self.assertRaises(ValueError):
                    module.unsupported_copy(source, target)
                self.assertFalse(target.exists())
