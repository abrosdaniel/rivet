"""Pinned real Indexor: identity deadline, permissions, cancelled events, Copycats NBT and rename/restart."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import time

from adapter_fixtures import read_manifest, verify as verify_fixtures, install
from ci_runtime import build_or_restore
from map_network import prepare, command, verify, stop


def wait_for(process, path, marker, timeout):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        text = path.read_text(errors='replace')
        if re.search(r'RIVET_[A-Z0-9_]*FAILED\b', text):
            raise RuntimeError('Indexor fixture failed; see ' + str(path))
        if marker in text: return
        if process.poll() is not None: raise RuntimeError('Fixture process exited before completion; see ' + str(path))
        time.sleep(.25)
    raise TimeoutError('Indexor fixture timeout; see ' + str(path))


def shutdown(server):
    if server.poll() is None:
        try:
            server.stdin.write(b'stop\n'); server.stdin.flush(); server.wait(timeout=45)
        except Exception:
            stop(server)
            raise
    if server.returncode != 0: raise RuntimeError('Indexor server did not stop cleanly')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--mods', required=True, type=Path)
    parser.add_argument('--database', required=True)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--game-port', type=int, default=25593)
    parser.add_argument('--postgres-bin', type=Path, help='Directory containing psql')
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('Use an isolated rivet_* database and RIVET_TEST_DB_PASSWORD')
    manifest = read_manifest(Path(__file__).with_name('fixtures') / 'indexor.json')
    verify_fixtures(args.mods, manifest)
    root = Path(__file__).resolve().parents[2]
    if not re.search(r'^neoVersion=' + re.escape(manifest['neoforge']) + r'$', (root / 'gradle.properties').read_text(), re.M):
        raise ValueError('Pinned Indexor requires the declared NeoForge version')
    work = args.work.resolve(); work.mkdir(parents=True, exist_ok=True)
    if (work / 'server/world').exists(): raise ValueError('Use a fresh isolated profile')
    init = prepare(root, work, args.database_port, args.database, args.game_port)
    config = work / 'server/config/rivet-server.toml'
    config.write_text(re.sub(r'^mode = "false"$', 'mode = "base"', config.read_text(), flags=re.M))
    install(args.mods, work, manifest)
    build_or_restore(root, work, init)
    env = os.environ.copy(); env['RIVET_INDEXOR_TEST'] = 'true'
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / p) for p in
        ('mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
         'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    identity_file = Path(env['RIVET_TEST_RUNTIME']) / 'runtime.json' if env.get('RIVET_TEST_RUNTIME') else work / 'build-inputs.json'
    report = dict(schema=1, status='running', source=json.loads(identity_file.read_text()), system=platform.system(),
        machine=platform.machine(), minecraft=manifest['minecraft'], neoforge=manifest['neoforge'],
        java=subprocess.check_output([java, '-version'], stderr=subprocess.STDOUT, text=True).strip(), fixtures=manifest['fixtures'], scenarios=[])
    report_path = work / 'compatibility-report.json'
    try:
        for name in ('IdxTestBefore', 'IdxTestAfter'):
            began = time.monotonic(); log = work / (name + '-server.log'); client_log = work / (name + '-client.log')
            with log.open('w') as output:
                server = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
                    stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT)
                try:
                    wait_for(server, log, 'Done (', 100)
                    with client_log.open('w') as output_client:
                        client = subprocess.Popen(command(work, java, 'client') + ['--username', name, '--width', '1280', '--height', '1024'],
                            cwd=work / 'client', env=dict(env, RIVET_INDEXOR_ADDRESS='127.0.0.1:' + str(args.game_port)), stdout=output_client, stderr=subprocess.STDOUT)
                        try:
                            wait_for(client, client_log, 'RIVET_INDEXOR_CLIENT_OK', 210)
                            client.wait(timeout=30)
                            if client.returncode != 0: raise RuntimeError('Indexor client exit failure')
                        finally: stop(client)
                    verify(client_log, 'RIVET_INDEXOR_CLIENT_OK'); verify(log, 'RIVET_INDEXOR_SERVER_OK name=' + name)
                    verify(log, 'RIVET_INDEXOR_COPYCAT restoredMaterial=true nbtExact=true')
                    if name == 'IdxTestBefore':
                        verify(log, 'RIVET_INDEXOR_TIMEOUT_OK')
                        wait_for(server, log, name + ' left the game', 15)
                        server.stdin.write(b'rivet auth rename IdxTestBefore IdxTestAfter\n'); server.stdin.flush()
                        psql = str(args.postgres_bin / 'psql') if args.postgres_bin else 'psql'
                        sql = "SELECT EXISTS(SELECT 1 FROM rivet.auth_accounts WHERE name='IdxTestAfter') AND NOT EXISTS(SELECT 1 FROM rivet.records WHERE namespace='auth-rename')"
                        query_env = dict(env, PGHOST='127.0.0.1', PGPORT=str(args.database_port), PGUSER='rivet_test', PGPASSWORD=env['RIVET_TEST_DB_PASSWORD'])
                        until = time.monotonic() + 20
                        while time.monotonic() < until:
                            result = subprocess.run([psql, '-XAt', '-d', args.database, '-c', sql], env=query_env, capture_output=True, text=True, timeout=5)
                            if result.returncode == 0 and result.stdout.strip() == 't': break
                            time.sleep(.25)
                        else: raise RuntimeError('Auth rename did not durably finish')
                    else: verify(log, 'RIVET_INDEXOR_RENAME')
                finally: shutdown(server)
            report['scenarios'].append(dict(name=name, status='passed', seconds=time.monotonic() - began))
            report_path.write_text(json.dumps(report, indent=2) + '\n')
        report['status'] = 'passed'
        print('RIVET_INDEXOR_NATIVE_OK', flush=True)
    finally:
        if report['status'] != 'passed': report['status'] = 'failed'
        report_path.write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__': main()
