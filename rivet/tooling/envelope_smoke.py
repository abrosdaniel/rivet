"""Envelope UUID routing, rename and persisted mail across a real server restart."""
import argparse
from ci_runtime import build_or_restore
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import time
import urllib.request

from map_network import prepare, command, verify
from adapter_fixtures import read_manifest, install

MANIFEST = read_manifest(Path(__file__).with_name('fixtures') / 'envelope.json')
FIXTURE = MANIFEST['fixtures'][0]
URL, SHA512 = FIXTURE['url'], FIXTURE['sha512']


def download(path):
    if path.is_symlink():
        raise ValueError('Envelope fixture destination is a symlink')
    if path.exists() and path.stat().st_size == FIXTURE['size'] and hashlib.sha512(path.read_bytes()).hexdigest() == SHA512:
        return
    for attempt in range(4):
        try:
            with urllib.request.urlopen(URL, timeout=45) as response:
                data = response.read(16 * 1024 * 1024 + 1)
            if len(data) != FIXTURE['size'] or hashlib.sha512(data).hexdigest() != SHA512:
                raise ValueError("Envelope fixture checksum mismatch")
            path.write_bytes(data)
            return
        except (OSError, TimeoutError):
            if attempt == 3:
                raise
            time.sleep(2 ** attempt)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("--database-port", type=int, default=5432)
    parser.add_argument("--database", default="rivet_test")
    parser.add_argument("--game-port", type=int, default=25589)
    parser.add_argument('--mods', type=Path, help='Verified fixture directory; otherwise download the pinned Envelope JAR')
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_[a-z0-9_]+', args.database) or not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('Use an isolated rivet_* database and RIVET_TEST_DB_PASSWORD')
    root = Path(__file__).resolve().parents[2]
    if not re.search(r'^neoVersion=' + re.escape(MANIFEST['neoforge']) + r'$', (root / 'gradle.properties').read_text(), re.M):
        raise ValueError('Pinned Envelope requires the declared NeoForge version')
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=True)
    if (work / 'server/world').exists():
        raise ValueError('Use a fresh isolated profile')
    init = prepare(root, work, args.database_port, args.database, args.game_port)
    config = work / "server/config/rivet-server.toml"
    config.write_text(re.sub(r'^mode = "false"$', 'mode = "base"', config.read_text(), flags=re.M))
    if args.mods:
        install(args.mods, work, MANIFEST)
    else:
        download(work / 'server/mods' / FIXTURE['filename'])
    build_or_restore(root, work, init, server_only=True)
    env = os.environ.copy()
    env["MOD_CLASSES"] = os.pathsep.join("rivet%%" + str(work / "build" / part) for part in ("mod/classes/java/main", "mod/resources/main", "mod/classes/java/uiHarness", "core/classes/java/main", "core/resources/main", "api/classes/java/main"))
    java = str(Path(env["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in env else "java"
    identity = Path(env['RIVET_TEST_RUNTIME']) / 'runtime.json' if env.get('RIVET_TEST_RUNTIME') else work / 'build-inputs.json'
    report = dict(schema=1, status='running', source=json.loads(identity.read_text()), system=platform.system(),
        machine=platform.machine(), minecraft=MANIFEST['minecraft'], neoforge=MANIFEST['neoforge'],
        java=subprocess.check_output([java, '-version'], stderr=subprocess.STDOUT, text=True).strip(),
        fixtures=MANIFEST['fixtures'], scenarios=[])
    try:
        for auth, scenario in (("base", "true"), ("base", "resume"), ("false", "true"), ("false", "resume")):
            began = time.monotonic()
            config.write_text(re.sub(r'^mode = "(?:false|base)"$', 'mode = "' + auth + '"', config.read_text(), flags=re.M))
            path = work / ("envelope-" + auth + "-" + scenario + ".log")
            with path.open("w") as log:
                result = subprocess.run(command(work, java, "server"), cwd=work / "server", env=dict(env, RIVET_ENVELOPE_TEST=scenario), stdout=log, stderr=subprocess.STDOUT, timeout=120)
            verify(path, "RIVET_ENVELOPE_OK" + (" restart=true" if scenario == "resume" else ""))
            if scenario != 'resume':
                verify(path, 'RIVET_ENVELOPE_OWNER_OK bounded stop/restart fence/recovery')
            result.check_returncode()
            report['scenarios'].append(dict(name=auth + '-' + scenario, status='passed', seconds=time.monotonic() - began))
        report['status'] = 'passed'
        print("RIVET_ENVELOPE_NATIVE_OK", flush=True)
    finally:
        if report['status'] != 'passed':
            report['status'] = 'failed'
        (work / 'compatibility-report.json').write_text(json.dumps(report, indent=2) + '\n')


if __name__ == "__main__":
    main()
