import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import build_provenance as m


class BuildProvenance(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.artifact = self.root / 'artifacts'
        self.artifact.mkdir()
        self.source = dict(schema=2, commit='a' * 40, inputs='b' * 64, system='Linux', machine='x86_64')
        self.bundle = self.artifact / 'rivet-2.12.3-mc1.21.1-neoforge.jar'
        self.bundle.write_bytes(b'isolated artifact fixture')
        self.started = self.root / 'build-start.json'
        self.proof = self.artifact / 'build-provenance.json'
        self.identity = patch.object(m, 'identity', return_value=self.source)
        self.identity.start()
        self.addCleanup(self.identity.stop)
        with patch.dict('os.environ', {'GITHUB_RUN_ID': '42', 'GITHUB_RUN_ATTEMPT': '2'}, clear=True):
            m.begin(self.root, self.started)

    def finish(self):
        return m.finish(self.root, self.started, self.bundle, self.proof)

    def test_same_inputs_and_exact_bytes_survive_artifact_relocation(self):
        result = self.finish()
        self.assertEqual(hashlib.sha256(self.bundle.read_bytes()).hexdigest(), result['sha256'])
        self.assertEqual('42', result['run'])
        self.assertEqual(result, m.verify(self.root, self.artifact, '42'))
        # Publication runner may differ; source inputs and commit must match.
        with patch.object(m, 'identity', return_value=dict(self.source, system='Darwin', machine='arm64')):
            self.assertEqual(result, m.verify(self.root, self.artifact, '42'))

    def test_changed_inputs_during_build_or_seal_are_rejected(self):
        changed = dict(self.source, inputs='c' * 64)
        with patch.object(m, 'identity', return_value=changed):
            with self.assertRaisesRegex(ValueError, 'sources changed'):
                self.finish()
        with patch.object(m, 'identity', side_effect=[self.source, changed]):
            with self.assertRaisesRegex(ValueError, 'sources changed'):
                self.finish()
        self.assertFalse(self.proof.exists())

    def test_wrong_commit_inputs_run_or_bytes_cannot_publish(self):
        self.finish()
        for key, value in (('commit', 'd' * 40), ('inputs', 'e' * 64)):
            with self.subTest(key=key), patch.object(m, 'identity', return_value=dict(self.source, **{key: value})):
                with self.assertRaisesRegex(ValueError, 'sources do not match'):
                    m.verify(self.root, self.artifact, '42')
        with self.assertRaisesRegex(ValueError, 'another CI run'):
            m.verify(self.root, self.artifact, '41')
        self.bundle.write_bytes(b'different artifact')
        with self.assertRaisesRegex(ValueError, 'bytes differ'):
            m.verify(self.root, self.artifact, '42')

    def test_missing_or_ambiguous_manifest_and_invalid_name_are_rejected(self):
        with self.assertRaisesRegex(ValueError, 'exactly one'):
            m.verify(self.root, self.artifact)
        self.finish()
        other = self.artifact / 'other'
        other.mkdir()
        duplicate = other / self.proof.name
        duplicate.write_bytes(self.proof.read_bytes())
        with self.assertRaisesRegex(ValueError, 'exactly one'):
            m.verify(self.root, self.artifact)
        duplicate.unlink()
        result = json.loads(self.proof.read_text())
        result['artifact'] = '../outside.jar'
        self.proof.write_text(json.dumps(result))
        with self.assertRaisesRegex(ValueError, 'Invalid artifact name'):
            m.verify(self.root, self.artifact)

    def test_existing_record_cannot_be_replaced_and_no_environment_is_copied(self):
        with self.assertRaises(FileExistsError):
            m.begin(self.root, self.started)
        self.finish()
        with self.assertRaises(FileExistsError):
            self.finish()
        self.assertEqual({'schema', 'source', 'run', 'attempt'}, json.loads(self.started.read_text()).keys())

    def test_other_valid_artifact_cannot_vouch_for_the_release_bundle(self):
        self.finish()
        other = self.artifact / 'rivet-2.12.4-mc1.21.1-neoforge.jar'
        other.write_bytes(b'unverified release bytes')
        with self.assertRaisesRegex(ValueError, 'not the requested release'):
            m.verify(self.root, self.artifact, '42', other.name)


if __name__ == '__main__':
    unittest.main()
