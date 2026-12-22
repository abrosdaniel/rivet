from pathlib import Path
import sys
import tempfile
import tomllib
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import auth_mixed_smoke as mixed


class MixedAuthSmokeTest(unittest.TestCase):
    def test_ci_runs_required_shared_game_api_workload_and_keeps_proof(self):
        root = Path(__file__).resolve().parents[3]
        text = (root / '.github/workflows/ci.yml').read_text()
        section = text.split('      - name: Verify shared game and API password budget\n', 1)[1].split('      - name:', 1)[0]
        self.assertIn('CREATE DATABASE rivet_auth_mixed', section)
        self.assertIn('auth_mixed_smoke.py auth-mixed --database rivet_auth_mixed --database-port 5432', section)
        self.assertNotIn('continue-on-error', section)
        self.assertNotIn('./gradlew', section)
        self.assertIn('if: always()', section)
        self.assertIn('auth-mixed/mixed-report.json', section)
        self.assertIn('auth-mixed/mixed-inputs.json', section)
        self.assertNotIn('auth-mixed/server/', section)

    def test_scoped_loopback_settings_and_existing_world_refusal(self):
        root = Path(__file__).resolve().parents[3]
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            mixed.configure(root, work, 54321, 'rivet_mixed_fixture', 25707, 24507)
            config = tomllib.loads((work / 'server/config/rivet-server.toml').read_text())
            self.assertEqual('base', config['auth']['mode'])
            self.assertEqual(6, config['api']['http']['workers'])
            self.assertEqual('127.0.0.1', config['api']['http']['bind'])
            self.assertEqual(24507, config['api']['http']['port'])
            (work / 'server/world').mkdir()
            with self.assertRaisesRegex(ValueError, 'fresh world'):
                mixed.run(work, 54321, 'rivet_mixed_fixture', 25707, 24507, {})

    def test_section_mutation_does_not_rewrite_other_scopes(self):
        source = '# use [auth]\n[auth]\nmode = "false"\n[other]\nmode = "same"\n'
        result = mixed.section(source, 'auth', {'mode': '"base"'})
        self.assertEqual('same', tomllib.loads(result)['other']['mode'])
        with self.assertRaises(ValueError):
            mixed.section(source, 'auth', {'missing': '1'})
