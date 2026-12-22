"""Published historical JAR -> candidate -> restart -> rejected downgrade -> backup rollback.

All databases and profiles are new. No installed client, source backup or original
database is overwritten. A rollback means restoring the stopped historical backup,
never claiming that replacing a JAR can downgrade a newer schema.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time
import tomllib
import uuid
import zipfile

import backup_restore_smoke as smoke
import ci_runtime
from map_network import command, prepare, stop
from module_smoke import configuration
import server_backup as backup

FIXTURES = Path(__file__).with_name('fixtures') / 'history'
PRODUCTION_CLASSES = ('Rivet', 'core/PgDatabase', 'core/auth/AuthStore',
                      'core/TradeJournal', 'server/ServerTrades', 'server/TradeItems')
MOD = 'rivet-under-test.jar'
FIXTURE_MOD = 'rivet-history-fixture.jar'
FAILED = re.compile(r'\bRIVET_HISTORY_[A-Z_]*FAILED\b')


def artifact(path, destination, pin=None, runtime=None):
    path = backup.safe_path(path)
    digest = backup.sha256(path)
    if pin and (digest != pin['sha256'] or path.stat().st_size != pin['bytes']):
        raise ValueError('Historical artifact differs from the pinned published release')
    with zipfile.ZipFile(path) as outer:
        info = outer.getinfo('rivet/game.jar')
        if info.file_size > 160 * 1024 * 1024:
            raise ValueError('Unexpected packaged game size')
        body = outer.read(info)
    destination.mkdir(parents=True, exist_ok=False)
    game_path = destination / 'game.jar'
    game_path.write_bytes(body)
    with zipfile.ZipFile(io.BytesIO(body)) as game:
        metadata = tomllib.loads(game.read('META-INF/neoforge.mods.toml').decode())
        version = next(mod['version'] for mod in metadata['mods'] if mod['modId'] == 'rivet')
        if pin and version != pin['version']:
            raise ValueError('Historical artifact metadata differs from the pinned release')
        migrations = {int(Path(name).stem): hashlib.sha256(game.read(name)).hexdigest()
                      for name in game.namelist() if re.fullmatch(r'rivet/migrations/[0-9]{3}\.sql', name)}
        if not migrations or set(migrations) != set(range(1, max(migrations) + 1)):
            raise ValueError('Artifact migration sequence is not contiguous')
        classes = {name: hashlib.sha256(game.read('dev/abros/rivet/' + name + '.class')).hexdigest()
                   for name in PRODUCTION_CLASSES}
        libraries = []
        for name in game.namelist():
            if re.fullmatch(r'META-INF/jarjar/[A-Za-z0-9_.+-]+\.jar', name):
                target = destination / Path(name).name
                target.write_bytes(game.read(name))
                libraries.append(target)
        if runtime:
            # Bind packaged production bytecode to the prepared source snapshot;
            # no current dev classes may accidentally stand in for shipped code.
            for module in ('api', 'core', 'mod'):
                base = runtime / 'build' / module / 'classes/java/main'
                files = list(base.rglob('*.class'))
                if not files:
                    raise ValueError('Prepared production classes are missing for ' + module)
                for file in files:
                    if game.read(file.relative_to(base).as_posix()) != file.read_bytes():
                        raise ValueError('Candidate bundle differs from the prepared production classes')
        failures = []
        for language in ('en_us', 'ru_ru'):
            messages = json.loads(game.read('rivet/i18n/' + language + '.json'))
            failures.append(messages['rivet.core.rivet_server_startup_stopped_postgresql_is_0a9fd3a1'])
        template = game.read('rivet-server.toml').decode()
        trade_format = 'v2' if 'dev/abros/rivet/server/ServerTradeRuntimeV2.class' in game.namelist() else 'legacy'
    return dict(path=path, sha256=digest, version=version, migrations=migrations,
                classes=classes, game=game_path, libraries=libraries, template=template,
                startupFailures=failures, tradeFormat=trade_format)


def require_forward_schema(old, candidate):
    previous, current = old['migrations'], candidate['migrations']
    if max(current) <= max(previous) or any(current.get(version) != checksum for version, checksum in previous.items()):
        raise ValueError('Rehearsal requires an unchanged historical migration prefix and a newer candidate schema')


def compile_fixture(work, old):
    dev = work / 'build/mod/moddev'
    classes = work / 'history-fixture-classes'
    classes.mkdir()
    dependencies = (dev / 'clientLegacyClasspath.txt').read_text().splitlines()
    dependencies += [str(dev / 'artifacts/neoforge-21.1.250-merged.jar'), str(dev / 'artifacts/neoforge-21.1.250.jar')]
    dependencies = [str(old['game']), *map(str, old['libraries']), *dependencies]
    javac = str(Path(os.environ['JAVA_HOME']) / 'bin/javac') if os.environ.get('JAVA_HOME') else 'javac'
    with (work / 'fixture-compile.log').open('w') as output:
        subprocess.run([javac, '--release', '21', '-encoding', 'UTF-8', '-cp', os.pathsep.join(dependencies),
                        '-d', str(classes), *map(str, sorted(FIXTURES.glob('*.java')))],
                       check=True, stdout=output, stderr=subprocess.STDOUT, timeout=120)
    target = work / FIXTURE_MOD
    with zipfile.ZipFile(target, 'x', compression=zipfile.ZIP_DEFLATED) as jar:
        jar.writestr('META-INF/neoforge.mods.toml',
            'modLoader="javafml"\nloaderVersion="[4,)"\nlicense="MIT"\n'
            '[[mods]]\nmodId="rivet_history_fixture"\nversion="1.0.0"\ndisplayName="Historical restore fixture"\n'
            '[[dependencies.rivet_history_fixture]]\nmodId="rivet"\ntype="required"\nversionRange="[2.12.3,)"\nordering="AFTER"\nside="BOTH"\n')
        for path in sorted(classes.rglob('*.class')):
            jar.write(path, path.relative_to(classes).as_posix())
    return target


def packaged_classpaths(work, artifacts):
    bundled = {path.name for artifact in artifacts for path in artifact['libraries']}
    for side in ('server', 'client'):
        path = work / 'build/mod/moddev' / (side + 'LegacyClasspath.txt')
        values = path.read_text().splitlines()
        values = [value for value in values if Path(value).name not in bundled]
        if any('/classes/java/' in value or '/resources/main' in value for value in values):
            raise ValueError('Packaged classpath contains development production outputs')
        path.write_text('\n'.join(values) + '\n')


def environment(artifact, phase):
    env = dict(os.environ, RIVET_HISTORY_PHASE=phase,
               RIVET_HISTORY_TRADE_FORMAT=artifact['tradeFormat'],
               RIVET_RESTORE_DB_PASSWORD=os.environ['RIVET_TEST_DB_PASSWORD'], RIVET_UI_SCREENSHOTS='false')
    env.pop('MOD_CLASSES', None)
    for name, digest in artifact['classes'].items():
        env['RIVET_HISTORY_CLASS_' + name.replace('/', '_').upper()] = digest
    return env


def install(server, client, selected, fixture):
    for directory in (server, client):
        mods = directory / 'mods'
        mods.mkdir(exist_ok=True)
        shutil.copyfile(selected['path'], mods / MOD)
        shutil.copyfile(fixture, mods / FIXTURE_MOD)
        if backup.sha256(mods / MOD) != selected['sha256']:
            raise RuntimeError('Installed isolated artifact differs from the selected bundle')


def marker(path, expected):
    text = path.read_text(errors='replace')
    if FAILED.search(text) or not re.search(r'\b' + re.escape(expected) + r'\b', text):
        raise RuntimeError('Historical fixture did not complete; inspect its phase log')


def phase(work, server_directory, selected, name, fixture_phase, port):
    env = environment(selected, fixture_phase)
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if env.get('JAVA_HOME') else 'java'
    server_log, client_log = work / ('server-' + name + '.log'), work / ('client-' + name + '.log')
    server = client = None
    with server_log.open('w') as server_output, client_log.open('w') as client_output:
        try:
            server = subprocess.Popen(command(work, java, 'server'), cwd=server_directory, env=env,
                stdin=subprocess.PIPE, stdout=server_output, stderr=subprocess.STDOUT, text=True)
            deadline = time.monotonic() + 120
            while True:
                text = server_log.read_text(errors='replace')
                if FAILED.search(text) or server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError('Historical server did not become ready')
                if 'RIVET_HISTORY_READY' in text:
                    break
                time.sleep(0.25)
            marker(server_log, 'RIVET_HISTORY_ARTIFACT_OK')
            marker(server_log, 'RIVET_HISTORY_TRADE_OK')
            if 'RIVET_HISTORY_TRADE_OK format=' + selected['tradeFormat'] + ' ' not in server_log.read_text(errors='replace'):
                raise RuntimeError('Historical Trade fixture verified the wrong runtime format')
            client = subprocess.Popen(command(work, java, 'client') + ['--username', 'RivetHistory', '--width', '1280', '--height', '1024'],
                cwd=work / 'client', env=dict(env, RIVET_HISTORY_ADDRESS='127.0.0.1:' + str(port)),
                stdout=client_output, stderr=subprocess.STDOUT)
            if client.wait(timeout=240) != 0:
                raise RuntimeError('Historical client exited unsuccessfully')
            marker(client_log, 'RIVET_HISTORY_ARTIFACT_OK')
            marker(client_log, 'RIVET_HISTORY_CLIENT_OK')
            marker(server_log, 'RIVET_HISTORY_WORLD_OK')
            completed = time.monotonic()
            smoke.clean_stop(server)
            marker(server_log, 'RIVET_HISTORY_WORLD_OK')
            return completed
        finally:
            if client is not None:
                stop(client)
            if server is not None:
                stop(server)


def verify_trade_player_baseline(server):
    """The real client saved this actor/receipt; a missing player file is never an empty receipt."""
    expected = json.loads((server / 'world/rivet-history-trade.json').read_text())
    if expected.get('fixture') != 'synthetic published legacy Trade migration baseline':
        raise RuntimeError('Historical Trade baseline provenance is missing')
    uuid.UUID(expected['playerReceipt'])
    book = expected['book']
    cursors, owners = book['cursors'], book['cursorDeals']
    if len(book['deals']) != 2 or len(cursors) != 1 or set(cursors) != set(owners):
        raise RuntimeError('Historical Trade cursor baseline is incomplete')
    for player, deal in owners.items():
        uuid.UUID(player)
        if deal not in book['deals']:
            raise RuntimeError('Historical Trade cursor has no deal')
        file = backup.safe_path(server / 'world/playerdata' / (player + '.dat'))
        if not file.is_file() or file.stat().st_size == 0:
            raise RuntimeError('Historical Trade cursor requires its saved native player baseline')
    return dict(deals=2, cursors=1, physicalPlayerBaselines=1, synthetic=True)


def schema(postgres, database):
    result = postgres.run('psql', '--dbname', database, '-XqAt', '-v', 'ON_ERROR_STOP=1',
        input='SELECT version,checksum FROM rivet.schema_versions ORDER BY version;', capture_output=True, text=True)
    values = {}
    for line in result.stdout.splitlines():
        match = re.fullmatch(r'([0-9]+)\|([0-9a-f]{64})', line)
        if not match or int(match[1]) in values:
            raise RuntimeError('Unexpected migration snapshot')
        values[int(match[1])] = match[2]
    return values


def database_snapshot(postgres, database):
    tables = postgres.run('psql', '--dbname', database, '-XqAt', '-v', 'ON_ERROR_STOP=1',
        input="SELECT tablename FROM pg_tables WHERE schemaname='rivet' ORDER BY tablename;", capture_output=True, text=True).stdout.splitlines()
    if not tables or len(tables) != len(set(tables)) or any(not re.fullmatch(r'[a-z_][a-z0-9_]*', table) for table in tables):
        raise RuntimeError('Unexpected isolated schema table names')
    statements = ["SELECT '" + table + "',count(*),md5(coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]'::jsonb)::text) FROM rivet." + table + ' t;' for table in tables]
    rows = postgres.run('psql', '--dbname', database, '-XqAt', '-v', 'ON_ERROR_STOP=1',
        input='\n'.join(statements), capture_output=True, text=True).stdout.splitlines()
    result = {}
    for row in rows:
        match = re.fullmatch(r'([a-z_][a-z0-9_]*)\|([0-9]+)\|([0-9a-f]{32})', row)
        if not match or match[1] in result:
            raise RuntimeError('Unexpected isolated data snapshot')
        result[match[1]] = (int(match[2]), match[3])
    if set(result) != set(tables) or result.get('auth_accounts', (0,))[0] < 1 or result.get('auth_factors', (0,))[0] < 1:
        raise RuntimeError('Historical fixture account or factor is missing')
    return result


def reject_downgrade(work, server, old, database, postgres):
    env = environment(old, 'verify')
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if env.get('JAVA_HOME') else 'java'
    before = database_snapshot(postgres, database)
    classpath = [str(work / FIXTURE_MOD), str(old['game']), *map(str, old['libraries'])]
    # Gson/SLF4J and platform libraries are supplied by the same prepared loader.
    classpath += (work / 'build/mod/moddev/serverLegacyClasspath.txt').read_text().splitlines()
    probe_log = work / 'schema-downgrade.log'
    with probe_log.open('w') as output:
        result = subprocess.run([java, '-cp', os.pathsep.join(classpath), 'dev.abros.rivet.history.HistorySchemaProbe', str(server)],
            cwd=work, env=env, stdout=output, stderr=subprocess.STDOUT, timeout=60)
    if result.returncode != 0:
        raise RuntimeError('Historical schema guard did not reject the upgraded database')
    marker(probe_log, 'RIVET_HISTORY_SCHEMA_REJECTED')
    if database_snapshot(postgres, database) != before:
        raise RuntimeError('Historical schema probe changed upgraded data')
    log = work / 'server-downgrade.log'
    process = None
    with log.open('w') as output:
        try:
            process = subprocess.Popen(command(work, java, 'server'), cwd=server, env=env,
                stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT)
            process.wait(timeout=120)
        finally:
            if process is not None:
                stop(process)
    text = log.read_text(errors='replace')
    if ('Stopping server' not in text or not any(reason in text for reason in old['startupFailures'])
            or 'RIVET_HISTORY_READY' in text or 'RIVET_HISTORY_WORLD_OK' in text or 'Rivet Auth TLS fingerprint:' in text):
        raise RuntimeError('Historical native server did not refuse the incompatible schema before readiness')
    if database_snapshot(postgres, database) != before:
        raise RuntimeError('Historical native downgrade changed upgraded data')
    return len(before)


def run(args, root=None):
    root = Path(root or Path(__file__).resolve().parents[2])
    work = smoke.validate(args)
    work.mkdir(parents=True, mode=0o700, exist_ok=True)
    report = dict(schema=1, suite='historical-restore', status='failed', phase='prepare', retained=True, checks={})
    began = time.monotonic()
    try:
        ci_runtime.restore(root, backup.safe_path(args.runtime), work)
        pin = json.loads((FIXTURES / 'release.json').read_text())
        old = artifact(args.old_bundle, work / 'historical-artifact', pin)
        candidate = artifact(args.candidate_bundle, work / 'candidate-artifact', runtime=work)
        require_forward_schema(old, candidate)
        if old['tradeFormat'] != 'legacy' or candidate['tradeFormat'] != 'v2':
            raise ValueError('Historical Trade rehearsal requires the published legacy writer and candidate v2 runtime')
        report['artifacts'] = dict(historical=dict(version=old['version'], sha256=old['sha256'], release=pin['release']),
                                   candidate=dict(version=candidate['version'], sha256=candidate['sha256']),
                                   runtime=json.loads((Path(args.runtime) / 'runtime.json').read_text()))
        fixture = compile_fixture(work, old)
        report['fixture'] = dict(sha256=backup.sha256(fixture), compiledAgainst=old['sha256'])
        packaged_classpaths(work, (old, candidate))
        suffix = uuid.uuid4().hex
        databases = dict(source='rivet_history_' + suffix, upgrade='rivet_restore_upgrade_' + suffix,
                         downgrade='rivet_restore_downgrade_' + suffix, rollback='rivet_restore_rollback_' + suffix)
        report['databases'] = databases
        postgres = smoke.LocalPostgres(args.host, args.database_port, args.user, args.container, os.environ)
        port = args.game_port or smoke.free_port()
        source, upgraded, downgraded, rollback = (work / name for name in ('server', 'upgraded-server', 'downgrade-server', 'rollback-server'))
        postgres.run('createdb', '--maintenance-db=postgres', databases['source'])
        source.mkdir(); (work / 'client').mkdir()
        prepare(root, work, args.database_port, databases['source'], port)
        config = source / 'config/rivet-server.toml'
        config.write_text(configuration(old['template'], 'default', args.database_port).replace('database = "rivet_test"', 'database = ' + json.dumps(databases['source'])))
        smoke.configure_seed(config, postgres)
        install(source, work / 'client', old, fixture)
        report['phase'] = 'historical-seed'
        login = phase(work, source, old, 'historical-seed', 'seed', port)
        report['checks']['historicalTradeBaseline'] = verify_trade_player_baseline(source)
        if schema(postgres, databases['source']) != old['migrations']:
            raise RuntimeError('Historical server did not create its exact published schema')
        baseline = database_snapshot(postgres, databases['source'])
        saved = work / 'historical-backup'
        backup.create(source, saved, databases['source'], postgres, True)
        manifest = backup.verify(saved)
        original_files = smoke.file_snapshot(source, manifest)
        report['checks']['historicalSeedAndBackup'] = True
        report['phase'] = 'candidate-upgrade'
        backup.restore(saved, upgraded, databases['upgrade'], postgres)
        smoke.verify_restored_files(manifest, source, upgraded)
        if database_snapshot(postgres, databases['upgrade']) != baseline:
            raise RuntimeError('Upgrade copy differs from the historical stopped backup')
        smoke.prepare_restored_server(upgraded, port)
        install(upgraded, work / 'client', candidate, fixture)
        smoke.next_totp_step(login)
        login = phase(work, upgraded, candidate, 'candidate-upgrade', 'verify', port)
        if schema(postgres, databases['upgrade']) != candidate['migrations']:
            raise RuntimeError('Candidate did not apply its exact forward schema')
        report['checks']['candidateUpgradeAuthWorld'] = True
        report['checks']['candidateUpgradeTrade'] = True
        report['phase'] = 'candidate-restart'
        smoke.next_totp_step(login)
        login = phase(work, upgraded, candidate, 'candidate-restart', 'verify', port)
        report['checks']['candidateRestartAuthWorld'] = True
        report['checks']['candidateRestartTrade'] = True
        report['phase'] = 'incompatible-downgrade'
        upgraded_backup = work / 'upgraded-backup'
        upgraded_rows = database_snapshot(postgres, databases['upgrade'])
        backup.create(upgraded, upgraded_backup, databases['upgrade'], postgres, True)
        backup.restore(upgraded_backup, downgraded, databases['downgrade'], postgres)
        if database_snapshot(postgres, databases['downgrade']) != upgraded_rows:
            raise RuntimeError('Downgrade copy differs from the upgraded stopped backup')
        # Exercise the historical schema guard, even when newer config options
        # would stop that binary before it attempts to open PostgreSQL.
        old_config = downgraded / 'config/rivet-server.toml'
        shutil.copyfile(saved / 'server/config/rivet-server.toml', old_config)
        backup.restore_config(old_config, postgres, databases['downgrade'])
        smoke.prepare_restored_server(downgraded, port)
        install(downgraded, work / 'client', old, fixture)
        report['checks']['downgradeRejectedTablesUnchanged'] = reject_downgrade(work, downgraded, old, databases['downgrade'], postgres)
        if database_snapshot(postgres, databases['upgrade']) != upgraded_rows:
            raise RuntimeError('Original upgraded database changed during downgrade rehearsal')
        report['phase'] = 'baseline-rollback'
        backup.restore(saved, rollback, databases['rollback'], postgres)
        smoke.verify_restored_files(manifest, source, rollback)
        if database_snapshot(postgres, databases['rollback']) != baseline or schema(postgres, databases['rollback']) != old['migrations']:
            raise RuntimeError('Baseline rollback differs from the original historical database')
        smoke.prepare_restored_server(rollback, port)
        install(rollback, work / 'client', old, fixture)
        smoke.next_totp_step(login)
        phase(work, rollback, old, 'baseline-rollback', 'verify', port)
        report['checks']['baselineRollbackAuthWorld'] = True
        report['checks']['baselineRollbackTrade'] = True
        if smoke.file_snapshot(source, manifest) != original_files or database_snapshot(postgres, databases['source']) != baseline:
            raise RuntimeError('Historical source changed after its stopped backup')
        report['checks']['historicalSourceUnchanged'] = True
        report['status'], report['phase'] = 'passed', 'complete'
        return report
    except Exception as error:
        report['failureType'] = type(error).__name__
        raise RuntimeError('Historical restore rehearsal failed during ' + report['phase'] + '; inspect retained phase logs') from None
    finally:
        report['elapsedSeconds'] = round(time.monotonic() - began, 3)
        (work / 'historical-restore-report.json').write_text(json.dumps(report, indent=2) + '\n')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--runtime', type=Path, required=True, help='Commit-bound exported native runtime for the candidate')
    parser.add_argument('--old-bundle', type=Path, required=True, help='Unmodified pinned published 2.12.3 bundle')
    parser.add_argument('--candidate-bundle', type=Path, required=True)
    parser.add_argument('--host', default='127.0.0.1')
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--user', default=os.getenv('RIVET_TEST_DB_USER', 'rivet_test'))
    parser.add_argument('--container')
    parser.add_argument('--game-port', type=int, default=0)
    args = parser.parse_args(argv)
    try:
        run(args)
    except Exception:
        print('Historical restore rehearsal failed; inspect the retained report and phase logs')
        return 1
    print('RIVET_HISTORICAL_RESTORE_OK upgrade restart downgrade-refused baseline-rollback')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
