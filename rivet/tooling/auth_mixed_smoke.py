"""Bounded synthetic game and HTTP logins into one isolated Auth server and database."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import time
import tomllib

from ci_runtime import build_or_restore, identity
from map_network import command, prepare, stop, stop_server, verify


def section(text, name, replacements):
    match = re.search(r'^\[' + re.escape(name) + r'\]\s*$', text, flags=re.M)
    if match is None:
        raise ValueError('Missing isolated configuration section: ' + name)
    end = text.find('\n[', match.end())
    if end < 0:
        end = len(text)
    block = text[match.start():end]
    for key, value in replacements.items():
        block, count = re.subn(r'^' + re.escape(key) + r'\s*=.*$', key + ' = ' + value, block, flags=re.M)
        if count != 1:
            raise ValueError('Missing or duplicate isolated configuration key: ' + key)
    return text[:match.start()] + block + text[end:]


def configure(root, work, database_port, database, port, http_port):
    init = prepare(root, work, database_port, database, port)
    path = work / 'server/config/rivet-server.toml'
    text = section(path.read_text(), 'auth', {'mode': '"base"'})
    text = section(text, 'api.http', {'enabled': 'true', 'bind': '"127.0.0.1"', 'port': str(http_port), 'workers': '6'})
    path.write_text(text)
    return init


def run(work, database_port, database, port, http_port, environment):
    config = tomllib.loads((work / 'server/config/rivet-server.toml').read_text())
    if (config['auth']['mode'] != 'base' or config['database']['host'] != '127.0.0.1'
            or config['database']['database'] != database or config['database']['port'] != database_port
            or not config['api']['http']['enabled'] or config['api']['http']['bind'] != '127.0.0.1'
            or config['api']['http']['port'] != http_port
            or 'server-ip=127.0.0.1\n' not in (work / 'server/server.properties').read_text()):
        raise ValueError('Only a matching loopback Auth/API test profile is accepted')
    if (work / 'server/world').exists():
        raise ValueError('Mixed Auth requires a fresh world and database')
    control = work / 'mixed-control'; control.mkdir(mode=0o700)
    env = dict(environment, RIVET_AUTH_MIXED='true', RIVET_AUTH_MIXED_CONTROL=str(control), RIVET_UI_SCREENSHOTS='false')
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    started = time.monotonic(); server = client = None
    report = dict(status='failed', scope='bounded instrumented functional workload; actual TLS/game/HTTP; synthetic accounts; no external provider')
    try:
        with (work / 'mixed-server.log').open('w') as output:
            server = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
                                      stdin=subprocess.PIPE, text=True, stdout=output, stderr=subprocess.STDOUT)
            deadline = time.monotonic() + 90
            while 'RIVET_AUTH_MIXED_READY ' not in (work / 'mixed-server.log').read_text(errors='replace'):
                if server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError('Mixed Auth failed before the password screen; see mixed-server.log')
                time.sleep(.1)
            with (work / 'mixed-client.log').open('w') as output_client:
                client = subprocess.Popen(command(work, java, 'client') + ['--username', 'RivetMixedAuth', '--width', '1280', '--height', '1024'],
                    cwd=work / 'client', env=dict(env, RIVET_AUTH_MIXED_ADDRESS='127.0.0.1:' + str(port)), stdout=output_client, stderr=subprocess.STDOUT)
                code = client.wait(timeout=90)
            verify(work / 'mixed-client.log', 'RIVET_AUTH_MIXED_OK realTls=true realHttp=true uuidPreserved=true')
            verify(work / 'mixed-server.log', 'RIVET_AUTH_MIXED_SERVER_OK actualHttp=true actualGame=true overlap=true bounded=true retry=true')
            if code != 0:
                raise RuntimeError('Mixed Auth client exited with ' + str(code))
            report['metrics'] = json.loads((control / 'metrics.json').read_text())
            if report['metrics']['status'] != 'passed':
                raise RuntimeError('Mixed Auth assertions incomplete')
            stop_server(server, work / 'mixed-server.log'); server = None
        report['status'] = 'passed'
        print('RIVET_AUTH_MIXED_NATIVE_OK game api bounded admission drain', flush=True)
    finally:
        try:
            if client is not None: stop(client)
            if server is not None: stop_server(server, work / 'mixed-server.log')
        finally:
            report['elapsedSeconds'] = round(time.monotonic() - started, 3)
            (work / 'mixed-report.json').write_text(json.dumps(report, indent=2) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--database', required=True)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--port', type=int, default=25707)
    parser.add_argument('--http-port', type=int, default=24507)
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('Use an isolated rivet_* database and RIVET_TEST_DB_PASSWORD')
    root = Path(__file__).resolve().parents[2]; work = args.work.resolve()
    if (work / 'server/world').exists() or (work / 'mixed-report.json').exists():
        parser.error('Use a fresh isolated profile')
    before = identity(root)
    init = configure(root, work, args.database_port, args.database, args.port, args.http_port)
    build_or_restore(root, work, init)
    if identity(root) != before:
        raise RuntimeError('Build inputs changed while preparing mixed Auth')
    (work / 'mixed-inputs.json').write_text(json.dumps(before, indent=2) + '\n')
    run(work, args.database_port, args.database, args.port, args.http_port, os.environ)


if __name__ == '__main__':
    main()
