"""Record reproducible local measurements, without collecting credentials or environment values."""
import argparse
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import tempfile
import time
import zipfile


def digest(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def git(root, *args):
    return subprocess.check_output(['git', '-C', str(root), *args], text=True).strip()


def source_inventory(root):
    inventory = {}
    for module in ('api', 'core', 'mod', 'bootstrap', 'helper'):
        by_set = {}
        for path in (root / 'rivet' / module / 'src').rglob('*.java'):
            source_set = path.relative_to(root / 'rivet' / module / 'src').parts[0]
            item = by_set.setdefault(source_set, dict(files=0, bytes=0, lines=0))
            data = path.read_bytes()
            item['files'] += 1
            item['bytes'] += len(data)
            item['lines'] += len(data.splitlines())
        inventory[module] = by_set
    return inventory


def workspace_fingerprint(root):
    # Include untracked implementation files: HEAD alone does not describe local work.
    names = subprocess.check_output(['git', '-C', str(root), 'ls-files', '-z',
                                    '--cached', '--others', '--exclude-standard']).split(b'\0')
    state = hashlib.sha256()
    count = 0
    for name in sorted(set(names) - {b''}):
        path = root / os.fsdecode(name)
        state.update(name + b'\0')
        if path.is_symlink():
            state.update(b'link\0' + os.fsencode(os.readlink(path)))
        elif path.is_file():
            state.update(digest(path).encode())
        else:
            state.update(b'missing')
        count += 1
    return dict(sha256=state.hexdigest(), files=count)


def bundle_inventory(path):
    result = dict(name=path.name, bytes=path.stat().st_size, sha256=digest(path))
    with zipfile.ZipFile(path) as outer, tempfile.TemporaryFile() as module:
        with outer.open('rivet/game.jar') as source:
            shutil.copyfileobj(source, module, 128 * 1024)
        result['gameJarBytes'] = module.tell()
        module.seek(0)
        with zipfile.ZipFile(module) as inner:
            native = Counter()
            for entry in inner.infolist():
                if entry.filename.startswith('io/github/humbleui/skija/') and entry.filename.endswith(('.so', '.dll', '.dylib', '.dat')):
                    native['compressedBytes'] += entry.compress_size
                    native['uncompressedBytes'] += entry.file_size
                    native['files'] += 1
            result['native'] = dict(native)
    return result


def summarize(samples):
    values = sorted(samples)
    if not values:
        raise ValueError('At least one sample is required')
    return dict(samples=len(values), minSeconds=values[0], maxSeconds=values[-1],
                medianSeconds=statistics.median(values), meanSeconds=statistics.mean(values),
                stdevSeconds=statistics.stdev(values) if len(values) > 1 else 0)


def measure(command, repeat, warmup, timeout, root):
    if repeat < 3 or warmup < 0 or timeout <= 0:
        raise ValueError('Use at least 3 samples, nonnegative warmup and a positive timeout')
    runs = []
    for number in range(warmup + repeat):
        started = time.perf_counter()
        try:
            completed = subprocess.run(command, cwd=root, timeout=timeout, check=False)
            code = completed.returncode
        except subprocess.TimeoutExpired:
            code = 124
        runs.append(dict(warmup=number < warmup, seconds=time.perf_counter() - started, exitCode=code))
        if code:
            # A failed measurement is retained and is never counted as a speedup.
            break
    measured = [r['seconds'] for r in runs if not r['warmup'] and r['exitCode'] == 0]
    valid = len(measured) == repeat and all(r['exitCode'] == 0 for r in runs)
    return dict(valid=valid, runs=runs, summary=summarize(measured) if valid else None)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    parser.add_argument('--bundle', type=Path)
    parser.add_argument('--label', default='inventory')
    parser.add_argument('--dataset', default='none')
    parser.add_argument('--cache', choices=('cold', 'warm', 'mixed', 'unknown'), default='unknown')
    parser.add_argument('--repeat', type=int, default=3)
    parser.add_argument('--warmup', type=int, default=1)
    parser.add_argument('--timeout', type=float, default=1800)
    parser.add_argument('--command', nargs=argparse.REMAINDER)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    output = args.output.resolve()
    if output.exists():
        parser.error('Output must be a new file; preserve before/after measurements')
    # Output belongs outside tracked input to keep the fingerprint stable.
    if output.is_relative_to(root):
        ignored = subprocess.run(['git', '-C', str(root), 'check-ignore', '-q',
                                  str(output.relative_to(root))], check=False).returncode == 0
        if not ignored:
            parser.error('Use an ignored build directory or a temporary directory for evidence')
    version = subprocess.run(['java', '-version'], capture_output=True, text=True, check=True)
    manifest = dict(schema=1, createdAt=datetime.now(timezone.utc).isoformat(),
                    label=args.label, dataset=args.dataset, cache=args.cache,
                    commit=git(root, 'rev-parse', 'HEAD'), dirty=bool(git(root, 'status', '--porcelain')),
                    workspace=workspace_fingerprint(root), sources=source_inventory(root),
                    environment=dict(system=platform.system(), release=platform.release(),
                                     machine=platform.machine(), cpuCount=os.cpu_count(),
                                     java=(version.stderr or version.stdout).splitlines()),
                    limitations=['No GPU, frame, SQL, memory or remote CI metrics unless recorded by the measured scenario.'])
    if args.bundle:
        manifest['bundle'] = bundle_inventory(args.bundle)
    if args.command:
        manifest['measurement'] = measure(args.command, args.repeat, args.warmup, args.timeout, root)
        manifest['workspaceStable'] = manifest['workspace'] == workspace_fingerprint(root)
        if not manifest['workspaceStable']:
            manifest['measurement']['valid'] = False
            manifest['measurement']['summary'] = None
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n')
    if args.command and not manifest['measurement']['valid']:
        raise SystemExit('Measurement failed; see recorded exit codes. No successful baseline was produced.')


if __name__ == '__main__':
    main()
