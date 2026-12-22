"""Pinned Brewin' and Chewin': real private chat delivery and adapter envelope contracts."""
import argparse
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import time

from adapter_fixtures import read_manifest, verify as verify_fixtures, install
from ci_runtime import build_or_restore
from map_network import prepare, command, stop, verify


def wait_for(process, path, marker, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        text = path.read_text(errors='replace')
        if re.search(r'RIVET_[A-Z0-9_]*FAILED\b', text):
            raise RuntimeError('Chat fixture failed; see ' + str(path))
        if marker in text:
            return
        if process.poll() is not None:
            raise RuntimeError('Chat fixture exited before completion; see ' + str(path))
        time.sleep(.25)
    raise TimeoutError('Chat fixture deadline; see ' + str(path))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--mods', required=True, type=Path)
    parser.add_argument('--database', required=True)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--game-port', type=int, default=25594)
    parser.add_argument('--start-gate', type=Path, help='Wait at most 240 seconds for this local marker after restoring the frozen runtime')
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('Use an isolated rivet_* database and RIVET_TEST_DB_PASSWORD')
    manifest = read_manifest(Path(__file__).with_name('fixtures') / 'brewin.json')
    verify_fixtures(args.mods, manifest)
    root = Path(__file__).resolve().parents[2]
    if not re.search(r'^neoVersion=' + re.escape(manifest['neoforge']) + r'$', (root / 'gradle.properties').read_text(), re.M):
        raise ValueError('Pinned chat fixtures require the declared NeoForge version')
    work = args.work.resolve(); work.mkdir(parents=True, exist_ok=True)
    if any((work / part).exists() for part in ('server/world', 'recipient', 'observer')):
        raise ValueError('Use a fresh isolated profile')
    init = prepare(root, work, args.database_port, args.database, args.game_port)
    install(args.mods, work, manifest)
    build_or_restore(root, work, init)
    for side in ('recipient', 'observer'):
        shutil.copytree(work / 'client', work / side)
    env = os.environ.copy()
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / p) for p in
        ('mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
         'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    identity = Path(env['RIVET_TEST_RUNTIME']) / 'runtime.json' if env.get('RIVET_TEST_RUNTIME') else work / 'build-inputs.json'
    report = dict(schema=1, status='running', source=json.loads(identity.read_text()), system=platform.system(),
        machine=platform.machine(), minecraft=manifest['minecraft'], neoforge=manifest['neoforge'],
        java=subprocess.check_output([java, '-version'], stderr=subprocess.STDOUT, text=True).strip(),
        fixtures=manifest['fixtures'], scenarios=[], transport='isolated offline-mode server; no Mojang signing key')
    report_path = work / 'compatibility-report.json'
    clients, streams = [], []
    began = time.monotonic(); server = None
    try:
        print('RIVET_CHAT_ADAPTERS_READY', flush=True)
        if args.start_gate:
            deadline = time.monotonic() + 240
            while not args.start_gate.exists():
                if time.monotonic() >= deadline:
                    raise TimeoutError('Chat start gate deadline exceeded')
                time.sleep(.25)
        began = time.monotonic()
        server_log = work / 'server.log'; output = server_log.open('w'); streams.append(output)
        server = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
            stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT)
        wait_for(server, server_log, 'Done (', 120)
        address = '127.0.0.1:' + str(args.game_port)
        base = dict(env, RIVET_UI_SCREENSHOTS='false', RIVET_MAP_NETWORK_SMOKE='true')
        for side, username in (('recipient', 'RivetWhisperTo'), ('observer', 'RivetWhisperOut'), ('client', 'RivetMapTest')):
            path = work / (side + '.log'); stream = path.open('w'); streams.append(stream)
            client_env = dict(base, RIVET_PRIVATE_WATCH_ADDRESS=address) if side != 'client' else dict(base,
                RIVET_CHAT_COMPAT_ADDRESS=address, RIVET_PRIVATE_TARGET='RivetWhisperTo')
            client = subprocess.Popen(command(work, java, 'client') + ['--username', username, '--width', '1280', '--height', '1024'],
                cwd=work / side, env=client_env, stdout=stream, stderr=subprocess.STDOUT)
            clients.append((side, client, path))
            wait_for(client, path, 'RIVET_PRIVATE_WATCH_READY' if side != 'client' else 'RIVET_CHAT_COMPAT_OK', 180)
        for side, client, path in clients:
            client.wait(timeout=45)
            if client.returncode != 0:
                raise RuntimeError('Chat client exit failure: ' + side)
            verify(path, 'RIVET_CHAT_COMPAT_OK' if side == 'client' else 'RIVET_PRIVATE_AUDIENCE_OK ' + side)
        verify(work / 'client.log', 'RIVET_BREWIN_ADAPTER_OK actual 4.5.0')
        verify(work / 'client.log', 'RIVET_BREWIN_SIGNED_OK localKey=true nonempty=true bodySignaturePreserved=true')
        server.stdin.write(b'stop\n'); server.stdin.flush(); server.wait(timeout=45)
        if server.returncode != 0:
            raise RuntimeError('Chat server did not stop cleanly')
        report['scenarios'].append(dict(name='brewin-private-audience', status='passed', seconds=time.monotonic() - began,
            checks=['actual 4.5.0 sober/tipsy channel envelopes', 'PlayerChatMessage/type identity retained',
                    '@ /msg /w /tell sender and recipient once; observer zero', 'self incoming/outgoing; missing recipient no leak']))
        report['status'] = 'passed'
        print('RIVET_CHAT_ADAPTERS_NATIVE_OK', flush=True)
    finally:
        for _, client, _ in clients:
            stop(client)
        if server is not None:
            stop(server)
        for stream in streams:
            stream.close()
        if report['status'] != 'passed':
            report['status'] = 'failed'
        report_path.write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
