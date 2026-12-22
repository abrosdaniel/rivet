"""Run opt-in client resource faults or HD/UI measurements in new isolated profiles."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
from ci_runtime import restore
from map_network import command, verify


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--runtime', type=Path, required=True)
    parser.add_argument('--scenario', choices=('skins', 'ui', 'font', 'native', 'readonly', 'cache-repair'), required=True)
    parser.add_argument('--repeat', type=int, default=3)
    args = parser.parse_args()
    if args.repeat < 1 or args.scenario in ('skins', 'ui') and args.repeat < 3:
        parser.error('Use at least three benchmark samples, or at least one fault sample')
    if args.scenario == 'readonly' and os.name == 'nt':
        parser.error('The read-only directory fixture requires POSIX permissions')
    root = Path(__file__).resolve().parents[2]
    work = args.work.resolve()
    if work.exists():
        parser.error('Use a new work directory; existing profiles/evidence must be preserved')
    work.mkdir(parents=True)
    restore(root, args.runtime.resolve(), work)
    resources = work / 'build/mod/resources/main'
    systems = {'Darwin': ('macos', 'libskija.dylib'), 'Windows': ('windows', 'skija.dll'), 'Linux': ('linux', 'libskija.so')}
    cpus = {'aarch64': 'arm64', 'arm64': 'arm64', 'AMD64': 'x64', 'x86_64': 'x64'}
    system, library = systems[platform.system()]
    cpu = cpus[platform.machine()]
    native = resources / 'io/github/humbleui/skija' / system / cpu / library
    font = resources / 'assets/rivet/font/notosans.ttf'
    env = dict(os.environ, RIVET_UI_SCREENSHOTS='false')
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    runtime_identity = json.loads((args.runtime / 'runtime.json').read_text())
    manifests = []
    for repeat in range(args.repeat):
        profile = work / ('client-' + str(repeat + 1))
        profile.mkdir()
        (profile / 'options.txt').write_text('onboardAccessibility:false\nlang:ru_ru\nguiScale:2\npauseOnLostFocus:false\nenableVsync:false\nmaxFps:260\nrenderDistance:2\nsimulationDistance:5\n')
        cache = profile / 'rivet/cache/native'
        cached = cache / 'skija-0.143.18' / system / cpu / library
        resource = font if args.scenario == 'font' else native if args.scenario == 'native' else None
        backup = resource.read_bytes() if resource is not None else None
        marker = 'RIVET_SKIN_PERFORMANCE_OK' if args.scenario == 'skins' else 'RIVET_UI_PERFORMANCE_OK' if args.scenario == 'ui' else 'RIVET_UI_FALLBACK_OK'
        run_env = env.copy()
        if args.scenario == 'skins':
            run_env.update(RIVET_UI_RENDER_STRICT='true', RIVET_SKIN_BENCH_OUTPUT=str(profile / 'metrics.json'),
                           RIVET_SKIN_BENCH_REVISION=runtime_identity['commit'], RIVET_SKIN_BENCH_INPUTS=runtime_identity['inputs'])
        elif args.scenario == 'ui':
            run_env.update(RIVET_UI_RENDER_STRICT='true', RIVET_UI_BENCH_OUTPUT=str(profile / 'metrics.json'),
                           RIVET_UI_BENCH_REVISION=runtime_identity['commit'], RIVET_UI_BENCH_INPUTS=runtime_identity['inputs'])
        else:
            fault = 'draw' if args.scenario == 'cache-repair' else 'startup-' + args.scenario
            run_env.update(RIVET_UI_RENDER_STRICT='false', RIVET_UI_FALLBACK_TEST=fault)
        try:
            if resource is not None:
                resource.write_bytes(b'Deliberately invalid isolated test resource')
            if args.scenario == 'readonly':
                cache.mkdir(parents=True)
                cache.chmod(0o555)
            if args.scenario == 'cache-repair':
                cached.parent.mkdir(parents=True)
                cached.write_bytes(b'Deliberately invalid cached native')
            argv = command(work, java, 'client')
            argv = argv[:-1] + ['-Xms256m', '-Xmx2g'] + argv[-1:] + ['--width', '1280', '--height', '1024']
            log = profile / 'console.log'
            with log.open('w') as output:
                subprocess.run(argv, cwd=profile, env=run_env, stdout=output, stderr=subprocess.STDOUT, check=True, timeout=240)
            verify(log, marker)
            if args.scenario == 'cache-repair':
                with cached.open('rb') as left, native.open('rb') as right:
                    if hashlib.file_digest(left, 'sha256').digest() != hashlib.file_digest(right, 'sha256').digest():
                        raise RuntimeError('Repaired native does not match its bundled resource')
            if args.scenario in ('skins', 'ui'):
                manifests.append(json.loads((profile / 'metrics.json').read_text()))
            print(f'{args.scenario}: sample {repeat + 1}/{args.repeat} passed', flush=True)
        finally:
            if resource is not None:
                resource.write_bytes(backup)
            if args.scenario == 'readonly' and cache.exists():
                cache.chmod(0o755)
    if manifests:
        (work / 'measurements.json').write_text(json.dumps(manifests, indent=2) + '\n')


if __name__ == '__main__':
    main()
