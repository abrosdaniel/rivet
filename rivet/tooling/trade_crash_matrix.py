"""Complete native Trade crash matrix, split into balanced independent CI shards.

Every case uses a new world and a pre-created rivet_trade_crash_* database.
A matching exported runtime is mandatory: this runner never recompiles Minecraft.
"""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

from ci_runtime import identity

CASES = {
    'drop': ('drop', ()), 'drag': ('drag', ()), 'cursor': ('cursor', ()),
    **{fault.replace('-', '_'): ('drop', ('--fault', fault)) for fault in (
        'serialize', 'write', 'sync', 'after-write', 'after-sync', 'autosave',
        'uuid', 'marker', 'chunk', 'join-uuid', 'join-marker', 'join-items')},
    'far': ('drop', ('--fault', 'after-sync', '--far')),
    'drag_sync': ('drag', ('--fault', 'sync')),
    **{('vanilla_' if vanilla else 'trade_') + boundary.replace('-', '_'):
       ('drop', ('--pickup', boundary) + (('--vanilla',) if vanilla else ()))
       for boundary in ('before', 'after', 'player-save') for vanilla in (False, True)},
}
# Existing isolated runs take roughly 43–47 s per case. Spread clean transfers,
# failure boundaries and native controls across 6/6/6/5 cases, without filtering.
SHARDS = (
    ('drop', 'serialize', 'after_sync', 'chunk', 'trade_before', 'vanilla_after'),
    ('drag', 'write', 'autosave', 'join_uuid', 'trade_after', 'vanilla_player_save'),
    ('cursor', 'sync', 'uuid', 'join_marker', 'trade_player_save', 'far'),
    ('after_write', 'marker', 'join_items', 'drag_sync', 'vanilla_before'),
)


def selected(shard):
    return tuple(CASES) if shard == 'all' else SHARDS[int(shard)]


def database(prefix, case):
    if not re.fullmatch(r'rivet_trade_crash_[a-z0-9_]{1,20}', prefix):
        raise ValueError('Use a dedicated rivet_trade_crash_* database prefix')
    result = prefix + '_' + case
    if len(result) > 63:
        raise ValueError('Trade test database name exceeds PostgreSQL identifier limit')
    return result


def run(root, work, shard, prefix, port, env, *, prepare_only=False, prepared=False):
    if not env.get('RIVET_TEST_RUNTIME'):
        raise ValueError('Crash matrix requires a prepared runtime; repeated Gradle preparation is forbidden')
    runtime = Path(env['RIVET_TEST_RUNTIME']).resolve()
    manifest = json.loads((runtime / 'runtime.json').read_text())
    if manifest != identity(root):
        raise ValueError('Crash runtime does not match this checkout/platform')
    names = selected(shard)
    databases = {name: database(prefix, name) for name in names}
    frozen = dict(schema=1, runtime=manifest, cases=list(names), shard=shard, databasePrefix=prefix, databasePort=port)
    if prepared:
        if prepare_only or json.loads((work / 'matrix-prepared.json').read_text()) != frozen:
            raise ValueError('Prepared Trade crash matrix identity differs')
        if any(not (work / name / 'crash-fixture.json').is_file() or (work / name / 'server/world').exists() for name in names):
            raise ValueError('Prepared Trade crash matrix is incomplete or already used')
    else:
        work.mkdir(parents=True, exist_ok=False)
    results = []
    report = dict(schema=1, shard=shard, expected=list(names), inputs=manifest['inputs'], status='failed', cases=results)
    started = time.monotonic()
    try:
        # Freeze every case before starting a JVM. Later execution uses its immutable
        # prepared manifest, so no case observes source edits made during the matrix.
        if not prepared:
            for name in names:
                operation, flags = CASES[name]; target = work / name
                with (work / (name + '-prepare.log')).open('w') as output:
                    preparation = subprocess.run([sys.executable, str(root / 'rivet/tooling/trade_crash.py'),
                        str(target), '--database-port', str(port), '--database', databases[name],
                        '--operation', operation, *flags, '--prepare-only'], env=env, stdout=output, stderr=subprocess.STDOUT)
                if preparation.returncode or not (target / 'crash-fixture.json').is_file() or (target / 'server/world').exists():
                    raise RuntimeError('Native Trade crash preparation failed: ' + name)
            (work / 'matrix-prepared.json').write_text(json.dumps(frozen, indent=2) + '\n')
            print('RIVET_TRADE_CRASH_MATRIX_PREPARED shard=' + shard + ' cases=' + str(len(names)), flush=True)
        if prepare_only:
            report['status'] = 'prepared'
            return
        for name in names:
            operation, flags = CASES[name]
            target = work / name
            case_started = time.monotonic()
            record = dict(case=name, status='failed'); results.append(record)
            try:
                with (work / (name + '.log')).open('w') as output:
                    completed = subprocess.run([sys.executable, str(root / 'rivet/tooling/trade_crash.py'),
                        str(target), '--database-port', str(port), '--database', databases[name],
                        '--operation', operation, *flags, '--prepared'], env=env, stdout=output, stderr=subprocess.STDOUT)
                record['exitCode'] = completed.returncode
                if completed.returncode:
                    raise RuntimeError('Native Trade crash case failed: ' + name)
                text = (work / (name + '.log')).read_text(errors='replace')
                if 'RIVET_TRADE_CRASH_OK ' not in text or ' storage=v2' not in text:
                    raise RuntimeError('Native Trade crash case did not prove its completion: ' + name)
                proof = json.loads((target / 'kill-proof.json').read_text())
                if proof.get('exitCode') != -9:
                    raise RuntimeError('Native Trade crash case was not killed with SIGKILL: ' + name)
                record['status'] = 'passed'
            finally:
                record['seconds'] = round(time.monotonic() - case_started, 3)
                (work / 'matrix-metrics.json').write_text(json.dumps(report, indent=2) + '\n')
        if len(results) != len(names) or any(row['status'] != 'passed' for row in results):
            raise RuntimeError('Trade crash shard is incomplete')
        report['status'] = 'passed'
        print('RIVET_TRADE_CRASH_MATRIX_OK shard=' + shard + ' cases=' + str(len(results)), flush=True)
    finally:
        report['seconds'] = round(time.monotonic() - started, 3)
        (work / 'matrix-metrics.json').write_text(json.dumps(report, indent=2) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--shard', choices=('all', '0', '1', '2', '3'), default='all')
    parser.add_argument('--database-prefix', default='rivet_trade_crash_ci')
    parser.add_argument('--database-port', type=int, default=5432)
    stage = parser.add_mutually_exclusive_group()
    stage.add_argument('--prepare-only', action='store_true', help='Freeze every case without starting Minecraft')
    stage.add_argument('--prepared', action='store_true', help='Use the exact previously frozen matrix and runtime')
    parser.add_argument('--list-databases', action='store_true', help='Print the safe database names to create before running')
    args = parser.parse_args()
    if args.list_databases:
        for name in selected(args.shard):
            print(database(args.database_prefix, name))
        return
    if not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('RIVET_TEST_DB_PASSWORD is required for the isolated fixture')
    run(Path(__file__).resolve().parents[2], args.work.resolve(), args.shard,
        args.database_prefix, args.database_port, dict(os.environ), prepare_only=args.prepare_only, prepared=args.prepared)


if __name__ == '__main__':
    main()
