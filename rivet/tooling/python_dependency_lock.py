"""Refresh hashes for already pinned Python dependencies; never selects new versions."""
import argparse
import json
from pathlib import Path
import re
import urllib.request

PIN = re.compile(r'([A-Za-z0-9][A-Za-z0-9_.-]*)==([A-Za-z0-9][A-Za-z0-9_.+!-]*)$')


def pins(text):
    result = []
    seen = set()
    for raw in text.splitlines():
        line = raw.strip().removesuffix('\\').strip()
        if not line or line.startswith(('#', '--hash=', '--require-hashes', '--only-binary=')):
            continue
        match = PIN.fullmatch(line)
        if not match:
            raise ValueError('Every dependency must have one exact version: ' + line)
        name, version = match.groups()
        canonical = re.sub(r'[-_.]+', '-', name).lower()
        if canonical in seen:
            raise ValueError('Duplicate dependency: ' + canonical)
        seen.add(canonical)
        result.append((canonical, version))
    if not result:
        raise ValueError('No pinned dependencies')
    return sorted(result)


def release(name, version):
    request = urllib.request.Request(f'https://pypi.org/pypi/{name}/{version}/json',
                                     headers={'User-Agent': 'Rivet dependency lock'})
    with urllib.request.urlopen(request, timeout=30) as response:
        body = response.read(8 * 1024 * 1024 + 1)
    if len(body) > 8 * 1024 * 1024:
        raise ValueError('PyPI metadata exceeds limit')
    return json.loads(body)


def locked(text, fetch=release):
    lines = ['# CI Python 3.12. Direct and transitive versions are deliberately pinned.',
             '# Hashes cover published wheels; source builds and unlisted dependencies fail.',
             '# Review version/provenance changes before refreshing these trusted hashes.',
             '--require-hashes', '--only-binary=:all:', '']
    for name, version in pins(text):
        metadata = fetch(name, version)
        if metadata.get('info', {}).get('version') != version:
            raise ValueError('Provider returned a different version: ' + name)
        hashes = sorted({item.get('digests', {}).get('sha256', '')
                         for item in metadata.get('urls', [])
                         if item.get('packagetype') == 'bdist_wheel' and not item.get('yanked')})
        if not hashes or any(not re.fullmatch(r'[a-f0-9]{64}', digest) for digest in hashes):
            raise ValueError('No valid wheel hashes: ' + name)
        lines.append(f'{name}=={version} \\')
        lines.extend('    --hash=sha256:' + digest + (' \\' if n + 1 < len(hashes) else '')
                     for n, digest in enumerate(hashes))
    return '\n'.join(lines) + '\n'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('requirements', type=Path)
    parser.add_argument('--write', action='store_true', help='Replace only after all metadata is validated')
    args = parser.parse_args()
    original = args.requirements.read_text()
    result = locked(original)
    if args.write:
        # Validate all entries first; do not leave a half-refreshed lock after a failed request.
        from tempfile import NamedTemporaryFile
        with NamedTemporaryFile('w', dir=args.requirements.parent, delete=False) as output:
            pending = Path(output.name)
            output.write(result)
        try:
            pending.replace(args.requirements)
        finally:
            pending.unlink(missing_ok=True)
        print('Updated wheel hashes for ' + str(len(pins(result))) + ' pinned dependencies')
    elif result != original:
        raise SystemExit('Wheel hash lock differs; review provenance before using --write')
    else:
        print('Pinned dependency wheel hashes match PyPI')


if __name__ == '__main__':
    main()
