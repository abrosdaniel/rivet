import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import adapter_fixtures
import indexor_smoke


class IndexorSmokeTest(unittest.TestCase):
    def test_reference_distinguishes_publisher_version_from_embedded_metadata(self):
        manifest = adapter_fixtures.read_manifest(Path(indexor_smoke.__file__).with_name('fixtures') / 'indexor.json')
        self.assertEqual(4, len(manifest['fixtures']))
        indexor = next(item for item in manifest['fixtures'] if item['id'] == 'indexor')
        self.assertEqual('1.0.3', indexor['version']); self.assertEqual('1.0.0', indexor['embeddedVersion'])
        self.assertEqual(6, indexor['pinnedClassHashes']); self.assertEqual(['server'], indexor['sides'])

    def test_marker_cannot_hide_failed_fixture(self):
        with tempfile.TemporaryDirectory() as temp:
            log = Path(temp) / 'server.log'; process = Mock(); process.poll.return_value = 0
            log.write_text('RIVET_INDEXOR_CLIENT_OK\nRIVET_INDEXOR_FAILED\n')
            with self.assertRaisesRegex(RuntimeError, 'failed'): indexor_smoke.wait_for(process, log, 'RIVET_INDEXOR_CLIENT_OK', 1)
            log.write_text('Process returned zero without completion\n')
            with self.assertRaisesRegex(RuntimeError, 'exited'): indexor_smoke.wait_for(process, log, 'RIVET_INDEXOR_CLIENT_OK', 1)
            log.write_text('RIVET_INDEXOR_CLIENT_OK\n'); indexor_smoke.wait_for(process, log, 'RIVET_INDEXOR_CLIENT_OK', 1)


if __name__ == '__main__': unittest.main()
