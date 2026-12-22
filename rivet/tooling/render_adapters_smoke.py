"""Exact render-mod matrix: Emotecraft/3D layers, Freecam and server-side Elite Holograms."""
import argparse
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import time
import zipfile

from adapter_fixtures import read_manifest, verify as verify_fixtures, install
from ci_runtime import build_or_restore
from map_network import prepare, command, stop, verify
from chat_adapters_smoke import wait_for

CASES = ('upstream', 'normal', 'hd', 'no-emote', 'no-3d', 'utilities')


def capture_environment(env, work, case):
    """Capture is local opt-in; inherited paths must not override the CI switch."""
    result = dict(env, RIVET_UI_SCREENSHOTS=env.get('RIVET_UI_SCREENSHOTS', 'false'))
    for key in ('RIVET_UPSTREAM_RENDER_CAPTURES', 'RIVET_RENDER_CAPTURES', 'RIVET_RENDER_ADAPTER_SCREENSHOTS'):
        result.pop(key, None)
    if result['RIVET_UI_SCREENSHOTS'] == 'true':
        keys = ('RIVET_UPSTREAM_RENDER_CAPTURES',) if case == 'upstream' else ('RIVET_RENDER_CAPTURES', 'RIVET_RENDER_ADAPTER_SCREENSHOTS')
        for key in keys:
            result[key] = str(work / 'captures' / case)
    return result


def client_fixtures(manifest, case):
    if case == 'upstream':
        return [item for item in manifest['fixtures'] if item['id'] in ('emotecraft', '3dskinlayers')]
    omitted = 'emotecraft' if case == 'no-emote' else '3dskinlayers' if case == 'no-3d' else None
    return [item for item in manifest['fixtures'] if 'client' in item['sides'] and item['id'] != omitted]


def control_jar(source, target):
    """Avoid loading other fixture subscribers which deliberately depend on Rivet."""
    prefix = 'dev/abros/rivet/compattests/'
    with zipfile.ZipFile(source) as original, zipfile.ZipFile(target, 'w', zipfile.ZIP_DEFLATED) as out:
        for entry in original.infolist():
            name = entry.filename
            if (name == 'META-INF/neoforge.mods.toml' or name == prefix + 'CompatibilityHarnessMod.class'
                    or name.startswith(prefix + 'UpstreamRenderHarness') and name.endswith('.class')):
                out.writestr(name, original.read(entry))
        required = {prefix + 'UpstreamRenderHarness.class', prefix + 'CompatibilityHarnessMod.class', 'META-INF/neoforge.mods.toml'}
        if not required.issubset(out.namelist()):
            raise ValueError('Missing standalone upstream fixture classes; rebuild compatibilityTestJar')


def upstream_control(work, mods, manifest, env, java, port):
    """Both client and server omit MOD_CLASSES: actual NeoForge and the two upstream mods only."""
    began = time.monotonic(); server_dir = work / 'upstream-server'; client_dir = work / 'client-upstream'
    server_dir.mkdir(); (server_dir / 'mods').mkdir()
    shutil.copy2(work / 'server/eula.txt', server_dir / 'eula.txt')
    shutil.copy2(work / 'server/server.properties', server_dir / 'server.properties')
    shutil.copytree(work / 'client', client_dir)
    for jar in (client_dir / 'mods').glob('*.jar'):
        jar.unlink()
    selected = client_fixtures(manifest, 'upstream')
    for item in selected:
        shutil.copy2(mods / item['filename'], client_dir / 'mods' / item['filename'])
    control_jar(work / 'build/mod/compatibility-tests/rivet-compatibility-tests.jar', client_dir / 'mods/upstream-control.jar')
    control_env = dict(env); control_env.pop('MOD_CLASSES', None)
    server = None
    try:
        path = work / 'upstream-server.log'
        with path.open('w') as output:
            server = subprocess.Popen(command(work, java, 'server'), cwd=server_dir, env=control_env,
                stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT)
            wait_for(server, path, 'Done (', 120)
            client_env = capture_environment(control_env, work, 'upstream')
            client_env['RIVET_UPSTREAM_RENDER_ADDRESS'] = '127.0.0.1:' + str(port)
            log = work / 'upstream.log'
            with log.open('w') as client_output:
                client = subprocess.Popen(command(work, java, 'client') + ['--username', 'RivetMapTest', '--width', '1280', '--height', '1024'],
                    cwd=client_dir, env=client_env, stdout=client_output, stderr=subprocess.STDOUT)
                try:
                    code = client.wait(timeout=180)
                finally:
                    stop(client)
            verify(log, 'RIVET_UPSTREAM_RENDER_OK rivet=false')
            if code != 0:
                raise RuntimeError('Upstream control client exit failure')
            server.stdin.write(b'stop\n'); server.stdin.flush(); server.wait(timeout=45)
            if server.returncode != 0:
                raise RuntimeError('Upstream control server did not stop cleanly')
        return dict(name='upstream', status='passed', seconds=time.monotonic() - began,
            clientFixtures=[item['id'] for item in selected], serverFixtures=[], rivet=False,
            markers=[line for line in log.read_text(errors='replace').splitlines() if 'RIVET_UPSTREAM_RENDER_OK' in line])
    finally:
        if server is not None:
            stop(server)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--mods', required=True, type=Path)
    parser.add_argument('--database', required=True)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--game-port', type=int, default=25595)
    parser.add_argument('--case', choices=CASES, action='append')
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('Use an isolated rivet_* database and RIVET_TEST_DB_PASSWORD')
    manifest = read_manifest(Path(__file__).with_name('fixtures') / 'render_adapters.json')
    verify_fixtures(args.mods, manifest)
    root = Path(__file__).resolve().parents[2]
    if not re.search(r'^neoVersion=' + re.escape(manifest['neoforge']) + r'$', (root / 'gradle.properties').read_text(), re.M):
        raise ValueError('Pinned render fixtures require the declared NeoForge version')
    work = args.work.resolve(); work.mkdir(parents=True, exist_ok=True)
    if (work / 'server/world').exists() or any(work.glob('client-*')):
        raise ValueError('Use a fresh isolated profile')
    init = prepare(root, work, args.database_port, args.database, args.game_port)
    config = work / 'server/config/rivet-server.toml'
    config.write_text(re.sub(r'^(maxResolution|maxCapeResolution) = \d+$', r'\1 = 1024', config.read_text(), flags=re.M))
    install(args.mods, work, manifest)
    build_or_restore(root, work, init, extra_tasks=() if os.environ.get('RIVET_TEST_RUNTIME') else (':mod:compatibilityTestJar',))
    env = os.environ.copy()
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / p) for p in
        ('mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
         'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    identity = Path(env['RIVET_TEST_RUNTIME']) / 'runtime.json' if env.get('RIVET_TEST_RUNTIME') else work / 'build-inputs.json'
    report = dict(schema=1, status='running', source=json.loads(identity.read_text()), system=platform.system(),
        machine=platform.machine(), minecraft=manifest['minecraft'], neoforge=manifest['neoforge'],
        java=subprocess.check_output([java, '-version'], stderr=subprocess.STDOUT, text=True).strip(),
        fixtures=manifest['fixtures'], scenarios=[])
    server = None
    try:
        print('RIVET_RENDER_ADAPTERS_READY', flush=True)
        cases = args.case or CASES
        if 'upstream' in cases:
            report['scenarios'].append(upstream_control(work, args.mods, manifest, env, java, args.game_port))
            (work / 'compatibility-report.json').write_text(json.dumps(report, indent=2) + '\n')
        if all(case == 'upstream' for case in cases):
            report['status'] = 'passed'
            print('RIVET_RENDER_ADAPTERS_NATIVE_OK', flush=True)
            return
        path = work / 'server.log'
        with path.open('w') as output:
            server = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env,
                stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT)
            wait_for(server, path, 'Done (', 120)
            for case in (case for case in cases if case != 'upstream'):
                began = time.monotonic(); client_dir = work / ('client-' + case)
                shutil.copytree(work / 'client', client_dir)
                selected = client_fixtures(manifest, case); allowed = {item['filename'] for item in selected}
                for jar in (client_dir / 'mods').glob('*.jar'):
                    if jar.name not in allowed:
                        jar.unlink()
                client_env = capture_environment(env, work, case)
                client_env['RIVET_RENDER_ADAPTER_CASE'] = case
                variable = 'RIVET_RENDER_UTILITIES_ADDRESS' if case == 'utilities' else 'RIVET_RENDER_ADAPTER_ADDRESS'
                client_env[variable] = '127.0.0.1:' + str(args.game_port)
                log = work / (case + '.log')
                with log.open('w') as client_output:
                    client = subprocess.Popen(command(work, java, 'client') + ['--username', 'RivetMapTest', '--width', '1280', '--height', '1024'],
                        cwd=client_dir, env=client_env, stdout=client_output, stderr=subprocess.STDOUT)
                    try:
                        code = client.wait(timeout=180)
                    finally:
                        stop(client)
                marker = 'RIVET_RENDER_UTILITIES_OK' if case == 'utilities' else 'RIVET_RENDER_ADAPTER_OK'
                verify(log, marker)
                if code != 0:
                    raise RuntimeError('Render adapter client exit failure: ' + case)
                markers = [line for line in log.read_text(errors='replace').splitlines() if marker in line]
                capability = 'consumer-smoke-passed'
                if case == 'hd':
                    capability = 'native-HD-layers; pinned-3D-mod-only-supports-64x64'
                elif case == 'normal' and any('meshBends=false' in line and 'mesh=true' in line for line in markers):
                    control = next((case for case in report['scenarios'] if case['name'] == 'upstream'), None)
                    matched = control and any('meshBends=false' in line for line in control['markers'])
                    capability = ('confirmed-without-Rivet; ' if matched else 'no-causal-control-in-this-run; ') + '3D-mesh-bending-unavailable; ordinary-rotation-and-native-layers-work'
                report['scenarios'].append(dict(name=case, status='passed', seconds=time.monotonic() - began,
                    clientFixtures=[item['id'] for item in selected], capability=capability, markers=markers))
                (work / 'compatibility-report.json').write_text(json.dumps(report, indent=2) + '\n')
            server.stdin.write(b'stop\n'); server.stdin.flush(); server.wait(timeout=45)
            if server.returncode != 0:
                raise RuntimeError('Render adapter server did not stop cleanly')
        report['status'] = 'passed'
        print('RIVET_RENDER_ADAPTERS_NATIVE_OK', flush=True)
    finally:
        if server is not None:
            stop(server)
        if report['status'] != 'passed':
            report['status'] = 'failed'
        (work / 'compatibility-report.json').write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
