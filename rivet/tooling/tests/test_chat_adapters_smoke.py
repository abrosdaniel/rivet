from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import adapter_fixtures
import chat_adapters_smoke
import envelope_smoke


class ChatAdaptersSmokeTest(unittest.TestCase):
    def test_failure_marker_overrides_success_and_zero_exit_is_not_a_pass(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / 'client.log'; process = Mock(); process.poll.return_value = 0
            path.write_text('RIVET_CHAT_COMPAT_OK\nRIVET_PRIVATE_AUDIENCE_FAILED\n')
            with self.assertRaisesRegex(RuntimeError, 'failed'):
                chat_adapters_smoke.wait_for(process, path, 'RIVET_CHAT_COMPAT_OK', 1)
            path.write_text('zero exit only\n')
            with self.assertRaisesRegex(RuntimeError, 'exited'):
                chat_adapters_smoke.wait_for(process, path, 'RIVET_CHAT_COMPAT_OK', 1)

    def test_pins_include_external_and_embedded_dependencies(self):
        manifest = adapter_fixtures.read_manifest(Path(chat_adapters_smoke.__file__).with_name('fixtures') / 'brewin.json')
        self.assertEqual({'brewin-and-chewin', 'farmers-delight'}, {item['id'] for item in manifest['fixtures']})
        brewin = next(item for item in manifest['fixtures'] if item['id'] == 'brewin-and-chewin')
        self.assertEqual('4.5.0+1.21.1-neoforge', brewin['version'])
        self.assertTrue(any(item['identifier']['artifact'] == 'greenhouseconfig' for item in brewin['embeddedDependencies']))
        self.assertEqual('0.8.1', envelope_smoke.FIXTURE['version'])
        self.assertEqual(['server'], envelope_smoke.FIXTURE['sides'])


if __name__ == '__main__':
    unittest.main()
