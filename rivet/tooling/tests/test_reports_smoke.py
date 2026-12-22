import sys
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock
sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import reports_smoke as reports

class ReportsSmoke(unittest.TestCase):
    def test_failure_marker_wins_over_success_and_process_exit(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'client.log';path.write_text('RIVET_REPORTS_CLIENT_FAILED\nRIVET_REPORTS_CLIENT_OK\n')
            process=Mock();process.poll.return_value=0
            with self.assertRaisesRegex(RuntimeError,'scenario failed'):
                reports.wait(process,path,'RIVET_REPORTS_CLIENT_OK',1)

    def test_exit_without_completion_is_not_success(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'client.log';path.write_text('Connected\n')
            process=Mock();process.poll.return_value=0
            with self.assertRaisesRegex(RuntimeError,'exited early'):
                reports.wait(process,path,'RIVET_REPORTS_CLIENT_OK',1)

    def test_existing_client_is_never_reused_or_overwritten(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory);(path/'client').mkdir();(path/'client/options.txt').write_text('player preferences')
            with self.assertRaisesRegex(ValueError,'new profiles'):reports.validate_work(path)
            self.assertEqual('player preferences',(path/'client/options.txt').read_text())

if __name__=='__main__':unittest.main()
