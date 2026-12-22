"""Two real administrators: committed report changes must refresh the other open queue."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time
import uuid

from ci_runtime import build_or_restore
from map_network import prepare, command, stop, stop_server, verify
from map_profile import validate_work


def wait(process, path, marker, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        text = path.read_text(errors='replace')
        if re.search(r'RIVET_[A-Z0-9_]*FAILED\b', text):
            raise RuntimeError('Reports scenario failed; see ' + str(path))
        if marker in text:
            return
        if process.poll() is not None:
            raise RuntimeError('Reports client/server exited early; see ' + str(path))
        time.sleep(.25)
    raise TimeoutError('Reports scenario deadline; see ' + str(path))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--database', required=True)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--game-port', type=int, default=25596)
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('Use an isolated rivet_* database and RIVET_TEST_DB_PASSWORD')
    root = Path(__file__).resolve().parents[2]
    work = validate_work(args.work); work.mkdir(parents=True, exist_ok=True)
    init = prepare(root, work, args.database_port, args.database, args.game_port)
    build_or_restore(root, work, init)
    names = ('RivetReportA', 'RivetReportB')
    operators = [dict(uuid=str(uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3)),
                      name=name, level=4, bypassesPlayerLimit=True) for name in names]
    (work / 'server/ops.json').write_text(json.dumps(operators))
    shutil.copytree(work / 'client', work / 'mutator')
    env = dict(os.environ, RIVET_REPORTS_FIXTURE='true')
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / p) for p in
        ('mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
         'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    report = dict(schema=1, status='running', scenarios=['two-administrator-open-queue', 'retention-open-queue', 'revoked-stale-subscription'])
    clients, streams = [], []
    server = None; failure = None; began = time.monotonic()
    try:
        log = (work / 'server.log').open('w'); streams.append(log)
        server = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
            stdin=subprocess.PIPE, text=True, stdout=log, stderr=subprocess.STDOUT)
        wait(server, work / 'server.log', 'Done (', 120)
        for side, role, name in (('client', 'observer', names[0]), ('mutator', 'mutator', names[1])):
            path = work / (side + '.log'); stream = path.open('w'); streams.append(stream)
            settings = dict(env, RIVET_UI_SCREENSHOTS='false', RIVET_REPORTS_ROLE=role,
                RIVET_REPORTS_ADDRESS='127.0.0.1:' + str(args.game_port))
            client = subprocess.Popen(command(work, java, 'client') + ['--username', name, '--width', '1280', '--height', '1024'],
                cwd=work / side, env=settings, stdout=stream, stderr=subprocess.STDOUT)
            clients.append(client)
            if role == 'observer':wait(client, path, 'RIVET_REPORTS_WATCH_READY', 120)
        wait(clients[0], work / 'client.log', 'RIVET_REPORTS_CLIENT_OK', 120)
        for client, side in zip(clients, ('client', 'mutator')):
            client.wait(timeout=20)
            if client.returncode != 0:raise RuntimeError('Reports client failed: ' + side)
            verify(work / (side + '.log'), 'RIVET_REPORTS_CLIENT_OK')
        verify(work / 'server.log', 'RIVET_REPORTS_SERVER_OK')
        verify(work / 'server.log', 'RIVET_REPORTS_RETENTION_COMMITTED')
        report['status'] = 'passed'
        print('RIVET_REPORTS_NATIVE_OK', flush=True)
    except BaseException as error:
        failure = error
        raise
    finally:
        for client in clients:stop(client)
        try:
            if server is not None:stop_server(server, work / 'server.log')
        except BaseException as error:
            report['status'] = 'failed'
            if failure is not None:failure.add_note(str(error))
            else:raise
        finally:
            for stream in streams:stream.close()
            if report['status'] != 'passed':report['status'] = 'failed'
            report['seconds'] = time.monotonic() - began
            (work / 'reports-report.json').write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':main()
