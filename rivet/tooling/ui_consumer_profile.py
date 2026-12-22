"""Compare actual map/Trade/TAB consumers with a pinned text-cache baseline in new local profiles."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import time
import uuid

from backup_restore_smoke import LocalPostgres
from ci_runtime import PARTS, restore
from map_network import command, prepare, stop, stop_server, verify
from map_profile import validate_work


FAMILIES = ('UiTextMetrics', 'SkiaUiBackend')
PREFIX = Path('dev/abros/rivet/client')
# The instrumented pre-cache classes used for the original six-screen Q15 measurements.
# A source input ID alone is insufficient: accept only these exact owner class bytes.
BEFORE = {
    'UiTextMetrics.class': '6ff9bb45ea26684d83cbf36d486caecc5c8c8ab5d034abfe6a8ca4ae69b93494',
    'UiTextMetrics$1.class': '3470da3c77f547cff14b8d75a7feaef0729053a5e48e2a5ecff0811afd96b23c',
    'SkiaUiBackend.class': '4bd30c56d7cc00ff4ee47854f74f7fd727e78d78ae30819b7f1ba9046294fde1',
    'SkiaUiBackend$1.class': 'ec66c91785b7f8af08a3eb117fb0615cc99b5ae974317a61848772626afa7d4f',
    'SkiaUiBackend$State.class': '3f5a40e955fbda3ab20b14d44656f1eebd4dd146cac8d6d330757a8e28d9102e',
}
SCENES = ('worldmap-4096', 'trade-cards', 'trade-review-hover', 'tab-hud', 'tab-hover-scroll')
METRICS = ('renderWallNanos', 'renderCpuNanos', 'renderAllocatedBytes', 'frameIntervalNanos',
           'supportJni', 'advanceLoads', 'glyphStrings', 'batches', 'commands', 'glSnapshots', 'nativeFlushes', 'skiaDrawNanos')
LOADED = ('UiTextMetrics', 'SkiaUiBackend', 'UiFont', 'UiCanvas', 'UiRenderMetrics', 'TradeClient')


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def family_files(directory, families):
    return {path.name: sha(path) for path in (directory / PREFIX).glob('*.class')
            if path.stem.split('$')[0] in families}


def tree_files(directory):
    result = {}
    for path in directory.rglob('*'):
        if path.is_symlink():
            raise ValueError('Class/runtime proof must not follow symlinks')
        if path.is_file():
            result[path.relative_to(directory).as_posix()] = sha(path)
    return result


def fingerprint(files):
    return hashlib.sha256(json.dumps(files, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def prepare_before(current, baseline, destination):
    """Replace exactly two class families; never transplant the old core, resources or harness."""
    if destination.exists():
        raise ValueError('Before-class destination must be new')
    if family_files(baseline, FAMILIES) != BEFORE:
        raise ValueError('Baseline text owners do not match the pinned pre-cache bytes')
    for family in ('UiFont', 'UiCanvas', 'UiCanvasLifecycle', 'UiRenderMetrics'):
        left, right = family_files(current, (family,)), family_files(baseline, (family,))
        if not left or left != right:
            raise ValueError('Baseline/current instrumentation or shared font owner differs: ' + family)
    original = tree_files(current)
    shutil.copytree(current, destination)
    for path in (destination / PREFIX).glob('*.class'):
        if path.stem.split('$')[0] in FAMILIES:
            path.unlink()
    for name in BEFORE:
        shutil.copy2(baseline / PREFIX / name, destination / PREFIX / name)
    replaced = tree_files(destination)
    changed = {name for name in set(original) | set(replaced) if original.get(name) != replaced.get(name)}
    if not changed or any(Path(name).parent != PREFIX or Path(name).stem.split('$')[0] not in FAMILIES for name in changed):
        raise ValueError('Before overlay changed an unrelated production owner')
    return dict(allowedFamilies=list(FAMILIES), changedFiles=sorted(changed),
                currentOwners=family_files(current, FAMILIES), beforeOwners=BEFORE,
                currentMainSha256=fingerprint(original), beforeMainSha256=fingerprint(replaced),
                identicalOtherMainFiles=len(set(original) & set(replaced) - changed))


def plan(repeat, correctness):
    if repeat < (1 if correctness else 3):
        raise ValueError('Use at least three pairs for a performance comparison')
    return [(index + 1, variant) for index in range(repeat)
            for variant in (('before', 'current') if index % 2 == 0 else ('current', 'before'))]


def validate_record(record, variant, fixture_inputs, loaded_classes):
    if (record.get('variant') != variant or record.get('fixtureInputs') != fixture_inputs
            or record.get('warmFrames') != 120 or record.get('measuredFrames') != 240
            or record.get('fixedUnderlay') is not True or record.get('actualTradeTransport') is not True
            or record.get('directTerrainVerified') is not True
            or record.get('syntheticTabPlayers') != 96 or record.get('syntheticMapMarkers') != 4096 or record.get('tradeRows') != 14):
        raise ValueError('Consumer report does not identify the actual fixture/data/measurement')
    scenes = record.get('scenes', [])
    if tuple(row.get('scene') for row in scenes) != SCENES:
        raise ValueError('Missing or repeated actual consumer scene')
    for row in scenes:
        if any(row.get(flag) is not True for flag in ('endpointPixelsEqual', 'consumerAssertions', 'fontScopeRestored')):
            raise ValueError('Consumer correctness checks did not pass')
        if not re.fullmatch('[0-9a-f]{1,8}', row.get('pixelCrc32', '')):
            raise ValueError('Consumer pixel signature is missing')
        for metric in METRICS:
            values = row.get(metric, {})
            if (set(values) != {'mean', 'p50', 'p95', 'p99', 'max'} or any(
                    not isinstance(value, (int, float)) or isinstance(value, bool) or value < 0
                    or not math.isfinite(value) for value in values.values())):
                raise ValueError('Consumer metric is missing or invalid: ' + metric)
    if not re.fullmatch('[0-9a-f]{64}', record.get('tradeDatasetSha256', '')):
        raise ValueError('Trade dataset identity is missing')
    if not re.fullmatch('[0-9a-f]{1,8}', record.get('glyphPixelCrc', '')):
        raise ValueError('Styled/native fallback glyph evidence is missing')
    if record.get('loadedClasses') != loaded_classes or len(loaded_classes) != 7:
        raise ValueError('Actually loaded classes do not match the selected variant/common core')
    terrain = scenes[0].get('terrainCrc32', {})
    if not isinstance(terrain, dict) or len(terrain) < 9 or any(
            not isinstance(value, str) or not re.fullmatch('[0-9a-f]{1,8}', value) for value in terrain.values()):
        raise ValueError('Actual sampled terrain evidence is incomplete')
    return (record.get('glyphPixelCrc'), record['tradeDatasetSha256'], tuple(row['pixelCrc32'] for row in scenes),
            tuple(sorted(terrain.items())))


def free_port():
    with socket.socket() as reserved:
        reserved.bind(('127.0.0.1', 0))
        return reserved.getsockname()[1]


def configure(path, username):
    # Disable network publications: this benchmark needs only the local game connection.
    section, changed = '', set()
    lines = path.read_text().splitlines()
    for index, line in enumerate(lines):
        if line.startswith('['):
            section = line[1:-1]
        elif section in ('api.http', 'api.websocket', 'pack') and line.startswith('enabled ='):
            lines[index] = 'enabled = false'
            changed.add(section)
        elif section == 'database' and line.startswith('username ='):
            lines[index] = 'username = ' + json.dumps(username)
            changed.add(section)
    if changed != {'api.http', 'api.websocket', 'pack', 'database'}:
        raise ValueError('Consumer fixture configuration is incomplete')
    path.write_text('\n'.join(lines) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--runtime', required=True, type=Path)
    parser.add_argument('--before-runtime', required=True, type=Path)
    parser.add_argument('--repeat', type=int, default=3)
    parser.add_argument('--correctness', action='store_true', help='Permit one pair; no performance conclusion')
    parser.add_argument('--database-port', type=int, default=5432)
    args = parser.parse_args()
    runs = plan(args.repeat, args.correctness)
    if not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('RIVET_TEST_DB_PASSWORD is required for a new isolated local database')
    if not 1 <= args.database_port <= 65535:
        parser.error('Invalid database port')
    work = validate_work(args.work)
    root = Path(__file__).resolve().parents[2]
    runtime, baseline = args.runtime.resolve(), args.before_runtime.resolve()
    # Strict dirty-input identity is retained. A frozen local experiment must provide a separate,
    # exact-byte verified wrapper and record its fixture overlay rather than relabel old inputs.
    work.mkdir(parents=True, exist_ok=True)
    restore(root, runtime, work)
    main_classes = work / 'build/mod/classes/java/main'
    before_classes = work / 'before-main'
    proof = prepare_before(main_classes, baseline / 'build/mod/classes/java/main', before_classes)
    common = {}
    for part in PARTS:
        if part == 'mod/classes/java/main':
            continue
        directory = work / 'build' / part
        if directory.exists():
            common.update({part + '/' + name: digest for name, digest in tree_files(directory).items()})
    proof.update(commonFilesSha256=fingerprint(common), commonFiles=len(common),
                 fixtureInputs=fingerprint({name: digest for name, digest in common.items()
                     if name.startswith('mod/classes/java/uiHarness/') and Path(name).stem.split('$')[0]
                     in ('UiConsumerHarness', 'UiConsumerFixture', 'UiPerformanceHarness')}),
                 runtime=json.loads((runtime / 'runtime.json').read_text()), correctnessOnly=args.correctness)
    (work / 'consumer-provenance.json').write_text(json.dumps(proof, indent=2) + '\n')
    env = dict(os.environ, RIVET_UI_RENDER_STRICT='true', RIVET_UI_SCREENSHOTS='false',
               RIVET_MAP_FRAME_SERVER='true', RIVET_UI_CONSUMER_SERVER='true', RIVET_UI_CONSUMER_ANCHOR=str(int(time.time() * 1000)))
    database = 'rivet_ui_' + uuid.uuid4().hex
    postgres = LocalPostgres('127.0.0.1', args.database_port, env.get('RIVET_TEST_DB_USER', 'rivet_test'), None, env)
    postgres.run('createdb', database, capture_output=True)
    port = free_port()
    prepare(root, work, args.database_port, database, port)
    configure(work / 'server/config/rivet-server.toml', env.get('RIVET_TEST_DB_USER', 'rivet_test'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    def modules(main):
        return os.pathsep.join('rivet%%' + str(path) for path in [main, *(
            work / 'build' / part for part in PARTS if part != 'mod/classes/java/main' and part != 'mod/compatibility-tests')])
    env['MOD_CLASSES'] = modules(main_classes)
    records, server, reference = [], None, None
    log = work / 'server-console.log'
    try:
        with log.open('w') as output:
            server = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
                                      stdin=subprocess.PIPE, text=True, stdout=output, stderr=subprocess.STDOUT)
        deadline = time.monotonic() + 150
        while True:
            content = log.read_text(errors='replace')
            if 'Done (' in content and 'RIVET_MAP_FRAME_SERVER_READY' in content:
                break
            if server.poll() is not None or time.monotonic() > deadline or re.search(r'RIVET_\w+FAILED', content):
                raise RuntimeError('UI consumer server did not start; see ' + str(log))
            time.sleep(.5)
        for repeat, variant in runs:
            profile = work / f'client-{repeat}-{variant}'
            profile.mkdir()
            (profile / 'options.txt').write_text('onboardAccessibility:false\nlang:ru_ru\nguiScale:2\npauseOnLostFocus:false\nenableVsync:false\nmaxFps:260\nrenderDistance:2\nsimulationDistance:5\n')
            selected = before_classes if variant == 'before' else main_classes
            loaded = {'dev.abros.rivet.client.' + owner: sha(selected / PREFIX / (owner + '.class')) for owner in LOADED}
            loaded['dev.abros.rivet.core.trade.TradeRepository'] = sha(work / 'build/core/classes/java/main/dev/abros/rivet/core/trade/TradeRepository.class')
            child = dict(env, MOD_CLASSES=modules(selected), RIVET_UI_CONSUMER_CLASSES=json.dumps(loaded),
                         RIVET_UI_CONSUMER_ADDRESS='127.0.0.1:' + str(port), RIVET_UI_CONSUMER_VARIANT=variant,
                         RIVET_UI_CONSUMER_FIXTURE_INPUTS=proof['fixtureInputs'], RIVET_UI_BENCH_OUTPUT=str(profile / 'metrics.json'),
                         RIVET_UI_BENCH_INPUTS=proof['beforeMainSha256'] if variant == 'before' else proof['currentMainSha256'])
            argv = command(work, java, 'client')
            argv = argv[:-1] + ['-Xms256m', '-Xmx2g'] + argv[-1:] + ['--username', 'RivetMapTest', '--width', '1280', '--height', '1024']
            client_log = profile / 'console.log'
            with client_log.open('w') as output:
                subprocess.run(argv, cwd=profile, env=child, stdout=output, stderr=subprocess.STDOUT, check=True, timeout=300)
            verify(client_log, 'RIVET_UI_CONSUMER_OK')
            record = json.loads((profile / 'metrics.json').read_text())
            signature = validate_record(record, variant, proof['fixtureInputs'], loaded)
            if reference is not None and reference != signature:
                raise ValueError('Consumer pixels or native Trade dataset differ between variants/processes')
            reference = signature
            record['repeat'] = repeat; records.append(record)
            (work / 'measurements.json').write_text(json.dumps(dict(provenance=proof, samples=records), indent=2) + '\n')
            print(f'UI consumers {repeat}/{args.repeat} {variant} passed', flush=True)
        stop_server(server, log); server = None
    finally:
        if server is not None:
            stop(server)
        # Preserve the profile, worlds, database and partial evidence on every failure.
        (work / 'stand.json').write_text(json.dumps(dict(database=database, gamePort=port, retained=True), indent=2) + '\n')


if __name__ == '__main__':
    main()
