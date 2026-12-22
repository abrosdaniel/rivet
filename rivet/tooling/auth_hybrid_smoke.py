"""Real TLS/Auth sessions with a controlled external proof responder; no Microsoft credentials."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import tomllib

from ci_runtime import build_or_restore, identity
from map_network import command, prepare, stop, stop_server, verify

CASES = ('revoke', 'block-unblock', 'unlink', 'reset', 'provider-null', 'provider-name',
         'provider-failure', 'timeout-late', 'totp', 'reconnect')
CLIENT_OK = 'RIVET_AUTH_HYBRID_OK initialDenied=true freshAccepted=true uuidPreserved=true realTls=true external=controlled-local'


def configure(root, work, database_port, database, port):
    init = prepare(root, work, database_port, database, port)
    path = work / 'server/config/rivet-server.toml'
    text = path.read_text()
    match = re.search(r'^\[auth\]\s*$', text, flags=re.M)
    if match is None:
        raise ValueError('Auth test section is missing')
    start = match.start()
    end = text.find('\n[', start + 1)
    if end < 0:
        end = len(text)
    auth = text[start:end]
    if 'mode = "false"' not in auth:
        raise ValueError('Expected the isolated Auth-off template')
    path.write_text(text[:start] + auth.replace('mode = "false"', 'mode = "hybrid"', 1) + text[end:])
    return init


def run(work, scenario, database_port, database, port, environment):
    config = tomllib.loads((work / 'server/config/rivet-server.toml').read_text())
    if (config['auth']['mode'] != 'hybrid' or config['database']['host'] != '127.0.0.1'
            or config['database']['database'] != database or config['database']['port'] != database_port
            or 'server-ip=127.0.0.1\n' not in (work / 'server/server.properties').read_text()):
        raise ValueError('Only the matching loopback hybrid test profile is accepted')
    if (work / 'server/world').exists():
        raise ValueError('Hybrid fixture requires a new world and database')
    env = dict(environment, RIVET_AUTH_HYBRID_CASE=scenario, RIVET_UI_SCREENSHOTS='false')
    control = work / 'hybrid-control'
    control.mkdir(mode=0o700)
    env['RIVET_AUTH_HYBRID_CONTROL'] = str(control)
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    started = time.monotonic()
    report = dict(status='failed', scenario=scenario,
                  scope='controlled external proof; actual TLS, configuration session, SQL revocation and world admission')
    server = client = None
    try:
        with (work / 'hybrid-server.log').open('w') as output:
            server = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
                                      stdin=subprocess.PIPE, text=True, stdout=output, stderr=subprocess.STDOUT)
            deadline = time.monotonic() + 90
            while 'RIVET_AUTH_HYBRID_READY case=' + scenario not in (work / 'hybrid-server.log').read_text(errors='replace'):
                if server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError('Hybrid fixture failed before its real Auth session; see hybrid-server.log')
                time.sleep(.1)
            with (work / 'hybrid-client.log').open('w') as client_log:
                client = subprocess.Popen(command(work, java, 'client') + ['--username', 'RivetHybrid', '--width', '1280', '--height', '1024'],
                                          cwd=work / 'client', env=dict(env, RIVET_AUTH_HYBRID_ADDRESS='127.0.0.1:' + str(port)),
                                          stdout=client_log, stderr=subprocess.STDOUT)
                code = client.wait(timeout=90)
            verify(work / 'hybrid-client.log', CLIENT_OK)
            verify(work / 'hybrid-server.log', 'RIVET_AUTH_HYBRID_PROOF_BARRIER case=' + scenario)
            if scenario == 'timeout-late':
                verify(work / 'hybrid-server.log', 'RIVET_AUTH_HYBRID_LATE_RETURNED timeout=true')
            if scenario == 'reconnect':
                verify(work / 'hybrid-server.log', 'RIVET_AUTH_HYBRID_LATE_RETURNED cancelled=true')
                verify(work / 'hybrid-client.log', 'RIVET_AUTH_HYBRID_CANCELLED_IGNORED newChallenge=true currentSessionPreserved=true')
            if code != 0:
                raise RuntimeError('Hybrid client failed with exit code ' + str(code))
            stop_server(server, work / 'hybrid-server.log')
            server = None
        report['status'] = 'passed'
        print('RIVET_AUTH_HYBRID_NATIVE_OK case=' + scenario, flush=True)
    finally:
        try:
            if client is not None:
                stop(client)
            if server is not None:
                stop_server(server, work / 'hybrid-server.log')
        finally:
            report['elapsedSeconds'] = round(time.monotonic() - started, 3)
            (work / 'hybrid-report.json').write_text(json.dumps(report, indent=2) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--case', required=True, choices=CASES)
    parser.add_argument('--database', required=True)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--port', type=int, default=25687)
    parser.add_argument('--prepare-only', action='store_true')
    parser.add_argument('--prepared', action='store_true')
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('Use an isolated rivet_* database and RIVET_TEST_DB_PASSWORD')
    if args.prepared and args.prepare_only:
        parser.error('Choose either prepared or prepare-only')
    root = Path(__file__).resolve().parents[2]
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=True)
    current = identity(root)
    if args.prepared:
        if json.loads((work / 'hybrid-inputs.json').read_text()) != current:
            parser.error('Prepared hybrid inputs no longer match this checkout')
    else:
        if (work / 'server/world').exists():
            parser.error('Use a fresh isolated hybrid profile')
        init = configure(root, work, args.database_port, args.database, args.port)
        build_or_restore(root, work, init)
        if identity(root) != current:
            parser.error('Hybrid inputs changed during preparation')
        (work / 'hybrid-inputs.json').write_text(json.dumps(current, indent=2) + '\n')
    if not args.prepare_only:
        run(work, args.case, args.database_port, args.database, args.port, os.environ)


if __name__ == '__main__':
    main()
