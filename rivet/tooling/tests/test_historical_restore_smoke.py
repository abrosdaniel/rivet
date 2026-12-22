"""Historical matrix preserves immutable sources and requires a real downgrade refusal."""
import argparse
from contextlib import ExitStack
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import historical_restore_smoke as history

ROOT = Path(__file__).resolve().parents[3]


class Postgres:
    host, port, user = '127.0.0.1', 55432, 'rivet_test'

    def __init__(self):
        self.databases = {}
        self.calls = []
        self.corrupt_rollback = False

    def factors_required(self, database):
        return True

    def run(self, tool, *options, **kwargs):
        self.calls.append((tool, options))
        output = ''
        if tool == 'createdb':
            name = options[-1]
            if name in self.databases:
                raise RuntimeError('Database already exists')
            self.databases[name] = {}
        elif tool == 'pg_dump':
            kwargs['stdout'].write(json.dumps(self.databases[options[-1]]).encode())
        elif tool == 'pg_restore' and '--dbname' in options:
            database = options[options.index('--dbname') + 1]
            self.databases[database] = json.loads(kwargs['stdin'].read())
            if self.corrupt_rollback and database.startswith('rivet_restore_rollback_'):
                self.databases[database]['migration']['2'] = 'b' * 64
        elif tool == 'psql':
            database = options[options.index('--dbname') + 1]
            data, sql = self.databases[database], kwargs['input']
            if 'SELECT version,checksum' in sql:
                output = '\n'.join(str(key) + '|' + value for key, value in data['migration'].items())
            elif 'pg_tables' in sql:
                output = 'auth_accounts\nauth_factors\nschema_versions'
            else:
                digest = 'b' if len(data['migration']) > 1 else 'a'
                output = '\n'.join(name + '|1|' + digest * 32 for name in ('auth_accounts', 'auth_factors', 'schema_versions'))
        return subprocess.CompletedProcess([], 0, output + '\n')


class HistoricalRestoreTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.work = self.root / 'work'
        runtime = self.root / 'runtime'; runtime.mkdir()
        (runtime / 'runtime.json').write_text(json.dumps(dict(inputs='fixture-runtime', commit='fixture-commit')))
        self.args = argparse.Namespace(work=self.work, runtime=runtime,
            old_bundle=self.root / 'old.jar', candidate_bundle=self.root / 'candidate.jar',
            host='127.0.0.1', database_port=55432, game_port=25591, user='rivet_test', container=None)
        self.args.old_bundle.write_bytes(b'old published bytes')
        self.args.candidate_bundle.write_bytes(b'candidate packaged bytes')
        common = dict(version='2.12.3', classes={}, libraries=[], startupFailures=['database startup refused'],
                      template=(ROOT / 'rivet/core/src/main/resources/rivet-server.toml').read_text())
        self.old = dict(common, path=self.args.old_bundle, sha256=history.backup.sha256(self.args.old_bundle), migrations={1: 'a' * 64}, tradeFormat='legacy')
        self.candidate = dict(common, path=self.args.candidate_bundle, sha256=history.backup.sha256(self.args.candidate_bundle), migrations={1: 'a' * 64, 2: 'b' * 64}, tradeFormat='v2')
        self.pg = Postgres()
        self.phases = []
        self.downgrade_called = False

    def restore_runtime(self, root, runtime, work):
        dev = work / 'build/mod/moddev'; dev.mkdir(parents=True)
        for side in ('server', 'client'):
            (dev / (side + 'LegacyClasspath.txt')).write_text('')

    def compile_fixture(self, work, old):
        path = work / history.FIXTURE_MOD
        path.write_bytes(b'historical fixture')
        return path

    def phase(self, work, server, selected, name, fixture_phase, port):
        self.phases.append(name)
        self.assertEqual(25591, port)
        config = history.tomllib.loads((server / 'config/rivet-server.toml').read_text())
        database = config['database']['database']
        self.assertEqual(selected['sha256'], history.backup.sha256(server / 'mods' / history.MOD))
        self.assertEqual(selected['sha256'], history.backup.sha256(work / 'client/mods' / history.MOD))
        if fixture_phase == 'seed':
            self.pg.databases[database] = dict(migration={'1': 'a' * 64})
            for relative, body in {'world/level.dat': b'old actual world', 'world/playerdata/player.dat': b'old UUID inventory',
                'rivet/auth-factors.key': bytes(range(32)), 'rivet/auth-identity.p12': b'original identity'}.items():
                path = server / relative; path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(body)
            player = '2723c94d-d28a-4de5-82ab-3c144c81b2fe'
            (server / 'world/playerdata' / (player + '.dat')).write_bytes(b'physical cursor owner and persisted legacy receipt')
            (server / 'world/rivet-history-trade.json').write_text(json.dumps(dict(
                fixture='synthetic published legacy Trade migration baseline',
                playerReceipt='0dad74a8-78af-4804-8efc-e5ebd3df0481',
                book=dict(deals={'active': {}, 'completed': {}}, cursors={player: {}}, cursorDeals={player: 'active'}))))
            (work / 'client/pin.fixture').write_bytes(b'old identity pin')
        else:
            self.assertEqual(b'old identity pin', (work / 'client/pin.fixture').read_bytes())
            self.assertEqual(b'old UUID inventory', (server / 'world/playerdata/player.dat').read_bytes())
            if name == 'candidate-upgrade':
                with (server / 'config/rivet-server.toml').open('a') as upgraded:
                    upgraded.write('\n[future_module]\nenabled = true\n')
            if name == 'candidate-restart':
                self.assertIn('future_module', config)
            if name.startswith('candidate'):
                self.pg.databases[database]['migration']['2'] = 'b' * 64
            if name == 'baseline-rollback':
                self.assertTrue(self.downgrade_called)
                self.assertEqual({'1': 'a' * 64}, self.pg.databases[database]['migration'])
        return 100.0

    def reject(self, work, server, old, database, postgres):
        self.assertEqual({'1': 'a' * 64, '2': 'b' * 64}, postgres.databases[database]['migration'])
        self.assertEqual(self.old['sha256'], history.backup.sha256(server / 'mods' / history.MOD))
        config = history.tomllib.loads((server / 'config/rivet-server.toml').read_text())
        self.assertNotIn('future_module', config)
        self.assertEqual(database, config['database']['database'])
        self.assertFalse(config['api']['http']['enabled'])
        self.downgrade_called = True
        return 3

    def context(self):
        stack = ExitStack()
        stack.enter_context(patch.dict(os.environ, RIVET_TEST_DB_PASSWORD='synthetic-private-password'))
        stack.enter_context(patch.object(history.ci_runtime, 'restore', side_effect=self.restore_runtime))
        stack.enter_context(patch.object(history, 'artifact', side_effect=[self.old, self.candidate]))
        stack.enter_context(patch.object(history, 'compile_fixture', side_effect=self.compile_fixture))
        stack.enter_context(patch.object(history.smoke, 'LocalPostgres', return_value=self.pg))
        stack.enter_context(patch.object(history, 'phase', side_effect=self.phase))
        stack.enter_context(patch.object(history, 'reject_downgrade', side_effect=self.reject))
        stack.enter_context(patch.object(history.smoke, 'next_totp_step'))
        return stack

    def test_full_matrix_restores_new_databases_and_never_rewrites_the_source(self):
        with self.context():
            report = history.run(self.args, ROOT)
        self.assertEqual('passed', report['status'])
        self.assertEqual(['historical-seed', 'candidate-upgrade', 'candidate-restart', 'baseline-rollback'], self.phases)
        self.assertEqual(4, len(set(report['databases'].values())))
        self.assertEqual(4, len([call for call in self.pg.calls if call[0] == 'createdb']))
        self.assertNotIn('dropdb', [call[0] for call in self.pg.calls])
        self.assertEqual({'1': 'a' * 64}, self.pg.databases[report['databases']['source']]['migration'])
        self.assertTrue(report['checks']['historicalSourceUnchanged'])
        self.assertEqual(1, report['checks']['historicalTradeBaseline']['physicalPlayerBaselines'])
        for check in ('candidateUpgradeTrade', 'candidateRestartTrade', 'baselineRollbackTrade'):
            self.assertTrue(report['checks'][check])
        for name in ('historical-backup', 'upgraded-backup'):
            self.assertTrue((self.work / name / 'database.dump').is_file())
        text = (self.work / 'historical-restore-report.json').read_text()
        for private in ('synthetic-private-password', 'original identity', 'a' * 32, 'b' * 32):
            self.assertNotIn(private, text)

    def test_accepted_downgrade_is_not_reported_as_successful_rollback(self):
        with self.context(), patch.object(history, 'reject_downgrade', side_effect=RuntimeError('accepted schema')):
            with self.assertRaisesRegex(RuntimeError, 'incompatible-downgrade'):
                history.run(self.args, ROOT)
        self.assertNotIn('baseline-rollback', self.phases)
        self.assertFalse((self.work / 'rollback-server').exists())
        self.assertTrue((self.work / 'historical-backup/database.dump').is_file())
        report = json.loads((self.work / 'historical-restore-report.json').read_text())
        self.assertEqual('failed', report['status'])
        self.assertNotIn('baselineRollbackAuthWorld', report['checks'])

    def test_wrong_rollback_schema_is_rejected_before_old_client_login(self):
        self.pg.corrupt_rollback = True
        with self.context(), self.assertRaisesRegex(RuntimeError, 'baseline-rollback'):
            history.run(self.args, ROOT)
        self.assertNotIn('baseline-rollback', self.phases)
        self.assertTrue((self.work / 'rollback-server').exists())

    def test_missing_physical_cursor_owner_stops_before_upgrade_and_retains_seed(self):
        def missing_player(*args):
            result = self.phase(*args)
            for file in (args[1] / 'world/playerdata').glob('*-*.dat'):
                file.unlink()
            return result
        with self.context(), patch.object(history, 'phase', side_effect=missing_player):
            with self.assertRaisesRegex(RuntimeError, 'historical-seed'):
                history.run(self.args, ROOT)
        self.assertEqual(['historical-seed'], self.phases)
        self.assertFalse((self.work / 'upgraded-server').exists())
        self.assertTrue((self.work / 'server/world/rivet-history-trade.json').is_file())
        self.assertEqual(1, len(self.pg.databases))

    def test_auth_ready_without_correct_trade_runtime_proof_never_launches_client(self):
        self.work.mkdir()
        for proof in ('', 'RIVET_HISTORY_TRADE_OK format=legacy deals=2\n'):
            process = Mock(); process.poll.return_value = None
            def launch(*args, **kwargs):
                kwargs['stdout'].write('RIVET_HISTORY_READY\nRIVET_HISTORY_ARTIFACT_OK\n' + proof)
                kwargs['stdout'].flush()
                return process
            with self.subTest(proof=proof), patch.dict(os.environ, RIVET_TEST_DB_PASSWORD='synthetic'), \
                    patch.object(history.subprocess, 'Popen', side_effect=launch) as popen, \
                    patch.object(history, 'command', return_value=['isolated-server']), \
                    patch.object(history, 'stop') as stop:
                with self.assertRaises(RuntimeError):
                    history.phase(self.work, self.work / 'server', self.candidate, 'candidate-upgrade', 'verify', 25591)
                self.assertEqual(1, popen.call_count)
                stop.assert_called_once_with(process)

    def test_changed_applied_migration_is_rejected_before_database_creation(self):
        self.candidate['migrations'][1] = 'c' * 64
        with self.context(), self.assertRaisesRegex(RuntimeError, 'during prepare'):
            history.run(self.args, ROOT)
        self.assertEqual([], self.pg.calls)

    def test_forward_schema_without_new_trade_format_is_not_a_migration_rehearsal(self):
        self.candidate['tradeFormat'] = 'legacy'
        with self.context(), self.assertRaisesRegex(RuntimeError, 'during prepare'):
            history.run(self.args, ROOT)
        self.assertEqual([], self.pg.calls)
        self.assertEqual([], self.phases)

    def test_candidate_runtime_refusal_does_not_create_a_database(self):
        with self.context(), patch.object(history.ci_runtime, 'restore', side_effect=ValueError('identity mismatch')):
            with self.assertRaisesRegex(RuntimeError, 'during prepare'):
                history.run(self.args, ROOT)
        self.assertEqual([], self.pg.calls)

    def test_packaged_classpath_removes_jarjar_dependencies_and_rejects_dev_classes(self):
        self.restore_runtime(ROOT, self.args.runtime, self.work)
        path = self.work / 'build/mod/moddev/serverLegacyClasspath.txt'
        path.write_text('/deps/HikariCP-1.jar\n/deps/minecraft.jar\n')
        history.packaged_classpaths(self.work, [dict(libraries=[Path('/released/HikariCP-1.jar')])])
        self.assertEqual('/deps/minecraft.jar\n', path.read_text())
        path.write_text('/work/core/classes/java/main\n')
        with self.assertRaisesRegex(ValueError, 'development'):
            history.packaged_classpaths(self.work, [])

    def test_database_snapshot_rejects_unexpected_names_before_constructing_sql(self):
        pg = Mock()
        pg.run.return_value = subprocess.CompletedProcess([], 0, 'auth_accounts\nsecret;DROP TABLE auth_accounts\n')
        with self.assertRaisesRegex(RuntimeError, 'table names'):
            history.database_snapshot(pg, 'rivet_history_test')
        pg.run.assert_called_once()

    def test_native_downgrade_needs_database_refusal_no_ready_and_unchanged_rows(self):
        self.restore_runtime(ROOT, self.args.runtime, self.work)
        self.old.update(game=self.args.old_bundle, libraries=[])
        baseline = {'auth_accounts': (1, 'digest')}
        for content, snapshots, accepted in (
            ('database startup refused\nStopping server', [baseline] * 3, True),
            ('database startup refused\nStopping server\nRIVET_HISTORY_READY', [baseline] * 3, False),
            ('Wrong failure\nStopping server', [baseline] * 3, False),
            ('database startup refused\nStopping server', [baseline, baseline, {'changed': (0, 'digest')}], False),
        ):
            def run(*args, **kwargs):
                self.assertEqual(self.work, kwargs['cwd'])
                kwargs['stdout'].write('RIVET_HISTORY_SCHEMA_REJECTED\n')
                return subprocess.CompletedProcess([], 0)
            process = Mock()
            def popen(*args, **kwargs):
                kwargs['stdout'].write(content)
                return process
            with self.subTest(content=content), patch.dict(os.environ, RIVET_TEST_DB_PASSWORD='synthetic-private-password'), \
                    patch.object(history, 'database_snapshot', side_effect=snapshots), \
                    patch.object(history.subprocess, 'run', side_effect=run), \
                    patch.object(history.subprocess, 'Popen', side_effect=popen) as launch, \
                    patch.object(history, 'command', return_value=['server']) as command, \
                    patch.object(history, 'stop') as stop:
                if accepted:
                    self.assertEqual(1, history.reject_downgrade(self.work, self.work / 'downgrade-server', self.old, 'rivet_restore_test', Mock()))
                else:
                    with self.assertRaises(RuntimeError):
                        history.reject_downgrade(self.work, self.work / 'downgrade-server', self.old, 'rivet_restore_test', Mock())
                launch.assert_called_once()
                self.assertEqual('server', command.call_args.args[-1])
                stop.assert_called_once_with(process)

    def synthetic_bundle(self):
        game = io.BytesIO()
        with zipfile.ZipFile(game, 'w') as jar:
            jar.writestr('META-INF/neoforge.mods.toml', '[[mods]]\nmodId="rivet"\nversion="2.12.3"\n')
            jar.writestr('rivet/migrations/001.sql', 'CREATE TABLE synthetic();')
            jar.writestr('rivet-server.toml', '[auth]\nmode="base"\n')
            for name in history.PRODUCTION_CLASSES:
                jar.writestr('dev/abros/rivet/' + name + '.class', b'synthetic-' + name.encode())
            for language in ('en_us', 'ru_ru'):
                jar.writestr('rivet/i18n/' + language + '.json', json.dumps({'rivet.core.rivet_server_startup_stopped_postgresql_is_0a9fd3a1': 'database startup refused'}))
        with zipfile.ZipFile(self.args.old_bundle, 'w') as jar:
            jar.writestr('rivet/game.jar', game.getvalue())
        return dict(version='2.12.3', sha256=history.backup.sha256(self.args.old_bundle), bytes=self.args.old_bundle.stat().st_size)

    def test_same_version_tampered_bundle_is_not_a_historical_artifact(self):
        pin = self.synthetic_bundle()
        result = history.artifact(self.args.old_bundle, self.root / 'verified', pin)
        self.assertEqual('2.12.3', result['version'])
        self.args.old_bundle.write_bytes(self.args.old_bundle.read_bytes() + b'changed')
        with self.assertRaisesRegex(ValueError, 'pinned published'):
            history.artifact(self.args.old_bundle, self.root / 'tampered', pin)

    def test_candidate_production_class_must_match_prepared_snapshot(self):
        self.synthetic_bundle()
        api = self.root / 'runtime/build/api/classes/java/main/dev/abros/rivet'
        api.mkdir(parents=True)
        (api / 'Rivet.class').write_bytes(b'synthetic-Rivet')
        classes = self.root / 'runtime/build/core/classes/java/main/dev/abros/rivet/core'
        classes.mkdir(parents=True)
        (classes / 'PgDatabase.class').write_bytes(b'unrelated build')
        with self.assertRaisesRegex(ValueError, 'prepared production classes'):
            history.artifact(self.args.old_bundle, self.root / 'candidate-check', runtime=self.args.runtime)


if __name__ == '__main__':
    unittest.main()
