"""Generate a reviewable historical ABI/consumer fixture, never overwrite its baseline."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile


def release_api(bundle, expected_sha256, classes):
    """Only bounded API class bytes from an exact published bundle enter the compiler path."""
    with bundle.open('rb') as stream:
        actual = hashlib.file_digest(stream, 'sha256').hexdigest()
    if not re.fullmatch(r'[0-9a-f]{64}', expected_sha256) or actual != expected_sha256:
        raise ValueError('Historical release SHA-256 does not match')
    prefix = 'dev/abros/rivet/api/'
    selected = {}
    with zipfile.ZipFile(bundle) as outer, tempfile.TemporaryFile() as game:
        entry = outer.getinfo('rivet/game.jar')
        if entry.file_size > 256 * 1024 * 1024:
            raise ValueError('Historical game module exceeds the review limit')
        with outer.open(entry) as source:
            shutil.copyfileobj(source, game, 128 * 1024)
        game.seek(0)
        with zipfile.ZipFile(game) as archive:
            total = 0
            for item in archive.infolist():
                if not item.filename.startswith(prefix) or not item.filename.endswith('.class'):
                    continue
                parts = item.filename.split('/')
                if any(part in ('', '.', '..') for part in parts) or '\\' in item.filename or item.filename in selected:
                    raise ValueError('Invalid or duplicate historical API class path')
                total += item.file_size
                if len(selected) >= 4096 or total > 16 * 1024 * 1024:
                    raise ValueError('Historical API exceeds the review limit')
                selected[item.filename] = archive.read(item)
    if prefix + 'RivetApi.class' not in selected:
        raise ValueError('Historical release has no Rivet API')
    digest = hashlib.sha256()
    for name, data in sorted(selected.items()):
        path = classes / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        digest.update(name.encode() + b'\0' + data + b'\0')
    return dict(releaseBundle=bundle.name, releaseSha256=actual,
                apiClassSha256=digest.hexdigest(), apiClasses=len(selected))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--revision', required=True, help='Full source commit of the historical API')
    parser.add_argument('--consumer', required=True, type=Path, help='Historical consumer Java source')
    parser.add_argument('--output', required=True, type=Path, help='New review directory, never an existing baseline')
    parser.add_argument('--bundle', type=Path, help='Published universal JAR; use its actual API class bytes')
    parser.add_argument('--bundle-sha256', help='Expected SHA-256 of the published universal JAR')
    args = parser.parse_args()
    if not re.fullmatch(r'[0-9a-f]{40}', args.revision):
        parser.error('--revision must be a full commit hash')
    if bool(args.bundle) != bool(args.bundle_sha256):
        parser.error('--bundle and --bundle-sha256 must be supplied together')
    root = Path(__file__).resolve().parents[2]
    target = args.output.resolve()
    target.mkdir(parents=True, exist_ok=False)
    java = Path(os.environ['JAVA_HOME']) / 'bin'
    prefix = 'rivet/api/src/main/java/'
    names = subprocess.check_output(['git', '-C', str(root), 'ls-tree', '-r', '--name-only', args.revision, prefix], text=True).splitlines()
    digest = hashlib.sha256()
    consumer = args.consumer.resolve()
    with tempfile.TemporaryDirectory(prefix='rivet-api-abi-') as directory:
        work = Path(directory)
        classes, probe, compiled = (work / part for part in ('classes', 'probe', 'consumer'))
        for path in (classes, probe, compiled):
            path.mkdir()
        sources = []
        for name in names:
            if not name.endswith('.java'):
                continue
            data = subprocess.check_output(['git', '-C', str(root), 'show', args.revision + ':' + name])
            path = work / 'source' / name.removeprefix(prefix)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
            sources.append(str(path))
            digest.update(name.encode() + b'\0' + data + b'\0')
        if not sources:
            raise ValueError('No historical API sources at this commit')
        release = release_api(args.bundle.resolve(), args.bundle_sha256, classes) if args.bundle else {}
        if not args.bundle:
            subprocess.run([str(java / 'javac'), '--release', '21', '-encoding', 'UTF-8', '-d', str(classes), *sources], check=True)
        reader = root / 'rivet/api/src/test/java/dev/abros/rivet/api/ApiAbiSnapshot.java'
        subprocess.run([str(java / 'javac'), '--release', '21', '-d', str(probe), str(reader)], check=True)
        baseline = subprocess.check_output([str(java / 'java'), '-cp', str(probe), 'dev.abros.rivet.api.ApiAbiSnapshot', str(classes)])
        (target / 'api.txt').write_bytes(baseline)
        subprocess.run([str(java / 'javac'), '--release', '21', '-encoding', 'UTF-8', '-cp', str(classes), '-d', str(compiled), str(consumer)], check=True)
        jar = target / 'consumer.jar'
        with zipfile.ZipFile(jar, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
            for path in sorted(compiled.rglob('*.class')):
                info = zipfile.ZipInfo(path.relative_to(compiled).as_posix(), date_time=(1980, 1, 1, 0, 0, 0))
                info.create_system = 3
                info.compress_type = zipfile.ZIP_DEFLATED
                archive.writestr(info, path.read_bytes())
        (target / 'provenance.json').write_text(json.dumps(dict(
            sourceCommit=args.revision, apiSourceSha256=digest.hexdigest(),
            baselineSha256=hashlib.sha256(baseline).hexdigest(),
            consumerSourceSha256=hashlib.sha256(consumer.read_bytes()).hexdigest(),
            consumerJarSha256=hashlib.sha256(jar.read_bytes()).hexdigest(),
            java=subprocess.check_output([str(java / 'javac'), '-version'], text=True).strip(),
            origin='Published release API class bytes' if args.bundle else 'Historical repository API sources; not a downloaded release asset',
            **release), indent=2) + '\n')
    print(f'Historical API fixture prepared in {target}; inspect changes before accepting a baseline.')


if __name__ == '__main__':
    main()
