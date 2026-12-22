import hashlib
import io
from pathlib import Path
import tempfile
import unittest
import zipfile
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from api_compatibility import release_api


class PublishedApiTest(unittest.TestCase):
    def bundle(self, root, entries):
        inner = io.BytesIO()
        with zipfile.ZipFile(inner, 'w') as archive:
            for name, content in entries:
                archive.writestr(name, content)
        path = root / 'release.jar'
        with zipfile.ZipFile(path, 'w') as archive:
            archive.writestr('rivet/game.jar', inner.getvalue())
        return path, hashlib.sha256(path.read_bytes()).hexdigest()

    def test_extracts_only_pinned_api_classes_without_running_other_code(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            bundle, digest = self.bundle(root, [('dev/abros/rivet/api/RivetApi.class', b'api'),
                                                ('dev/abros/rivet/server/Server.class', b'not API'),
                                                ('META-INF/services/provider', b'not API')])
            metadata = release_api(bundle, digest, root / 'classes')
            self.assertEqual(metadata['apiClasses'], 1)
            self.assertEqual(metadata['releaseSha256'], digest)
            self.assertEqual([p.relative_to(root / 'classes').as_posix() for p in (root / 'classes').rglob('*') if p.is_file()],
                             ['dev/abros/rivet/api/RivetApi.class'])

    def test_tampered_release_is_rejected_before_extraction(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            bundle, _ = self.bundle(root, [('dev/abros/rivet/api/RivetApi.class', b'api')])
            with self.assertRaisesRegex(ValueError, 'SHA-256'):
                release_api(bundle, '0' * 64, root / 'classes')
            self.assertFalse((root / 'classes').exists())

    def test_unsafe_or_duplicate_class_paths_never_write_partial_baseline(self):
        for invalid in ['dev/abros/rivet/api/../../escape.class', 'dev/abros/rivet/api/RivetApi.class',
                        'dev/abros/rivet/api/back\\slash.class']:
            with self.subTest(path=invalid), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                with __import__('warnings').catch_warnings():
                    __import__('warnings').simplefilter('ignore', UserWarning)
                    bundle, digest = self.bundle(root, [('dev/abros/rivet/api/RivetApi.class', b'api'), (invalid, b'bad')])
                with self.assertRaisesRegex(ValueError, 'class path'):
                    release_api(bundle, digest, root / 'classes')
                self.assertFalse((root / 'classes').exists())

    def test_api_absent_and_oversized_input_fail_closed(self):
        for entries, reason in [([('another.class', b'none')], 'no Rivet API'),
                                ([('dev/abros/rivet/api/RivetApi.class', b'x' * (16 * 1024 * 1024 + 1))], 'review limit')]:
            with self.subTest(reason=reason), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                bundle, digest = self.bundle(root, entries)
                with self.assertRaisesRegex(ValueError, reason):
                    release_api(bundle, digest, root / 'classes')
                self.assertFalse((root / 'classes').exists())


if __name__ == '__main__':
    unittest.main()
