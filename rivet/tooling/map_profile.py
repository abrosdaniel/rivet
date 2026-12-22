"""Measure radar portraits or check derived-map work in isolated native profiles."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import time
from ci_runtime import restore
from map_network import command, prepare, stop, verify


SCENARIOS = {
    'radar': ('RIVET_MOB_BENCH_ADDRESS', 'RIVET_MOB_PERFORMANCE_OK', 240),
    'cancel': ('RIVET_MAP_CANCEL_ADDRESS', 'RIVET_MAP_CANCEL_OK', 120),
    'icons': ('RIVET_MOB_ICONS_ADDRESS', 'RIVET_MOB_ICONS_OK', 180),
    'terrain': ('RIVET_MAP_TERRAIN_ADDRESS', 'RIVET_TERRAIN_OK', 300),
    'mixed': ('RIVET_MOB_BENCH_ADDRESS', 'RIVET_MAP_FRAME_PERFORMANCE_OK', 240),
}


def measurement_plan(scenario, repeat, policy):
    if repeat < 1 or scenario in ('radar', 'mixed') and repeat < 3:
        raise ValueError('Use at least three performance measurements, or one correctness check')
    variants = ('accounting', 'shared') if scenario == 'mixed' and policy == 'both' else (policy,)
    # Alternate process order to reduce warm-machine and driver-cache bias.
    return [(index + 1, variant) for index in range(repeat)
            for variant in (variants if index % 2 == 0 else tuple(reversed(variants)))]


def validate_mixed(metrics, policy):
    if (metrics.get('framePolicy') != policy or len(metrics.get('waves', ())) != 8
            or metrics.get('profilingDisabledOutsideMeasurement') is not True):
        raise ValueError('Mixed fixture policy or measured wave count is missing')
    reference = None
    for wave in metrics['waves']:
        mixed = wave.get('mixed', {})
        if (mixed.get('policy') != policy or mixed.get('terrainTiles') != 9
                or mixed.get('regionUploads') != 24 or mixed.get('minimapUploads') != 1
                or mixed.get('uploadedPixelsPreserved') is not True
                or mixed.get('explorationPreserved') is not True
                or mixed.get('tickChargesPreserved') is not True or mixed.get('accountedTicks', 0) < 1
                or mixed.get('neighborBiomeInvalidation') is not True or mixed.get('partialScanRestarted') is not True
                or mixed.get('uninterruptibleUnitsIncluded') is not True):
            raise ValueError('Mixed fixture did not prove all native consumers and retained data')
        if any(not 1 <= mixed.get(name, 0) <= metrics['framesPerWave'] for name in (
                'sampleConvergenceFrame', 'uploadConvergenceFrame', 'portraitConvergenceFrame', 'allConvergenceFrame')):
            raise ValueError('Mixed fixture did not converge')
        stages = mixed.get('stageWork', {})
        if any(stages.get(kind, {}).get('admitted', 0) <= 0 for kind in ('SAMPLE', 'UPLOAD', 'PORTRAIT')):
            raise ValueError('Mixed fixture omitted a work class')
        signature = (wave.get('pixelCrc32', {}), mixed.get('terrainCrc32', {}))
        if len(signature[0]) != 20 or len(signature[1]) != 9:
            raise ValueError('Mixed fixture pixel evidence is incomplete')
        if reference is not None and signature != reference:
            raise ValueError('Mixed fixture pixels changed across measured waves')
        reference = signature
    return reference


def validate_work(path):
    work = path.resolve()
    if work.exists() and (not work.is_dir() or any(
            item.name != 'build' or not item.is_dir() or item.is_symlink() for item in work.iterdir())):
        raise ValueError('Use new profiles; only an existing prepared build directory is allowed')
    return work


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--scenario', choices=tuple(SCENARIOS), required=True)
    parser.add_argument('--repeat', type=int, default=3)
    parser.add_argument('--policy', choices=('accounting', 'shared', 'both'), default='both',
                        help='Mixed scenario only; both policies use the same compiled runtime')
    parser.add_argument('--database', default='rivet_test')
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--port', type=int, default=25589)
    parser.add_argument('--pack-port', type=int, default=25591)
    args = parser.parse_args()
    try:
        plan = measurement_plan(args.scenario, args.repeat, args.policy)
    except ValueError as error:
        parser.error(str(error))
    if not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('RIVET_TEST_DB_PASSWORD must identify a separate test database')
    if any(not 1 <= port <= 65535 for port in (args.port, args.pack_port, args.database_port)) or args.port == args.pack_port:
        parser.error('Use valid, distinct game and Builder ports')
    try:
        work = validate_work(args.work)
    except ValueError as error:
        parser.error(str(error))
    root = Path(__file__).resolve().parents[2]
    prepare(root, work, args.database_port, args.database, args.port)
    restore(root, args.runtime.resolve(), work)
    config = work / 'server/config/rivet-server.toml'
    text = config.read_text()
    section = re.search(r'(?ms)^\[pack.network\]\n.*?(?=^\[|\Z)', text)
    if section is None:
        raise ValueError('Missing Builder network configuration')
    network = re.sub(r'(?m)^(port|publicPort) = \d+$', lambda m: m[1] + ' = ' + str(args.pack_port), section[0])
    config.write_text(text[:section.start()] + network + text[section.end():])
    env = dict(os.environ, RIVET_UI_RENDER_STRICT='true', RIVET_UI_SCREENSHOTS='false')
    if args.scenario == 'mixed':
        env['RIVET_MAP_FRAME_SERVER'] = 'true'
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    variable, marker, timeout = SCENARIOS[args.scenario]
    records, server = [], None
    try:
        log = work / 'server-console.log'
        with log.open('w') as output:
            server = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
                                      stdout=output, stderr=subprocess.STDOUT)
        deadline = time.monotonic() + 150
        while ('Done (' not in log.read_text(errors='replace') or args.scenario == 'mixed'
               and 'RIVET_MAP_FRAME_SERVER_READY' not in log.read_text(errors='replace')):
            if server.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError('Test server did not start; inspect ' + str(log))
            time.sleep(.5)
        mixed_reference = None
        for repeat, policy in plan:
            profile = work / ('client-' + str(repeat) + ('-' + policy if args.scenario == 'mixed' else ''))
            (profile / 'config').mkdir(parents=True)
            (profile / 'options.txt').write_text('onboardAccessibility:false\nlang:ru_ru\nguiScale:2\n'
                'pauseOnLostFocus:false\nenableVsync:false\nmaxFps:260\nrenderDistance:2\nsimulationDistance:5\n')
            child = dict(env)
            child[variable] = '127.0.0.1:' + str(args.port)
            child['RIVET_MOB_BENCH_OUTPUT'] = str(profile / 'metrics.json')
            child['RIVET_MAP_CANCEL_OUTPUT'] = str(profile / 'metrics.json')
            if args.scenario == 'mixed':
                child['RIVET_MAP_FRAME_POLICY'] = policy
            argv = command(work, java, 'client')
            argv = argv[:-1] + ['-Xms256m', '-Xmx2g'] + argv[-1:] + [
                '--username', 'RivetMapTest', '--width', '1280', '--height', '1024']
            client_log = profile / 'console.log'
            with client_log.open('w') as output:
                subprocess.run(argv, cwd=profile, env=child, stdout=output, stderr=subprocess.STDOUT,
                               check=True, timeout=timeout)
            verify(client_log, marker)
            metrics = profile / 'metrics.json'
            if metrics.exists():
                record = json.loads(metrics.read_text())
                if args.scenario == 'mixed':
                    signature = validate_mixed(record, policy)
                    if mixed_reference is not None and signature != mixed_reference:
                        raise ValueError('Mixed fixture pixels differ across policy/process variants')
                    mixed_reference = signature
                records.append(record)
            elif args.scenario == 'mixed':
                raise ValueError('Mixed fixture did not produce metrics')
            print(f'{args.scenario}: sample {repeat}/{args.repeat} {policy if args.scenario == "mixed" else ""} passed', flush=True)
    finally:
        if server is not None:
            stop(server)
        if records:
            identity = json.loads((args.runtime / 'runtime.json').read_text())
            (work / 'measurements.json').write_text(json.dumps(dict(runtime=identity, scenario=args.scenario,
                samples=records), indent=2) + '\n')


if __name__ == '__main__':
    main()
