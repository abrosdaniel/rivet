from pathlib import Path
import sys
import tempfile
import tomllib
import unittest
import re

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from auth_hybrid_smoke import CASES, configure, run


class AuthHybridSmokeTest(unittest.TestCase):
    def test_required_ci_step_covers_every_supported_hybrid_scenario(self):
        root = Path(__file__).resolve().parents[3]
        text = (root / '.github/workflows/ci.yml').read_text()
        start = text.index('- name: Verify hybrid proof failures, revocation and reconnect')
        step = text[start:text.index('- uses:', start)]
        loop = re.search(r'for scenario in ([a-z -]+); do', step).group(1).split()
        self.assertEqual(set(CASES), set(loop))
        self.assertEqual(len(CASES), len(loop))
        self.assertIn('auth_hybrid_smoke.py', step)
        minutes = int(re.search(r'timeout-minutes: (\d+)', step).group(1))
        self.assertGreaterEqual(minutes, 2 * len(CASES), 'Budget for each server/client pair')

    def test_auth_section_reference_in_comment_does_not_hide_real_section(self):
        root = Path(__file__).resolve().parents[3]
        with tempfile.TemporaryDirectory() as temporary:
            work = Path(temporary)
            configure(root, work, 54321, 'rivet_hybrid_fixture', 25687)
            path = work / 'server/config/rivet-server.toml'
            settings = tomllib.loads(path.read_text())
            self.assertEqual('hybrid', settings['auth']['mode'])
            self.assertEqual('rivet_hybrid_fixture', settings['database']['database'])
            self.assertEqual(54321, settings['database']['port'])
            self.assertEqual('', settings['database']['password'])
            self.assertEqual('RIVET_TEST_DB_PASSWORD', settings['database']['passwordEnv'])
            self.assertIn('# [connection], [auth], [database]', path.read_text())
            # Refuse an existing world before starting a subprocess or altering data.
            (work / 'server/world').mkdir()
            with self.assertRaisesRegex(ValueError, 'new world'):
                run(work, 'revoke', 54321, 'rivet_hybrid_fixture', 25687, {})


if __name__ == '__main__':
    unittest.main()
