"""Real loader rejection of an unknown Indexor implementation, with healthy Rivet/LuckPerms."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import time
import zipfile

from adapter_fixtures import read_manifest
from ci_runtime import build_or_restore
from map_network import prepare, command, stop_server, verify

CLASS = 'ledger/core/LedgerManager.class'
SOURCE = b'LedgerManager.java'


def unsupported_copy(source, target):
    """Change only a class debug filename; executable instructions and all other entries stay exact.

    The published class-hash gate must reject these unreviewed bytes even though
    the third-party mod still loads. This local derivative is never distributed.
    """
    with zipfile.ZipFile(source) as original:
        data = original.read(CLASS)
        # CONSTANT_Utf8 includes its two-byte length. Require exactly one known debug name.
        token = b'\x01' + len(SOURCE).to_bytes(2, 'big') + SOURCE
        if data.count(token) != 1:
            raise ValueError('Pinned Indexor debug filename changed')
        replacement = b'\x01' + len(SOURCE).to_bytes(2, 'big') + b'LedgerManagfr.java'
        if len(replacement) != len(token):
            raise AssertionError('Debug mutation must preserve constant-pool offsets')
        changed = data.replace(token, replacement)
        if changed == data:
            raise ValueError('Debug mutation must change the pinned class')
        with zipfile.ZipFile(target, 'w') as output:
            for entry in original.infolist():
                output.writestr(entry, changed if entry.filename == CLASS else original.read(entry))
    with zipfile.ZipFile(source) as before, zipfile.ZipFile(target) as after:
        changed_names = [name for name in before.namelist() if before.read(name) != after.read(name)]
        if before.namelist() != after.namelist() or changed_names != [CLASS]:
            raise ValueError('Unexpected changes in the negative fixture')
    return dict(className=CLASS, originalClassSha256=hashlib.sha256(data).hexdigest(),
                testClassSha256=hashlib.sha256(changed).hexdigest(), change='SourceFile debug filename only')


def fixture_files(directory):
    manifest = read_manifest(Path(__file__).with_name('fixtures') / 'indexor.json')
    result = {}
    for entry in manifest['fixtures']:
        if entry['id'] not in ('indexor', 'luckperms'):
            continue
        path = directory / entry['filename']
        if path.stat().st_size != entry['size'] or hashlib.sha512(path.read_bytes()).hexdigest() != entry['sha512']:
            raise ValueError('Pinned fixture mismatch: ' + entry['id'])
        result[entry['id']] = path
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path)
    parser.add_argument('--mods', required=True, type=Path)
    parser.add_argument('--database', required=True)
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--game-port', type=int, default=25696)
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('Use an isolated rivet_* database and RIVET_TEST_DB_PASSWORD')
    root = Path(__file__).resolve().parents[2]
    work = args.work.resolve()
    if (work / 'isolation-report.json').exists() or any((work / name / 'server/world').exists() for name in ('absent', 'supported', 'unsupported')):
        parser.error('Use a fresh isolated profile')
    files = fixture_files(args.mods)
    init = prepare(root, work, args.database_port, args.database, args.game_port)
    build_or_restore(root, work, init)
    manifest = Path(os.environ['RIVET_TEST_RUNTIME']) / 'runtime.json' if os.environ.get('RIVET_TEST_RUNTIME') else work / 'build-inputs.json'
    report = dict(status='running', runtime=json.loads(manifest.read_text()), scenarios=[])
    java = str(Path(os.environ['JAVA_HOME']) / 'bin/java') if os.environ.get('JAVA_HOME') else 'java'
    env = dict(os.environ, MOD_CLASSES=os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main')))
    output = work / 'isolation-report.json'
    try:
        for name in ('absent', 'supported', 'unsupported', 'unsupported-restart'):
            scenario = name.split('-')[0]
            profile = work / scenario
            if not name.endswith('-restart'):
                prepare(root, profile, args.database_port, args.database, args.game_port)
                shutil.copy2(files['luckperms'], profile / 'server/mods' / files['luckperms'].name)
                if scenario == 'supported':
                    shutil.copy2(files['indexor'], profile / 'server/mods' / files['indexor'].name)
                elif scenario == 'unsupported':
                    report['negativeFixture'] = unsupported_copy(files['indexor'], profile / 'server/mods' / files['indexor'].name)
            log = work / (name + '.log')
            began = time.monotonic()
            with log.open('w') as console:
                server = subprocess.Popen(command(work, java, 'server'), cwd=profile / 'server',
                    env=dict(env, RIVET_ADAPTER_ISOLATION_CASE=scenario), stdin=subprocess.PIPE,
                    text=True, stdout=console, stderr=subprocess.STDOUT)
                try:
                    marker = 'RIVET_ADAPTER_ISOLATION_OK case=' + scenario
                    deadline = time.monotonic() + 90
                    while marker not in log.read_text(errors='replace'):
                        if server.poll() is not None or time.monotonic() > deadline or 'RIVET_ADAPTER_ISOLATION_FAILED' in log.read_text(errors='replace'):
                            raise RuntimeError('Adapter isolation failed; see ' + str(log))
                        time.sleep(.25)
                    verify(log, marker)
                finally:
                    stop_server(server, log)
            report['scenarios'].append(dict(name=name, status='passed', seconds=time.monotonic() - began))
            output.write_text(json.dumps(report, indent=2) + '\n')
        report['status'] = 'passed'
        print('RIVET_ADAPTER_ISOLATION_NATIVE_OK absent supported unsupported restart', flush=True)
    finally:
        if report['status'] != 'passed':
            report['status'] = 'failed'
        output.write_text(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
