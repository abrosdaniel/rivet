"""Loss/replacement/recovery of Auth identity in an already passed isolated Envelope profile."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
import tomllib

from map_network import command, verify
from server_backup import stopped_world


def verify_rejected(log, reason):
    text = Path(log).read_text(errors='replace')
    # Minecraft prints its vanilla "Done" before NeoForge ServerStarting. Auth
    # must reject there, before ServerStarted and the first mail/gameplay tick.
    if ('Cannot initialize Rivet Auth; startup aborted' not in text or reason not in text
            or 'Stopping server' not in text or 'Rivet adapters:' in text
            or 'Rivet Auth TLS fingerprint:' in text or 'RIVET_ENVELOPE_OK' in text):
        raise RuntimeError('Auth identity did not fail closed; see ' + str(log))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--replacement-identity', type=Path, required=True,
                        help='Different valid identity generated in another isolated test profile')
    parser.add_argument('--postgres-bin', type=Path)
    args = parser.parse_args()
    work = args.work.resolve()
    # This runner may only reuse a completed fixture, never an arbitrary server directory.
    previous = json.loads((work / 'compatibility-report.json').read_text())
    if (previous.get('status') != 'passed' or
            {item['name'] for item in previous.get('scenarios', [])} != {'base-true', 'base-resume', 'false-true', 'false-resume'}):
        parser.error('Run Envelope smoke successfully in this isolated profile first')
    config_path = work / 'server/config/rivet-server.toml'; config = config_path.read_text()
    settings = tomllib.loads(config); db = settings['database']
    if db['host'] != '127.0.0.1' or not re.fullmatch(r'rivet_[a-z0-9_]+', db['database']):
        parser.error('Only loopback rivet_* test databases are accepted')
    if 'server-ip=127.0.0.1\n' not in (work / 'server/server.properties').read_text():
        parser.error('Only a loopback test server is accepted')
    original = work / 'server/rivet/auth-identity.p12'
    replacement = args.replacement_identity.absolute()
    for path in (original, replacement):
        if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= 65536:
            parser.error('Expected regular test identity files')
    original_bytes, replacement_bytes = original.read_bytes(), replacement.read_bytes()
    if original_bytes == replacement_bytes:
        parser.error('Replacement identity must be different')
    env = os.environ.copy()
    if not env.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('RIVET_TEST_DB_PASSWORD is required')
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in
        ('mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
         'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    env['RIVET_ENVELOPE_TEST'] = 'resume'
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    psql = str(args.postgres_bin / 'psql') if args.postgres_bin else 'psql'
    sql_env = dict(env, PGHOST='127.0.0.1', PGPORT=str(db['port']), PGUSER=db['username'],
                   PGPASSWORD=env['RIVET_TEST_DB_PASSWORD'])

    def snapshot():
        # Never persist or print credentials/factor ciphertext. Compare hashes only.
        sql = "SELECT body FROM rivet.records WHERE namespace='auth-identity' AND id='server';"
        sql += 'SELECT to_jsonb(a) FROM rivet.auth_accounts a ORDER BY uuid;'
        sql += 'SELECT to_jsonb(a) FROM rivet.auth_factors a ORDER BY account;'
        sql += 'SELECT to_jsonb(a) FROM rivet.auth_backup_codes a ORDER BY account,digest;'
        result = subprocess.run([psql, '-XAt', '-d', db['database'], '-c', sql], env=sql_env,
                                capture_output=True, timeout=10)
        if result.returncode != 0:
            raise RuntimeError('Cannot read isolated Auth invariant snapshot')
        if not result.stdout.strip():
            raise RuntimeError('Auth identity pin was not created')
        return hashlib.sha256(result.stdout).hexdigest()

    baseline = snapshot()
    report = dict(schema=1, status='running', source=previous['source'], system=previous['system'],
        machine=previous['machine'], java=previous['java'], minecraft=previous['minecraft'], neoforge=previous['neoforge'],
        scenarios=[], scope='native startup with an existing database identity pin; account registration is covered separately')
    # Preserve the known-good key outside the active identity location throughout the drill.
    with tempfile.TemporaryDirectory(prefix='auth-identity-drill-', dir=work) as temp:
        backup = Path(temp) / 'original.p12'; backup.write_bytes(original_bytes); backup.chmod(0o600)
        try:
            with stopped_world(work / 'server/world'):
                config_path.write_text(re.sub(r'^mode = "(?:false|base)"$', 'mode = "base"', config, flags=re.M))
            for name, reason in (('missing', 'Rivet Auth identity is missing.'),
                                 ('restore-after-missing', None),
                                 ('replaced', 'Rivet Auth identity does not match PostgreSQL.'),
                                 ('restore-after-replaced', None)):
                began = time.monotonic()
                with stopped_world(work / 'server/world'):
                    if name == 'missing':
                        original.unlink()
                    else:
                        original.write_bytes(replacement_bytes if name == 'replaced' else original_bytes)
                        original.chmod(0o600)
                log = work / ('auth-identity-' + name + '.log')
                with log.open('w') as output:
                    result = subprocess.run(command(work, java, 'server'), cwd=work / 'server', env=env,
                                            stdout=output, stderr=subprocess.STDOUT, timeout=100)
                if reason:
                    verify_rejected(log, reason)
                    if name == 'missing' and original.exists():
                        raise RuntimeError('Missing identity was silently regenerated')
                    if name == 'replaced' and original.read_bytes() != replacement_bytes:
                        raise RuntimeError('Rejected identity was overwritten')
                else:
                    result.check_returncode(); verify(log, 'RIVET_ENVELOPE_OK restart=true')
                    if original.read_bytes() != original_bytes:
                        raise RuntimeError('Restored identity was changed')
                if snapshot() != baseline:
                    raise RuntimeError('Auth identity/account/factor state changed during startup drill')
                report['scenarios'].append(dict(name=name, status='passed', seconds=time.monotonic() - began))
            report['status'] = 'passed'
            print('RIVET_AUTH_IDENTITY_NATIVE_OK loss replacement restore pin/account/factors unchanged', flush=True)
        finally:
            with stopped_world(work / 'server/world'):
                shutil.copyfile(backup, original); original.chmod(0o600); config_path.write_text(config)
            if report['status'] != 'passed':
                report['status'] = 'failed'
            (work / 'auth-identity-report.json').write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
