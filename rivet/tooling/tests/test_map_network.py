import importlib.util
from pathlib import Path
import sys
import tempfile
import tomllib
import unittest
import subprocess
from unittest.mock import Mock, patch

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
spec = importlib.util.spec_from_file_location('map_network', TOOLS / 'map_network.py')
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

class MapNetwork(unittest.TestCase):
    def test_only_new_actions_profiles_skip_the_splash(self):
        for actions, existing in [('true', False), ('true', True), ('false', False)]:
            with self.subTest(actions=actions, existing=existing), tempfile.TemporaryDirectory() as directory:
                work = Path(directory)
                config = work / 'client/config/fml.toml'
                if existing:
                    config.parent.mkdir(parents=True)
                    config.write_text('earlyWindowControl = true\n')
                with patch.dict(m.os.environ, GITHUB_ACTIONS=actions):
                    m.prepare(TOOLS.parents[1], work, 5432, 'rivet_test', 25579)
                if actions == 'false':
                    self.assertFalse(config.exists())
                else:
                    self.assertEqual(config.read_text(), 'earlyWindowControl = ' + str(existing).lower() + '\n')


    def test_server_shutdown_uses_console_and_requires_zero_exit(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'server.log'
            for code in (0, 7):
                log.write_text('RIVET_REALTIME_OK\n')
                child = subprocess.Popen([sys.executable, '-c',
                    'import sys; assert input() == "stop"; sys.exit(' + str(code) + ')'],
                    stdin=subprocess.PIPE, text=True)
                if code == 0:
                    m.stop_server(child, log, timeout=5)
                else:
                    with self.assertRaisesRegex(RuntimeError, 'shutdown exited with 7'):
                        m.stop_server(child, log, timeout=5)
                self.assertEqual(code, child.returncode)
                self.assertTrue(child.stdin.closed)

    def test_stalled_shutdown_forces_cleanup_but_never_counts_as_success(self):
        child = Mock()
        child.poll.return_value = None
        child.wait.side_effect = [subprocess.TimeoutExpired('server', 35),
                                  subprocess.TimeoutExpired('server', 5), -9]
        with self.assertRaisesRegex(RuntimeError, 'did not stop within 35 seconds'):
            m.stop_server(child, Path('server.log'))
        child.stdin.write.assert_called_once_with('stop\n')
        child.terminate.assert_called_once()
        child.kill.assert_called_once()
        self.assertEqual([35, 5, 5], [call.kwargs['timeout'] for call in child.wait.call_args_list])

    def test_shutdown_dump_is_bounded_and_preserves_timeout(self):
        with tempfile.TemporaryDirectory() as directory:
            child = Mock(pid=235)
            child.poll.return_value = None
            child.wait.side_effect = [subprocess.TimeoutExpired("java", 35), 0]
            with patch.object(m.subprocess, "run", side_effect=subprocess.TimeoutExpired("jcmd", 3)) as run:
                with self.assertRaisesRegex(RuntimeError, "within 35 seconds"):
                    m.stop_server(child, Path(directory) / "server.log")
                self.assertEqual(["235", "Thread.print"], run.call_args.args[0][1:])
                self.assertEqual(3, run.call_args.kwargs["timeout"])
            child.terminate.assert_called_once()

    def test_shutdown_failure_marker_is_not_hidden_by_client_success(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'server.log'
            log.write_text('RIVET_REALTIME_OK\nRIVET_NOTIFICATIONS_SERVER_FAILED\n')
            child = Mock()
            child.poll.return_value = 0
            child.wait.return_value = 0
            with self.assertRaisesRegex(RuntimeError, 'failed during execution or shutdown'):
                m.stop_server(child, log)
            child.terminate.assert_not_called()

    def test_destructive_diagnostics_is_last_in_every_selected_suite(self):
        self.assertEqual('diagnostics', m.SCENARIOS[-1][0])
        for names in m.SUITES.values():
            if 'diagnostics' in names:
                self.assertEqual('diagnostics', names[-1])

    def test_failure_cannot_be_hidden_by_success_marker(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'run.log'
            for text in ('', 'RIVET_MAP_PERMISSION_FAILED\nRIVET_MAP_PERMISSION_OK'):
                log.write_text(text)
                with self.assertRaises(RuntimeError):
                    m.verify(log, 'RIVET_MAP_PERMISSION_OK')
            log.write_text('RIVET_MAP_PERMISSION_OK')
            m.verify(log, 'RIVET_MAP_PERMISSION_OK')

    def test_failure_reports_original_exception(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / 'run.log'
            log.write_text('RIVET_ROLE_NETWORK_FAILED phase=20\nAssertionError: Missing entry\n' + 'shutdown\n' * 100)
            with self.assertRaisesRegex(RuntimeError, 'AssertionError: Missing entry'):
                m.verify(log, 'RIVET_ROLE_NETWORK_OK')
            log.write_text('Startup failed: missing library')
            with self.assertRaisesRegex(RuntimeError, 'Startup failed: missing library'):
                m.verify(log, 'RIVET_ROLE_NETWORK_OK')

    def test_isolated_configuration_and_non_operator_guest(self):
        import json
        root = TOOLS.parents[1]
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            m.prepare(root, work, 15439, 'rivet_isolated', 25580)
            config = tomllib.loads((work / 'server/config/rivet-server.toml').read_text())
            self.assertEqual('rivet_isolated', config['database']['database'])
            self.assertEqual(15439, config['database']['port'])
            self.assertEqual('', config['database']['password'])
            ops = json.loads((work / 'server/ops.json').read_text())
            # Realtime has a separate identity so its notices cannot contaminate
            # the following map overlay/pixel checks. Only these fixtures are OP.
            self.assertEqual(['RivetMapTest', 'RivetDataTest', 'RivetRetention', 'RivetNoticeApi'], [p['name'] for p in ops])
            import hashlib
            import uuid
            for operator in ops:
                identity = uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + operator['name']).encode()).digest(), version=3)
                self.assertEqual(str(identity), operator['uuid'])
                self.assertEqual(4, operator['level'])
            realtime = next(s for s in m.SCENARIOS if s[0] == 'realtime')
            self.assertEqual('RivetDataTest', realtime[2])
            self.assertNotIn(realtime[2], [s[2] for s in m.SCENARIOS if s[0] != 'realtime'])
            retention = next(s for s in m.SCENARIOS if s[0] == 'retention')
            self.assertEqual('RivetRetention', retention[2])
            self.assertNotIn(retention[2], [s[2] for s in m.SCENARIOS if s[0] != 'retention'])
            api = next(s for s in m.SCENARIOS if s[0] == 'notification-api')
            self.assertEqual('RivetNoticeApi', api[2])
            self.assertNotIn(api[2], [s[2] for s in m.SCENARIOS if s[0] != 'notification-api'])
            for scenario in m.SCENARIOS:
                self.assertRegex(scenario[2], r'^[A-Za-z0-9_]{1,16}$')
            self.assertNotIn('RivetMapGuest', (work / 'server/ops.json').read_text())

    def test_notification_http_fixture_enables_only_loopback_and_keeps_other_sections(self):
        root = TOOLS.parents[1]
        with tempfile.TemporaryDirectory() as directory:
            config = Path(directory) / 'server.toml'
            config.write_text((root / 'rivet/core/src/main/resources/rivet-server.toml').read_text())
            before = tomllib.loads(config.read_text())
            m.notification_api_configuration(config, 24477)
            after = tomllib.loads(config.read_text())
            expected = before['api']['http'] | dict(enabled=True, bind='127.0.0.1', port=24477)
            self.assertEqual(expected, after['api']['http'])
            before['api']['http'] = expected
            self.assertEqual(before, after)
            for invalid in (0, 65536):
                with self.assertRaises(ValueError):
                    m.notification_api_configuration(config, invalid)
            config.write_text('[api.http]\nenabled = false\n')
            with self.assertRaisesRegex(ValueError, 'incomplete'):
                m.notification_api_configuration(config, 24477)
