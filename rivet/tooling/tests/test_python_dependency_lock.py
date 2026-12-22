import hashlib
import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location('python_dependency_lock', Path(__file__).resolve().parents[1] / 'python_dependency_lock.py')
lock = importlib.util.module_from_spec(spec)
spec.loader.exec_module(lock)


class PythonDependencyLockTest(unittest.TestCase):
    def test_exact_versions_and_duplicate_names(self):
        for bad in ('thing>=1', 'thing', '-r other.txt', 'thing==1\nThing==1', 'thing==1; python_version>="3"'):
            with self.assertRaises(ValueError):
                lock.pins(bad)
        self.assertEqual([('some-name', '1.0')], lock.pins('# reviewed\nSome_Name==1.0'))

    def test_refresh_keeps_versions_and_only_non_yanked_wheels(self):
        def fetch(name, version):
            self.assertEqual(('example', '1.2'), (name, version))
            return dict(info=dict(version=version), urls=[
                dict(packagetype='bdist_wheel', digests=dict(sha256='a' * 64)),
                dict(packagetype='bdist_wheel', yanked=True, digests=dict(sha256='b' * 64)),
                dict(packagetype='sdist', digests=dict(sha256='c' * 64))])
        result = lock.locked('example==1.2', fetch)
        self.assertIn('--require-hashes', result)
        self.assertIn('--only-binary=:all:', result)
        self.assertIn('a' * 64, result)
        self.assertNotIn('b' * 64, result)
        self.assertNotIn('c' * 64, result)
        self.assertEqual([('example', '1.2')], lock.pins(result))

    def test_wrong_version_missing_or_invalid_hash_rejected(self):
        for metadata in (dict(info=dict(version='2')), dict(info=dict(version='1'), urls=[]),
                         dict(info=dict(version='1'), urls=[dict(packagetype='bdist_wheel', digests=dict(sha256='invalid'))])):
            with self.assertRaises(ValueError):
                lock.locked('example==1', lambda *_: metadata)

    def test_pip_rejects_modified_wheel_with_same_version(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            wheel = root / 'rivet_lock_fixture-1.0-py3-none-any.whl'
            with zipfile.ZipFile(wheel, 'w') as archive:
                archive.writestr('rivet_lock_fixture-1.0.dist-info/METADATA', 'Metadata-Version: 2.1\nName: rivet-lock-fixture\nVersion: 1.0\n')
                archive.writestr('rivet_lock_fixture-1.0.dist-info/WHEEL', 'Wheel-Version: 1.0\nGenerator: Rivet test\nRoot-Is-Purelib: true\nTag: py3-none-any\n')
                archive.writestr('rivet_lock_fixture-1.0.dist-info/RECORD', '')
            checksum = hashlib.sha256(wheel.read_bytes()).hexdigest()
            requirements = root / 'requirements.txt'
            requirements.write_text('rivet-lock-fixture==1.0 --hash=sha256:' + checksum + '\n')
            command = [sys.executable, '-m', 'pip', 'download', '--disable-pip-version-check', '--no-index',
                       '--no-deps', '--require-hashes', '--find-links', str(root), '-r', str(requirements)]
            good = subprocess.run([*command, '-d', str(root / 'good')], capture_output=True, text=True)
            self.assertEqual(0, good.returncode, good.stderr)
            with zipfile.ZipFile(wheel, 'a') as archive:
                archive.writestr('changed.txt', 'unreviewed bytes')
            bad = subprocess.run([*command, '-d', str(root / 'bad')], capture_output=True, text=True)
            self.assertNotEqual(0, bad.returncode)
            self.assertIn('DO NOT MATCH THE HASHES', bad.stderr)
