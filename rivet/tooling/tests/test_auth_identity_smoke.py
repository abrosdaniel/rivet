from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from auth_identity_smoke import verify_rejected


class AuthIdentitySmokeTest(unittest.TestCase):
    def test_startup_must_stop_before_ready_and_match_identity_failure(self):
        reason = 'Rivet Auth identity is missing.'
        rejected = 'Done (1s)\nCannot initialize Rivet Auth; startup aborted\n' + reason + '\nStopping server'
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / 'startup.log'; path.write_text(rejected)
            verify_rejected(path, reason)
            for text in (rejected + '\nRivet adapters:', rejected + '\nRIVET_ENVELOPE_OK',
                         rejected + '\nRivet Auth TLS fingerprint:',
                         reason, 'Different startup error', ''):
                path.write_text(text)
                with self.assertRaises(RuntimeError):
                    verify_rejected(path, reason)


if __name__ == '__main__':
    unittest.main()
