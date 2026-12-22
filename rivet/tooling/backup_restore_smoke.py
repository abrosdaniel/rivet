"""Rehearse a stopped native server backup into new local databases and profiles.

The original server/database are retained. Failures retain every owned target for
inspection; reports contain only outcomes and counts, never Auth rows or hashes.
"""
import argparse
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import time
import tomllib
import uuid

from ci_runtime import build_or_restore
from map_network import command, prepare, stop
from auth_identity_smoke import verify_rejected
import server_backup as backup

AUTH_TABLES = ('schema_versions', 'auth_accounts', 'auth_factors', 'auth_backup_codes',
               'auth_devices', 'auth_resets', 'auth_audit', 'auth_failures')
SENSITIVE_FILES = ('rivet/auth-identity.p12', 'rivet/auth-factors.key')
CHANGED_ON_RESTORE = {'config/rivet-server.toml', 'server.properties'}
FAILURE = re.compile(r'\bRIVET_[A-Z0-9_]*FAILED\b')
KEY_FAILURES = (
    ('missing-factor', 'rivet/auth-factors.key', False,
     'Missing rivet/auth-factors.key while PostgreSQL contains encrypted second factors.'),
    ('wrong-factor', 'rivet/auth-factors.key', True,
     'Auth factor key does not decrypt the stored second factors.'),
    ('missing-identity', 'rivet/auth-identity.p12', False, 'Rivet Auth identity is missing.'),
)


class LocalPostgres(backup.Postgres):
    def __init__(self, host, port, user, container, environment):
        super().__init__(host, port, user, container)
        self.environment = dict(environment, PGPASSWORD=environment['RIVET_TEST_DB_PASSWORD'])

    def run(self, tool, *options, **kwargs):
        kwargs.setdefault('env', self.environment)
        kwargs.setdefault('timeout', 60)
        return super().run(tool, *options, **kwargs)


def validate(args):
    if args.host not in ('127.0.0.1', 'localhost', '::1'):
        raise ValueError('Only loopback test PostgreSQL is allowed')
    if not 1 <= args.database_port <= 65535 or not 0 <= args.game_port <= 65535:
        raise ValueError('Invalid local test port')
    if not backup.IDENTIFIER.fullmatch(args.user):
        raise ValueError('Invalid test database role')
    if args.container and not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]*', args.container):
        raise ValueError('Invalid local database container')
    if not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        raise ValueError('RIVET_TEST_DB_PASSWORD is required')
    work = backup.safe_path(args.work)
    if work.exists() and (not work.is_dir() or any(path.name != 'build' or not path.is_dir() or path.is_symlink() for path in work.iterdir())):
        raise ValueError('Backup rehearsal requires new targets; only a prepared build directory may already exist')
    return work


def free_port():
    with socket.socket() as listener:
        listener.bind(('127.0.0.1', 0))
        return listener.getsockname()[1]


def configure_seed(path, postgres):
    text = path.read_text(encoding='utf-8')
    expected = tomllib.loads(text)
    replacements = {'database': {'host': postgres.host, 'username': postgres.user},
                    'auth': {'mode': 'base'}, 'pack': {'enabled': False},
                    'api.http': {'enabled': False}, 'api.websocket': {'enabled': False},
                    'api.terrain': {'enabled': False}}
    for section, fields in replacements.items():
        target = expected
        for part in section.split('.'):
            target = target[part]
        for key, value in fields.items():
            pattern = (r'(?ms)(^\[' + re.escape(section) + r'\][^\n]*\n'
                       r'(?:(?!^\[).)*?^\s*' + re.escape(key) + r'\s*=\s*)[^\n]+')
            text, count = re.subn(pattern, lambda match: match[1] + json.dumps(value), text, count=1)
            if count != 1:
                raise ValueError('Seed configuration has an unexpected layout')
            target[key] = value
    if tomllib.loads(text) != expected:
        raise ValueError('Seed configuration changed unrelated settings')
    path.write_text(text, encoding='utf-8')


def require_marker(path, marker):
    text = Path(path).read_text(encoding='utf-8', errors='replace')
    if FAILURE.search(text):
        raise RuntimeError('Native backup fixture reported a failure; inspect its local log')
    if not re.search(r'\b' + re.escape(marker) + r'\b', text):
        raise RuntimeError('Native backup fixture completion marker is missing')


def wait_ready(process, path, timeout=120):
    deadline = time.monotonic() + timeout
    while True:
        text = path.read_text(encoding='utf-8', errors='replace')
        if FAILURE.search(text):
            raise RuntimeError('Backup fixture server failed before readiness')
        if process.poll() is not None:
            raise RuntimeError('Backup fixture server exited before readiness')
        if re.search(r'\bRIVET_BACKUP_FIXTURE_READY\b', text):
            return
        if time.monotonic() >= deadline:
            raise RuntimeError('Backup fixture server readiness timed out')
        time.sleep(0.25)


def clean_stop(process):
    if process.poll() is not None:
        raise RuntimeError('Backup fixture server stopped unexpectedly')
    process.stdin.write('stop\n')
    process.stdin.flush()
    if process.wait(timeout=60) != 0:
        raise RuntimeError('Backup fixture server did not stop cleanly')


def native_environment(work, environment):
    env = dict(environment)
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if env.get('JAVA_HOME') else 'java'
    return env, java


def run_phase(work, server_directory, phase, environment, port):
    env, java = native_environment(work, environment)
    server_log, client_log = work / ('server-' + phase + '.log'), work / ('client-' + phase + '.log')
    server = client = None
    with server_log.open('w', encoding='utf-8') as server_output, client_log.open('w', encoding='utf-8') as client_output:
        try:
            server = subprocess.Popen(command(work, java, 'server'), cwd=server_directory,
                env=dict(env, RIVET_BACKUP_RESTORE_FIXTURE=phase), stdin=subprocess.PIPE,
                stdout=server_output, stderr=subprocess.STDOUT, text=True)
            wait_ready(server, server_log)
            client_env = dict(env, RIVET_BACKUP_RESTORE_ADDRESS='127.0.0.1:' + str(port),
                RIVET_BACKUP_RESTORE_PHASE=phase, RIVET_UI_SCREENSHOTS='false')
            client = subprocess.Popen(command(work, java, 'client') +
                ['--username', 'RivetBackup', '--width', '1280', '--height', '1024'],
                cwd=work / 'client', env=client_env, stdout=client_output, stderr=subprocess.STDOUT)
            if client.wait(timeout=240) != 0:
                raise RuntimeError('Backup fixture client exited unsuccessfully')
            require_marker(client_log, 'RIVET_BACKUP_RESTORE_OK')
            require_marker(server_log, 'RIVET_BACKUP_WORLD_OK')
            login_completed = time.monotonic()
            clean_stop(server)
            require_marker(server_log, 'RIVET_BACKUP_WORLD_OK')
            return login_completed
        finally:
            if client is not None:
                stop(client)
            if server is not None:
                stop(server)


def run_rejected_startup(work, server_directory, environment, name, reason):
    env, java = native_environment(work, environment)
    log = work / ('server-' + name + '.log')
    server = None
    with log.open('w', encoding='utf-8') as output:
        try:
            # No client is launched for a rejected startup. The normal verify
            # fixture remains enabled so reaching ServerStarted is observable.
            server = subprocess.Popen(command(work, java, 'server'), cwd=server_directory,
                env=dict(env, RIVET_BACKUP_RESTORE_FIXTURE='verify'), stdin=subprocess.DEVNULL,
                stdout=output, stderr=subprocess.STDOUT)
            server.wait(timeout=120)
        finally:
            if server is not None:
                stop(server)
    verify_rejected(log, reason)
    text = log.read_text(encoding='utf-8', errors='replace')
    if re.search(r'\bRIVET_BACKUP_(?:FIXTURE_READY|WORLD_OK|RESTORE_OK)\b', text):
        raise RuntimeError('Rejected Auth startup reached the backup fixture')


def verify_key_failures(work, restored, environment, postgres, database, baseline):
    recovery = work / 'restore-key-recovery'
    backup.private_directory(recovery)
    originals = {}
    for name in SENSITIVE_FILES:
        source = backup.safe_path(restored / name)
        saved = recovery / source.name
        backup.copy_private(source, saved)
        originals[name] = saved
    factor = originals['rivet/auth-factors.key'].read_bytes()
    if len(factor) != 32:
        raise RuntimeError('Restored factor key is not a 32-byte key')
    results = []
    for name, relative, replace, reason in KEY_FAILURES:
        began = time.monotonic()
        key = backup.safe_path(restored / relative)
        # A one-bit change guarantees a different, well-formed 32-byte key.
        wrong = bytes([factor[0] ^ 1]) + factor[1:] if replace else None
        try:
            with backup.stopped_world(restored / 'world'):
                key.unlink()
                if replace:
                    backup.write_private(key, wrong)
            run_rejected_startup(work, restored, environment, name, reason)
            if (not replace and key.exists()) or (replace and key.read_bytes() != wrong):
                raise RuntimeError('Rejected Auth key was silently generated or replaced')
            if auth_snapshot(postgres, database) != baseline:
                raise RuntimeError('Rejected Auth startup changed existing account or factor data')
            results.append(dict(name=name, status='passed', authUnchanged=True,
                                keyUnchanged=True, seconds=round(time.monotonic() - began, 3)))
        finally:
            # Retain the private recovery copy even after a failure. Restore the
            # known-good active key only after the owned process has stopped.
            with backup.stopped_world(restored / 'world'):
                backup.safe_path(key)
                if key.exists():
                    key.unlink()
                backup.copy_private(originals[relative], key)
    return results


def auth_snapshot(postgres, database):
    # PostgreSQL hashes each sorted result. No credentials or factor ciphertext
    # leave SQL, and even the resulting hashes remain private in process memory.
    statements = ["SELECT '" + table + "',count(*),md5(coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]'::jsonb)::text) FROM rivet." + table + ' t;'
                  for table in AUTH_TABLES]
    statements.append("SELECT 'identity',count(*),md5(coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]'::jsonb)::text) FROM rivet.records t WHERE namespace='auth-identity' AND id='server';")
    result = postgres.run('psql', '--dbname', database, '-XqAt', '-v', 'ON_ERROR_STOP=1',
                          input='\n'.join(statements), capture_output=True, text=True)
    values = {}
    for line in result.stdout.splitlines():
        match = re.fullmatch(r'([a-z_]+)\|([0-9]+)\|([a-f0-9]{32})', line)
        if not match or match[1] in values:
            raise RuntimeError('Unexpected Auth invariant snapshot')
        values[match[1]] = (int(match[2]), match[3])
    if (set(values) != set(AUTH_TABLES) | {'identity'} or values['identity'][0] != 1
            or values['auth_accounts'][0] < 1 or values['auth_factors'][0] < 1):
        raise RuntimeError('Auth fixture account, factors or identity are missing')
    return values


def file_snapshot(server, manifest):
    return {name: backup.sha256(path) for name, path in
            backup.scan(server, manifest['scopes'], manifest['world']).items()}


def verify_restored_files(manifest, source, restored):
    if not manifest.get('factorsRequired') or not manifest.get('identityRequired'):
        raise RuntimeError('Backup did not include active Auth factors and identity')
    originals = file_snapshot(source, manifest)
    expected = {entry['path'][7:]: entry['sha256'] for entry in manifest['files'] if entry['path'].startswith('server/')}
    if originals != expected or not set(SENSITIVE_FILES).issubset(expected):
        raise RuntimeError('Backup does not match the stopped source files')
    copied = file_snapshot(restored, manifest)
    if set(copied) != set(expected):
        raise RuntimeError('Restored file set differs from the backup')
    if any(copied[name] != expected[name] for name in expected if name not in CHANGED_ON_RESTORE):
        raise RuntimeError('Restored world, identity or other file differs from the backup')
    return originals, len(expected) - len(CHANGED_ON_RESTORE)


def verify_restored_config(source, restored, postgres, database):
    expected = tomllib.loads(source.read_text(encoding='utf-8'))
    actual = tomllib.loads(restored.read_text(encoding='utf-8'))
    database_before = expected['database']
    expected['database'] = dict(host=postgres.host, port=postgres.port, database=database,
        username=postgres.user, password='', passwordEnv='RIVET_RESTORE_DB_PASSWORD',
        pool=database_before.get('pool', 8), sslMode=database_before.get('sslMode', 'disable'),
        sslCert=database_before.get('sslCert', ''))
    if actual != expected:
        raise RuntimeError('Restore changed configuration outside the isolated database settings')


def prepare_restored_server(server, port):
    # Never call map_network.prepare here: it would replace restored configuration.
    (server / 'eula.txt').write_text('eula=true\n', encoding='utf-8')
    path = server / 'server.properties'
    text = path.read_text(encoding='utf-8')
    for key in ('server-ip', 'server-port'):
        text = re.sub(r'^\s*' + key + r'\s*[=:].*\n?', '', text, flags=re.M)
    path.write_text(text.rstrip() + '\nserver-ip=127.0.0.1\nserver-port=' + str(port) + '\n', encoding='utf-8')


def next_totp_step(seed_login):
    # Waiting from completed login is conservative: its successful TOTP check
    # happened earlier. This also keeps the copied last_step replay guard intact.
    deadline = seed_login + 30.1
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return
        time.sleep(min(1, remaining))


def run(args, root=None):
    root = Path(root or Path(__file__).resolve().parents[2])
    work = validate(args)
    work.parent.mkdir(parents=True, exist_ok=True)
    work.mkdir(mode=0o700, exist_ok=True)
    suffix = uuid.uuid4().hex
    source_database, restored_database = 'rivet_backup_' + suffix, 'rivet_restore_' + suffix
    env = dict(os.environ)
    postgres = LocalPostgres(args.host, args.database_port, args.user, args.container, env)
    port = args.game_port
    source, restored, saved = work / 'server', work / 'restored-server', work / 'backup'
    report = dict(schema=1, suite='backup-restore', status='failed', phase='prepare',
                  sourceDatabase=source_database, restoredDatabase=restored_database,
                  gamePort=port, checks={}, retained=True)
    started = time.monotonic()
    try:
        port = port or free_port()
        report['gamePort'] = port
        postgres.run('createdb', '--maintenance-db=postgres', source_database)
        source.mkdir()
        (work / 'client').mkdir()
        init = prepare(root, work, args.database_port, source_database, port)
        configure_seed(source / 'config/rivet-server.toml', postgres)
        build_or_restore(root, work, init)
        report['phase'] = 'seed-login'
        seed_login = run_phase(work, source, 'seed', env, port)
        report['checks']['seedLoginAndCleanStop'] = True
        before = auth_snapshot(postgres, source_database)
        report['phase'] = 'backup'
        backup.create(source, saved, source_database, postgres, True)
        manifest = backup.verify(saved)
        report['checks']['backupManifestVerified'] = True
        report['phase'] = 'restore'
        backup.restore(saved, restored, restored_database, postgres)
        source_files, count = verify_restored_files(manifest, source, restored)
        verify_restored_config(source / 'config/rivet-server.toml', restored / 'config/rivet-server.toml', postgres, restored_database)
        if auth_snapshot(postgres, restored_database) != before or auth_snapshot(postgres, source_database) != before:
            raise RuntimeError('Restored/source Auth data differs before startup')
        report['checks'].update(filesVerifiedBeforeStartup=count, sensitiveFilesVerified=len(SENSITIVE_FILES),
                                authTablesVerifiedBeforeStartup=len(before))
        prepare_restored_server(restored, port)
        restored_env = dict(env, RIVET_RESTORE_DB_PASSWORD=env['RIVET_TEST_DB_PASSWORD'])
        report['phase'] = 'rejected-key-startups'
        report['checks']['rejectedKeyStartups'] = verify_key_failures(
            work, restored, restored_env, postgres, restored_database, before)
        next_totp_step(seed_login)
        report['phase'] = 'restored-login'
        run_phase(work, restored, 'verify', restored_env, port)
        report['checks']['restoredLoginAndWorld'] = True
        if file_snapshot(source, manifest) != source_files or auth_snapshot(postgres, source_database) != before:
            raise RuntimeError('Source changed during restore rehearsal')
        report['checks']['sourceUnchanged'] = True
        report['phase'] = 'complete'
        report['status'] = 'passed'
        return report
    except Exception as error:
        report['failureType'] = type(error).__name__
        # Never propagate raw database/process errors or copied private values.
        raise RuntimeError('Backup restore smoke failed during ' + report['phase'] + '; inspect the retained phase logs') from None
    finally:
        report['elapsedSeconds'] = round(time.monotonic() - started, 3)
        (work / 'backup-restore-report.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path, help='New isolated targets; an existing prepared build/ is allowed; all results are retained')
    parser.add_argument('--host', default='127.0.0.1')
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--user', default=os.getenv('RIVET_TEST_DB_USER', 'rivet_test'))
    parser.add_argument('--container', help='Local Docker PostgreSQL container for CI backup tools')
    parser.add_argument('--game-port', type=int, default=0, help='Loopback game port; 0 selects a free port')
    args = parser.parse_args(argv)
    try:
        result = run(args)
    except Exception:
        print('Backup restore smoke failed; inspect the retained backup-restore-report.json and phase logs')
        return 1
    print('RIVET_BACKUP_RESTORE_NATIVE_OK files=' + str(result['checks']['filesVerifiedBeforeStartup']))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
