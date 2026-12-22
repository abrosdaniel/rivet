import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import performance_baseline as m


class Baseline(unittest.TestCase):
    def test_bundle_measures_inner_native_compression(self):
        with tempfile.TemporaryDirectory() as tmp:
            inner = io.BytesIO()
            with zipfile.ZipFile(inner, 'w', zipfile.ZIP_DEFLATED) as archive:
                archive.writestr('io/github/humbleui/skija/linux/x64/libskija.so', b'a' * 10000)
                archive.writestr('some.class', b'b' * 500)
            bundle = Path(tmp) / 'rivet.jar'
            with zipfile.ZipFile(bundle, 'w') as archive:
                archive.writestr('rivet/game.jar', inner.getvalue())
            report = m.bundle_inventory(bundle)
            self.assertEqual(10000, report['native']['uncompressedBytes'])
            self.assertEqual(1, report['native']['files'])
            self.assertLess(report['native']['compressedBytes'], 10000)
            self.assertEqual(m.digest(bundle), report['sha256'])

    def test_warmup_excluded_and_all_samples_recorded(self):
        with patch.object(m.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)) as run:
            with patch.object(m.time, 'perf_counter', side_effect=[0, 100, 100, 102, 102, 105, 105, 109]):
                result = m.measure(['java', '-version'], 3, 1, 60, Path('.'))
        self.assertTrue(result['valid'])
        self.assertEqual(3, result['summary']['medianSeconds'])
        self.assertEqual(4, run.call_count)

    def test_failed_or_timed_out_run_is_not_a_successful_baseline(self):
        for side_effect in ([subprocess.CompletedProcess([], 0), subprocess.CompletedProcess([], 2)],
                            subprocess.TimeoutExpired('java', 1)):
            with self.subTest(side_effect=side_effect), patch.object(m.subprocess, 'run', side_effect=side_effect):
                result = m.measure(['java'], 3, 0, 1, Path('.'))
                self.assertFalse(result['valid'])
                self.assertIsNone(result['summary'])
                self.assertNotEqual(0, result['runs'][-1]['exitCode'])

    def test_refuses_single_lucky_run(self):
        with self.assertRaises(ValueError):
            m.measure(['java'], 1, 0, 1, Path('.'))
