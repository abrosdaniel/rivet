import sys
import tomllib
from pathlib import Path
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import shutdown_network


class ShutdownConfiguration(unittest.TestCase):
    def test_scopes_enable_their_actual_modules_in_the_real_template(self):
        root = Path(__file__).resolve().parents[3]
        template = (root / 'rivet/core/src/main/resources/rivet-server.toml').read_text()
        for scope in ('data', 'modules', 'storage'):
            with self.subTest(scope=scope):
                config = tomllib.loads(shutdown_network.configure(template, scope, 28765))
                self.assertEqual(scope == 'storage', config['pack']['enabled'])
                self.assertEqual(scope == 'storage', config['api']['terrain']['enabled'])
                self.assertEqual('base' if scope == 'modules' else 'false', config['auth']['mode'])
                self.assertEqual(28765, config['pack']['network']['port'])
                self.assertEqual(20, config['pack']['downloads']['totalMiB'])

    def test_template_drift_fails_instead_of_disabling_the_tested_module(self):
        with self.assertRaisesRegex(ValueError, 'missing pack.enabled'):
            shutdown_network.configure('[pack]\nrequired = true\n[skins]\nenabled = true\n', 'storage', 28765)
