"""Native history audiences and revocation across restart, with pinned B&C replay guards."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time
import uuid

from adapter_fixtures import install, read_manifest, verify as verify_fixtures
from chat_adapters_smoke import wait_for
from ci_runtime import build_or_restore
from map_network import command, prepare, stop, stop_server, verify


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--mods', required=True, type=Path)
    parser.add_argument('--database', required=True)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--game-port', type=int, default=25595)
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('Use an isolated rivet_* database and RIVET_TEST_DB_PASSWORD')
    fixtures = read_manifest(Path(__file__).with_name('fixtures') / 'brewin.json')
    verify_fixtures(args.mods, fixtures)
    root = Path(__file__).resolve().parents[2]
    if not re.search(r'^neoVersion=' + re.escape(fixtures['neoforge']) + r'$', (root / 'gradle.properties').read_text(), re.M):
        raise ValueError('Pinned history fixtures require the declared NeoForge version')
    work = args.work.resolve(); work.mkdir(parents=True, exist_ok=True)
    if (work / 'server/world').exists():
        raise ValueError('Use a fresh isolated profile')
    init = prepare(root, work, args.database_port, args.database, args.game_port)
    install(args.mods, work, fixtures)
    ops = json.loads((work / 'server/ops.json').read_text())
    for name in ('RivetHistoryIn', 'RivetHistoryOut'):
        identity = uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3)
        ops.append(dict(uuid=str(identity), name=name, level=4, bypassesPlayerLimit=True))
    (work / 'server/ops.json').write_text(json.dumps(ops))
    build_or_restore(root, work, init)
    env = dict(os.environ, RIVET_UI_SCREENSHOTS='false', RIVET_CHAT_PRIVACY_FIXTURE='true')
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / p) for p in
        ('mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
         'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    identity = Path(env['RIVET_TEST_RUNTIME']) / 'runtime.json' if env.get('RIVET_TEST_RUNTIME') else work / 'build-inputs.json'
    report = dict(schema=1, source=json.loads(identity.read_text()), fixtures=fixtures['fixtures'], status='running', scenarios=[])
    began = time.monotonic(); server = None; client = None
    try:
        for server_phase in ('initial', 'restarted'):
            server_log = work / ('server-' + server_phase + '.log')
            with server_log.open('w') as output:
                server = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
                    stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT, text=True)
                wait_for(server, server_log, 'Done (', 120)
                if server_phase == 'initial':
                    server.stdin.write('chatPrivacyFixture seed\n'); server.stdin.flush()
                    wait_for(server, server_log, 'RIVET_CHAT_PRIVACY_SEEDED messages=4', 30)
                scenarios = ('member', 'outsider') if server_phase == 'initial' else ('revoked',)
                for mode in scenarios:
                    username = 'RivetHistoryOut' if mode == 'outsider' else 'RivetHistoryIn'
                    client_log = work / (mode + '.log')
                    with client_log.open('w') as client_output:
                        client = subprocess.Popen(command(work, java, 'client') + ['--username', username,
                            '--width', '1280', '--height', '1024', '--quickPlayMultiplayer', '127.0.0.1:' + str(args.game_port)],
                            cwd=work / 'client', env=dict(env, RIVET_CHAT_PRIVACY_MODE=mode), stdout=client_output, stderr=subprocess.STDOUT)
                        marker = 'RIVET_CHAT_PRIVACY_OK mode=' + mode
                        wait_for(client, client_log, marker, 90)
                        client.wait(timeout=30)
                        if client.returncode != 0:
                            raise RuntimeError('History privacy client exited with an error: ' + mode)
                        verify(client_log, marker)
                        report['scenarios'].append(dict(name=mode, status='passed'))
                        client = None
                if server_phase == 'initial':
                    server.stdin.write('chatPrivacyFixture revoke\n'); server.stdin.flush()
                    wait_for(server, server_log, 'RIVET_CHAT_PRIVACY_REVOKED', 30)
                stop_server(server, server_log); server = None
                if 'RIVET_Q24_PRIVATE_' in server_log.read_text():
                    raise RuntimeError('Private channel body leaked into diagnostic server log')
        report['status'] = 'passed'
        print('RIVET_CHAT_HISTORY_PRIVACY_NATIVE_OK', flush=True)
    except BaseException as failure:
        if server is not None:
            try:
                stop_server(server, server_log)
            except Exception as shutdown:
                failure.add_note('Additional shutdown failure: ' + str(shutdown))
            server = None
        raise
    finally:
        if client is not None:
            stop(client)
        if server is not None:
            stop(server)
        if report['status'] != 'passed':
            report['status'] = 'failed'
        report['seconds'] = time.monotonic() - began
        (work / 'history-privacy-report.json').write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
