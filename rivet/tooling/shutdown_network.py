"""Stop a disposable real server while selected workers ignore interruption."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import time

from ci_runtime import build_or_restore
from map_network import command, prepare, stop, verify


def configure(text, scope, pack_port):
    """Change only this fresh fixture; fail on drift instead of silently testing disabled modules."""
    def replace(section, key, value, source):
        pattern = r'(?ms)(^\[' + re.escape(section) + r'\]\s*\n(?:(?!^\[).)*?^' + re.escape(key) + r'\s*=\s*)[^\n]+'
        result, count = re.subn(pattern, lambda match: match[1] + value, source, count=1)
        if count != 1:
            raise ValueError(f'Shutdown fixture missing {section}.{key}')
        return result
    text = replace('pack', 'enabled', 'true' if scope == 'storage' else 'false', text)
    text = replace('auth', 'mode', '"base"' if scope == 'modules' else '"false"', text)
    text = replace('api.terrain', 'enabled', 'true' if scope == 'storage' else 'false', text)
    return replace('pack.network', 'port', str(pack_port), text)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('work', type=Path)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--database', default='rivet_test')
    parser.add_argument('--port', type=int, default=25583)
    parser.add_argument('--pack-port', type=int, default=25584)
    parser.add_argument('--prepared', action='store_true', help='Use an already prepared disposable fixture')
    parser.add_argument('--scope', choices=('data', 'modules', 'storage'), default='data')
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    work = args.work.resolve()
    if not args.prepared:
        if (work / 'server/server.properties').exists():
            raise ValueError('Shutdown fixture requires a fresh directory')
        work.mkdir(parents=True, exist_ok=True)
        init = prepare(root, work, args.database_port, args.database, args.port)
        config = work / 'server/config/rivet-server.toml'
        config.write_text(configure(config.read_text(), args.scope, args.pack_port))
        build_or_restore(root, work, init)
    env = dict(os.environ, RIVET_SHUTDOWN_FIXTURE='true' if args.scope == 'data' else args.scope)
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    started = time.monotonic()
    status = 'failed'
    process = None
    try:
        with (work / 'shutdown.log').open('w') as output:
            process = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
                                       stdout=output, stderr=subprocess.STDOUT)
            result = process.wait(timeout=180)
        verify(work / 'shutdown.log', 'RIVET_SHUTDOWN_OK')
        if result != 0:
            raise RuntimeError(f'Shutdown fixture exited with {result}')
        status = 'passed'
        print('RIVET_SHUTDOWN_NETWORK_OK', flush=True)
    finally:
        if process is not None:
            stop(process)
        (work / 'scenario-metrics.json').write_text(json.dumps({
            'suite': 'shutdown', 'scope': args.scope, 'status': status,
            'elapsedSeconds': round(time.monotonic() - started, 3),
        }, indent=2) + '\n')


if __name__ == '__main__':
    main()
