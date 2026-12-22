"""Native NBT, maintenance and worker checks for Trade storage; no installed client is used."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import time
import tomllib

from ci_runtime import build_or_restore
from map_network import command, prepare, stop, verify


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--database', required=True)
    parser.add_argument('--port', type=int, default=25681)
    parser.add_argument('--prepared', action='store_true')
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database):
        parser.error('Use an isolated rivet_* test database')
    root = Path(__file__).resolve().parents[2]
    work = args.work.resolve()
    if (work / 'server/world').exists():
        parser.error('Trade storage fixture requires a fresh isolated world')
    if not args.prepared:
        work.mkdir(parents=True, exist_ok=True)
        init = prepare(root, work, args.database_port, args.database, args.port)
        build_or_restore(root, work, init)
    settings = tomllib.loads((work / 'server/config/rivet-server.toml').read_text())
    if (settings['database']['host'] != '127.0.0.1' or settings['database']['database'] != args.database
            or settings['database']['port'] != args.database_port
            or 'server-ip=127.0.0.1\n' not in (work / 'server/server.properties').read_text()):
        parser.error('Only the matching loopback test profile is accepted')
    env = dict(os.environ, RIVET_TRADE_STORAGE_FIXTURE='true')
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    started = time.monotonic()
    status, process = 'failed', None
    try:
        with (work / 'trade-storage.log').open('w') as output:
            process = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
                                       stdout=output, stderr=subprocess.STDOUT)
            result = process.wait(timeout=180)
        verify(work / 'trade-storage.log', 'RIVET_TRADE_STORAGE_NATIVE_OK checks=12')
        if result != 0:
            raise RuntimeError('Native Trade storage fixture failed with exit code ' + str(result))
        status = 'passed'
        print('RIVET_TRADE_STORAGE_NATIVE_OK checks=12', flush=True)
    finally:
        if process is not None:
            stop(process)
        (work / 'trade-storage-report.json').write_text(json.dumps(dict(
            suite='trade-storage', status=status, checks=12,
            scope='native NBT and IO-owner lifecycle; not the game inventory/entity crash matrix',
            elapsedSeconds=round(time.monotonic() - started, 3)), indent=2) + '\n')


if __name__ == '__main__':
    main()
