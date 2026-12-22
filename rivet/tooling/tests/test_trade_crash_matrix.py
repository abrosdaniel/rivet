import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import trade_crash_matrix as matrix


class TradeCrashMatrix(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.work = self.root / 'cases'
        runtime = self.root / 'runtime'; runtime.mkdir()
        self.manifest = dict(schema=2, inputs='fixture', commit='fixture', system='Linux', machine='x86_64')
        (runtime / 'runtime.json').write_text(json.dumps(self.manifest))
        self.env = dict(RIVET_TEST_RUNTIME=str(runtime))

    def test_four_shards_cover_all_23_distinct_boundaries_once(self):
        flat = [case for shard in matrix.SHARDS for case in shard]
        self.assertEqual(23, len(flat))
        self.assertEqual(23, len(set(flat)))
        self.assertEqual(set(matrix.CASES), set(flat))
        self.assertEqual([6, 6, 6, 5], [len(shard) for shard in matrix.SHARDS])
        for fault in ('serialize', 'write', 'sync', 'after-write', 'after-sync', 'autosave',
                      'uuid', 'marker', 'chunk', 'join-uuid', 'join-marker', 'join-items'):
            self.assertIn(('drop', ('--fault', fault)), matrix.CASES.values())
        self.assertEqual(('drag', ('--fault', 'sync')), matrix.CASES['drag_sync'])
        for boundary in ('before', 'after', 'player-save'):
            self.assertIn(('drop', ('--pickup', boundary)), matrix.CASES.values())
            self.assertIn(('drop', ('--pickup', boundary, '--vanilla')), matrix.CASES.values())

    def test_database_names_are_bounded_and_reject_external_names(self):
        names = [matrix.database('rivet_trade_crash_ci', case) for case in matrix.CASES]
        self.assertEqual(len(names), len(set(names)))
        for name in names:
            self.assertLessEqual(len(name), 63)
            self.assertRegex(name, '^rivet_trade_crash_[a-z0-9_]+$')
        for unsafe in ('postgres', 'rivet_test', 'rivet_trade_crash_; DROP', 'rivet_trade_crash_' + 'a' * 21):
            with self.assertRaises(ValueError):
                matrix.database(unsafe, 'drop')

    def test_missing_or_mismatched_runtime_cannot_start_or_create_work(self):
        with patch.object(matrix.subprocess, 'run') as process:
            with self.assertRaisesRegex(ValueError, 'prepared runtime'):
                matrix.run(self.root, self.work, '0', 'rivet_trade_crash_ci', 5432, {})
            with patch.object(matrix, 'identity', return_value={}), self.assertRaisesRegex(ValueError, 'match'):
                matrix.run(self.root, self.work, '0', 'rivet_trade_crash_ci', 5432, self.env)
            process.assert_not_called()
        self.assertFalse(self.work.exists())

    def fake_case(self, command, *, env, stdout, stderr):
        target = Path(command[2])
        if '--prepare-only' in command:
            target.mkdir(); (target / 'crash-fixture.json').write_text('{}')
        else:
            (target / 'kill-proof.json').write_text(json.dumps(dict(exitCode=-9)))
            stdout.write('RIVET_TRADE_CRASH_OK drop fault=None storage=v2\n'); stdout.flush()
        return type('Result', (), {'returncode': 0})()

    def test_shard_requires_every_completion_and_actual_sigkill_proof(self):
        with patch.object(matrix, 'identity', return_value=self.manifest), patch.object(matrix.subprocess, 'run', side_effect=self.fake_case) as process:
            matrix.run(self.root, self.work, '3', 'rivet_trade_crash_ci', 5432, self.env)
        self.assertEqual(10, process.call_count)
        self.assertTrue(all('--prepare-only' in call.args[0] for call in process.call_args_list[:5]))
        self.assertTrue(all('--prepared' in call.args[0] for call in process.call_args_list[5:]))
        result = json.loads((self.work / 'matrix-metrics.json').read_text())
        self.assertEqual('passed', result['status'])
        self.assertEqual(list(matrix.SHARDS[3]), [row['case'] for row in result['cases']])
        self.assertTrue(all(row['status'] == 'passed' for row in result['cases']))
        self.assertTrue(all('--storage-v2' not in call.args[0] for call in process.call_args_list))

    def test_failure_cannot_be_reported_as_a_short_successful_shard(self):
        def failed(command, **kwargs):
            if '--prepare-only' in command:
                return self.fake_case(command, **kwargs)
            return type('Result', (), {'returncode': 1})()
        with patch.object(matrix, 'identity', return_value=self.manifest), patch.object(matrix.subprocess, 'run', side_effect=failed) as process:
            with self.assertRaisesRegex(RuntimeError, 'failed'):
                matrix.run(self.root, self.work, '0', 'rivet_trade_crash_ci', 5432, self.env)
        result = json.loads((self.work / 'matrix-metrics.json').read_text())
        self.assertEqual('failed', result['status'])
        self.assertEqual(1, len(result['cases']))
        self.assertEqual(7, process.call_count)

    def test_graceful_exit_cannot_substitute_for_an_actual_kill(self):
        def graceful(command, **kwargs):
            value = self.fake_case(command, **kwargs)
            if '--prepare-only' not in command:
                (Path(command[2]) / 'kill-proof.json').write_text('{"exitCode":0}')
            return value
        with patch.object(matrix, 'identity', return_value=self.manifest), patch.object(matrix.subprocess, 'run', side_effect=graceful):
            with self.assertRaisesRegex(RuntimeError, 'SIGKILL'):
                matrix.run(self.root, self.work, '0', 'rivet_trade_crash_ci', 5432, self.env)
        self.assertEqual('failed', json.loads((self.work / 'matrix-metrics.json').read_text())['status'])

    def test_prepare_only_freezes_all_cases_and_later_executes_the_same_runtime(self):
        with patch.object(matrix, 'identity', return_value=self.manifest), patch.object(matrix.subprocess, 'run', side_effect=self.fake_case) as process:
            matrix.run(self.root, self.work, '3', 'rivet_trade_crash_ci', 5432, self.env, prepare_only=True)
        self.assertEqual(5, process.call_count)
        self.assertTrue(all('--prepare-only' in call.args[0] for call in process.call_args_list))
        self.assertEqual('prepared', json.loads((self.work / 'matrix-metrics.json').read_text())['status'])
        with patch.object(matrix, 'identity', return_value=self.manifest), patch.object(matrix.subprocess, 'run', side_effect=self.fake_case) as process:
            matrix.run(self.root, self.work, '3', 'rivet_trade_crash_ci', 5432, self.env, prepared=True)
        self.assertEqual(5, process.call_count)
        self.assertTrue(all('--prepared' in call.args[0] for call in process.call_args_list))
        self.assertEqual('passed', json.loads((self.work / 'matrix-metrics.json').read_text())['status'])

    def test_frozen_matrix_rejects_changed_database_runtime_or_incomplete_cases(self):
        with patch.object(matrix, 'identity', return_value=self.manifest), patch.object(matrix.subprocess, 'run', side_effect=self.fake_case):
            matrix.run(self.root, self.work, '3', 'rivet_trade_crash_ci', 5432, self.env, prepare_only=True)
        with patch.object(matrix, 'identity', return_value=self.manifest), patch.object(matrix.subprocess, 'run') as process:
            with self.assertRaisesRegex(ValueError, 'identity differs'):
                matrix.run(self.root, self.work, '3', 'rivet_trade_crash_changed', 5432, self.env, prepared=True)
            (Path(self.env['RIVET_TEST_RUNTIME']) / 'runtime.json').write_text(json.dumps(dict(self.manifest, inputs='other')))
            with self.assertRaisesRegex(ValueError, 'checkout/platform'):
                matrix.run(self.root, self.work, '3', 'rivet_trade_crash_ci', 5432, self.env, prepared=True)
            (Path(self.env['RIVET_TEST_RUNTIME']) / 'runtime.json').write_text(json.dumps(self.manifest))
            (self.work / matrix.SHARDS[3][0] / 'crash-fixture.json').unlink()
            with self.assertRaisesRegex(ValueError, 'incomplete'):
                matrix.run(self.root, self.work, '3', 'rivet_trade_crash_ci', 5432, self.env, prepared=True)
            process.assert_not_called()

    def test_prepared_matrix_also_rejects_changes_to_the_current_checkout(self):
        with patch.object(matrix, 'identity', return_value=self.manifest), patch.object(matrix.subprocess, 'run', side_effect=self.fake_case):
            matrix.run(self.root, self.work, '3', 'rivet_trade_crash_ci', 5432, self.env, prepare_only=True)
        with patch.object(matrix, 'identity', return_value=dict(self.manifest, inputs='changed')), patch.object(matrix.subprocess, 'run') as process:
            with self.assertRaisesRegex(ValueError, 'checkout/platform'):
                matrix.run(self.root, self.work, '3', 'rivet_trade_crash_ci', 5432, self.env, prepared=True)
            process.assert_not_called()
