"""Exercise restore orchestration with real file manifests and isolated process doubles."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import tomllib
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import backup_restore_smoke as smoke

ROOT = Path(__file__).resolve().parents[3]


class FakePostgres:
    host, port, user = '127.0.0.1', 55432, 'rivet_test'

    def __init__(self):
        self.calls = []
        self.mismatch = False

    def factors_required(self, database):
        return True

    def run(self, tool, *options, **kwargs):
        self.calls.append((tool, options))
        if tool == 'pg_dump':
            kwargs['stdout'].write(b'PGDMP synthetic fixture')
        if tool == 'psql':
            database = options[options.index('--dbname') + 1]
            digest = 'b' if self.mismatch and database.startswith('rivet_restore_') else 'a'
            return subprocess.CompletedProcess([], 0, '\n'.join(name + '|1|' + digest * 32
                for name in (*smoke.AUTH_TABLES, 'identity')) + '\n')
        return subprocess.CompletedProcess([], 0)


class BackupRestoreSmokeTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.work = self.root / 'rehearsal'
        self.args = argparse.Namespace(work=self.work, host='127.0.0.1', database_port=55432,
                                       user='rivet_test', container=None, game_port=25592)
        self.pg = FakePostgres()
        self.phases = []
        self.rejections = []

    def rejected_startup(self, work, server, env, name, reason):
        self.rejections.append(name)
        self.assertEqual('fixture-secret', env['RIVET_RESTORE_DB_PASSWORD'])
        if name == 'wrong-factor':
            key = (server / 'rivet/auth-factors.key').read_bytes()
            self.assertEqual(32, len(key))
            self.assertNotEqual(bytes(range(32)), key)
        else:
            relative = 'rivet/auth-identity.p12' if name == 'missing-identity' else 'rivet/auth-factors.key'
            self.assertFalse((server / relative).exists())

    def phase(self, work, server, phase, env, port):
        self.phases.append((phase, server, work / 'client', port))
        self.assertEqual(25592, port)
        if phase == 'seed':
            for name, content in {
                'world/level.dat': b'native world fixture',
                'world/playerdata/player.dat': b'UUID inventory components',
                'world/region/r.0.0.mca': b'barrel block entity',
                'rivet/auth-factors.key': bytes(range(32)),
                'rivet/auth-identity.p12': b'synthetic private identity bytes',
            }.items():
                path = server / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(content)
            (work / 'client/tls-pin.fixture').write_bytes(b'original pin')
        else:
            self.assertEqual([value[0] for value in smoke.KEY_FAILURES], self.rejections)
            self.assertEqual(bytes(range(32)), (server / 'rivet/auth-factors.key').read_bytes())
            self.assertEqual(b'original pin', (work / 'client/tls-pin.fixture').read_bytes())
            config = tomllib.loads((server / 'config/rivet-server.toml').read_text())
            self.assertTrue(config['database']['database'].startswith('rivet_restore_'))
            self.assertEqual('RIVET_RESTORE_DB_PASSWORD', config['database']['passwordEnv'])
            self.assertEqual('fixture-secret', env['RIVET_RESTORE_DB_PASSWORD'])
            self.assertEqual('base', config['auth']['mode'])
            self.assertFalse(config['pack']['enabled'])
            self.assertIn('server-port=25592\n', (server / 'server.properties').read_text())
        return 100.0

    def context(self, phases=None):
        stack = ExitStack()
        stack.enter_context(patch.dict(os.environ, RIVET_TEST_DB_PASSWORD='fixture-secret'))
        stack.enter_context(patch.object(smoke, 'LocalPostgres', return_value=self.pg))
        stack.enter_context(patch.object(smoke, 'build_or_restore'))
        stack.enter_context(patch.object(smoke, 'run_phase', side_effect=phases or self.phase))
        stack.enter_context(patch.object(smoke, 'run_rejected_startup', side_effect=self.rejected_startup))
        self.wait = stack.enter_context(patch.object(smoke, 'next_totp_step'))
        return stack

    def test_full_rehearsal_uses_real_backup_restore_and_same_client_address(self):
        # Root may restore an immutable runtime before this runner owns its targets.
        (self.work / 'build').mkdir(parents=True)
        with self.context(), patch.object(smoke, 'prepare', wraps=smoke.prepare) as prepare:
            result = smoke.run(self.args, ROOT)
        prepare.assert_called_once()
        self.wait.assert_called_once_with(100.0)
        self.assertEqual(['seed', 'verify'], [value[0] for value in self.phases])
        self.assertEqual(self.phases[0][2:], self.phases[1][2:])
        self.assertNotEqual(self.phases[0][1], self.phases[1][1])
        self.assertEqual('passed', result['status'])
        self.assertTrue(result['checks']['sourceUnchanged'])
        self.assertEqual(2, result['checks']['sensitiveFilesVerified'])
        self.assertEqual(3, len(result['checks']['rejectedKeyStartups']))
        for path in (self.work / 'restore-key-recovery').iterdir():
            self.assertEqual(0o600, path.stat().st_mode & 0o777)
        self.assertTrue((self.work / 'backup/database.dump').exists())
        self.assertTrue((self.work / 'server/world/level.dat').exists())
        self.assertEqual(['createdb', 'createdb'], [tool for tool, _ in self.pg.calls if tool == 'createdb'])
        self.assertNotIn('dropdb', [tool for tool, _ in self.pg.calls])
        report = (self.work / 'backup-restore-report.json').read_text()
        for private in ('fixture-secret', 'synthetic private', 'a' * 32, 'password', 'sha256'):
            self.assertNotIn(private, report)

    def test_changed_factor_key_aborts_before_restored_login_and_keeps_evidence(self):
        restore = smoke.backup.restore
        def corrupt(*args):
            result = restore(*args)
            (args[1] / 'rivet/auth-factors.key').write_bytes(b'x' * 32)
            return result
        with self.context(), patch.object(smoke.backup, 'restore', side_effect=corrupt):
            with self.assertRaisesRegex(RuntimeError, 'during restore'):
                smoke.run(self.args, ROOT)
        self.assertEqual(['seed'], [value[0] for value in self.phases])
        self.assertTrue((self.work / 'backup/database.dump').exists())
        self.assertTrue((self.work / 'restored-server/rivet/auth-factors.key').exists())
        self.assertEqual(bytes(range(32)), (self.work / 'server/rivet/auth-factors.key').read_bytes())
        self.assertNotIn('dropdb', [tool for tool, _ in self.pg.calls])
        self.assertEqual('failed', json.loads((self.work / 'backup-restore-report.json').read_text())['status'])

    def test_database_difference_aborts_before_launch_without_persisting_hashes(self):
        self.pg.mismatch = True
        with self.context(), self.assertRaisesRegex(RuntimeError, 'during restore'):
            smoke.run(self.args, ROOT)
        self.assertEqual(['seed'], [value[0] for value in self.phases])
        self.assertNotIn('b' * 32, (self.work / 'backup-restore-report.json').read_text())
        self.assertTrue((self.work / 'restored-server').exists())

    def test_restore_cannot_silently_replace_original_auth_configuration(self):
        restore = smoke.backup.restore
        def corrupt(*args):
            result = restore(*args)
            path = args[1] / 'config/rivet-server.toml'
            path.write_text(path.read_text().replace('mode = "base"', 'mode = "none"'))
            return result
        with self.context(), patch.object(smoke.backup, 'restore', side_effect=corrupt):
            with self.assertRaisesRegex(RuntimeError, 'during restore'):
                smoke.run(self.args, ROOT)
        self.assertEqual(['seed'], [value[0] for value in self.phases])
        source = tomllib.loads((self.work / 'server/config/rivet-server.toml').read_text())
        self.assertEqual('base', source['auth']['mode'])

    def test_regenerated_missing_key_aborts_without_login_and_restores_original(self):
        def regenerate(work, server, env, name, reason):
            self.assertEqual('missing-factor', name)
            (server / 'rivet/auth-factors.key').write_bytes(b'x' * 32)
        with self.context(), patch.object(smoke, 'run_rejected_startup', side_effect=regenerate):
            with self.assertRaisesRegex(RuntimeError, 'during rejected-key-startups'):
                smoke.run(self.args, ROOT)
        self.assertEqual(['seed'], [value[0] for value in self.phases])
        for location in ('restored-server/rivet', 'restore-key-recovery'):
            self.assertEqual(bytes(range(32)), (self.work / location / 'auth-factors.key').read_bytes())

    def test_fault_process_failure_restores_key_and_preserves_recovery(self):
        with self.context(), patch.object(smoke, 'run_rejected_startup', side_effect=RuntimeError('wrong failure')):
            with self.assertRaisesRegex(RuntimeError, 'during rejected-key-startups'):
                smoke.run(self.args, ROOT)
        self.assertEqual(['seed'], [value[0] for value in self.phases])
        self.assertEqual(bytes(range(32)), (self.work / 'restored-server/rivet/auth-factors.key').read_bytes())
        self.assertEqual(0o700, (self.work / 'restore-key-recovery').stat().st_mode & 0o777)

    def test_fault_startup_cannot_mutate_existing_auth_rows(self):
        def changed(*args):
            self.rejected_startup(*args)
            self.pg.mismatch = True
        with self.context(), patch.object(smoke, 'run_rejected_startup', side_effect=changed):
            with self.assertRaisesRegex(RuntimeError, 'during rejected-key-startups'):
                smoke.run(self.args, ROOT)
        self.assertEqual(['seed'], [value[0] for value in self.phases])
        self.assertEqual(bytes(range(32)), (self.work / 'restored-server/rivet/auth-factors.key').read_bytes())

    def test_source_mutation_during_verification_is_detected(self):
        def phase(*args):
            result = self.phase(*args)
            if args[2] == 'verify':
                (self.work / 'server/world/level.dat').write_bytes(b'unexpected writer')
            return result
        with self.context(phase), self.assertRaisesRegex(RuntimeError, 'during restored-login'):
            smoke.run(self.args, ROOT)
        self.assertTrue((self.work / 'backup/server/world/level.dat').exists())
        self.assertEqual('failed', json.loads((self.work / 'backup-restore-report.json').read_text())['status'])

    def test_failed_seed_never_creates_a_backup_and_error_payload_is_redacted(self):
        def failed(*args):
            raise RuntimeError('fixture-secret PRIVATE SQL ROW')
        with self.context(failed), self.assertRaises(RuntimeError) as caught:
            smoke.run(self.args, ROOT)
        self.assertNotIn('fixture-secret', str(caught.exception))
        self.assertNotIn('PRIVATE SQL ROW', str(caught.exception))
        self.assertFalse((self.work / 'backup').exists())
        self.assertNotIn('PRIVATE SQL ROW', (self.work / 'backup-restore-report.json').read_text())

    def test_targets_and_connections_are_validated_before_creation(self):
        with self.context():
            self.args.host = 'production.example'
            with self.assertRaisesRegex(ValueError, 'loopback'):
                smoke.run(self.args, ROOT)
            self.args.host = '127.0.0.1'
            self.work.mkdir()
            (self.work / 'server').mkdir()
            with self.assertRaisesRegex(ValueError, 'new targets'):
                smoke.run(self.args, ROOT)
        self.assertEqual([], self.pg.calls)

    def test_unavailable_local_port_leaves_a_redacted_report_without_creating_databases(self):
        self.args.game_port = 0
        with self.context(), patch.object(smoke, 'free_port', side_effect=PermissionError('private detail')):
            with self.assertRaisesRegex(RuntimeError, 'during prepare'):
                smoke.run(self.args, ROOT)
        self.assertEqual([], self.pg.calls)
        report = (self.work / 'backup-restore-report.json').read_text()
        self.assertNotIn('private detail', report)
        self.assertEqual('PermissionError', json.loads(report)['failureType'])

    def test_markers_require_real_completion_and_reject_failure_even_with_success(self):
        log = self.root / 'client.log'
        for content in ('', 'RIVET_BACKUP_RESTORE_OK_suffix',
                        'RIVET_BACKUP_RESTORE_OK\nRIVET_BACKUP_RESTORE_SERVER_FAILED world PRIVATE ROW'):
            log.write_text(content)
            with self.assertRaises(RuntimeError) as caught:
                smoke.require_marker(log, 'RIVET_BACKUP_RESTORE_OK')
            self.assertNotIn('PRIVATE ROW', str(caught.exception))
        log.write_text('RIVET_BACKUP_RESTORE_OK: checked')
        smoke.require_marker(log, 'RIVET_BACKUP_RESTORE_OK')

    def test_clean_stop_must_finish_successfully(self):
        process = Mock()
        process.poll.return_value = None
        process.wait.return_value = 0
        smoke.clean_stop(process)
        process.stdin.write.assert_called_once_with('stop\n')
        process.stdin.flush.assert_called_once()
        process.wait.assert_called_once_with(timeout=60)
        process.wait.side_effect = subprocess.TimeoutExpired('java', 60)
        with self.assertRaises(subprocess.TimeoutExpired):
            smoke.clean_stop(process)

    def test_phase_timeout_stops_only_owned_processes_and_keeps_phase_logs(self):
        self.work.mkdir()
        server, client = Mock(), Mock()
        client.wait.side_effect = subprocess.TimeoutExpired('fixture-client', 240)
        with patch.object(smoke, 'command', side_effect=lambda work, java, side: ['fixture-' + side]), \
                patch.object(smoke.subprocess, 'Popen', side_effect=[server, client]) as launch, \
                patch.object(smoke, 'wait_ready'), patch.object(smoke, 'stop') as stop:
            with self.assertRaises(subprocess.TimeoutExpired):
                smoke.run_phase(self.work, self.work / 'restored-server', 'verify',
                    {'RIVET_RESTORE_DB_PASSWORD': 'fixture-secret'}, 25592)
        self.assertEqual([client, server], [call.args[0] for call in stop.call_args_list])
        self.assertEqual(self.work / 'restored-server', launch.call_args_list[0].kwargs['cwd'])
        self.assertEqual(self.work / 'client', launch.call_args_list[1].kwargs['cwd'])
        self.assertEqual('127.0.0.1:25592', launch.call_args_list[1].kwargs['env']['RIVET_BACKUP_RESTORE_ADDRESS'])
        for name in ('server-verify.log', 'client-verify.log'):
            self.assertTrue((self.work / name).exists())

    def test_rejected_startup_requires_auth_reason_stops_server_and_never_launches_client(self):
        self.work.mkdir()
        reason = smoke.KEY_FAILURES[0][3]
        expected = 'Cannot initialize Rivet Auth; startup aborted\n' + reason + '\nStopping server\n'
        for extra in ('', 'RIVET_BACKUP_FIXTURE_READY', 'RIVET_BACKUP_WORLD_OK',
                      'RIVET_BACKUP_RESTORE_OK', 'Rivet Auth TLS fingerprint:'):
            process = Mock()
            def launch(*args, **kwargs):
                kwargs['stdout'].write(expected + extra)
                return process
            with self.subTest(extra=extra), patch.object(smoke, 'command', return_value=['server']) as command, \
                    patch.object(smoke.subprocess, 'Popen', side_effect=launch) as popen, \
                    patch.object(smoke, 'stop') as stop:
                if extra:
                    with self.assertRaises(RuntimeError):
                        smoke.run_rejected_startup(self.work, self.work / 'restored-server', {}, 'missing-factor', reason)
                else:
                    smoke.run_rejected_startup(self.work, self.work / 'restored-server', {}, 'missing-factor', reason)
                command.assert_called_once_with(self.work, 'java', 'server')
                popen.assert_called_once()
                process.wait.assert_called_once_with(timeout=120)
                stop.assert_called_once_with(process)
        extra = ''
        with patch.object(smoke, 'command', return_value=['server']), \
                patch.object(smoke.subprocess, 'Popen', side_effect=launch), patch.object(smoke, 'stop'):
            with self.assertRaises(RuntimeError):
                smoke.run_rejected_startup(self.work, self.work / 'restored-server', {}, 'wrong-factor', smoke.KEY_FAILURES[1][3])

    def test_totp_wait_is_measured_after_seed_login_without_negative_sleep(self):
        now = [100.0]
        def sleep(seconds):
            self.assertGreater(seconds, 0)
            self.assertLessEqual(seconds, 1)
            now[0] += seconds
        with patch.object(smoke.time, 'monotonic', side_effect=lambda: now[0]), patch.object(smoke.time, 'sleep', side_effect=sleep):
            smoke.next_totp_step(100.0)
        self.assertGreaterEqual(now[0], 130.1)

    def test_postgres_tools_receive_only_fixture_password_and_optional_container(self):
        pg = smoke.LocalPostgres('127.0.0.1', 5432, 'rivet_test', 'test-postgres',
                                {'RIVET_TEST_DB_PASSWORD': 'fixture-secret', 'PGPASSWORD': 'unrelated'})
        with patch.object(smoke.backup.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)) as run:
            pg.run('createdb', '--maintenance-db=postgres', 'rivet_backup_example')
        call = run.call_args
        self.assertEqual('fixture-secret', call.kwargs['env']['PGPASSWORD'])
        self.assertEqual(['docker', 'exec', '-i', '-e', 'PGPASSWORD', 'test-postgres'], call.args[0][:6])
        self.assertNotIn('fixture-secret', call.args[0])


if __name__ == '__main__':
    unittest.main()
