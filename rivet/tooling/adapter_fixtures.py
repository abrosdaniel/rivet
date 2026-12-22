"""Verify explicitly reviewed optional-mod fixtures; never fetch/select a newer version."""
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from email.utils import parsedate_to_datetime

MANIFEST = Path(__file__).with_name('fixtures') / 'optional_adapters.json'


def read_manifest(path=MANIFEST):
    manifest = json.loads(Path(path).read_text())
    if manifest.get('schema') != 1 or not isinstance(manifest.get('fixtures'), list):
        raise ValueError('Invalid adapter fixture manifest')
    names, ids = set(), set()
    for item in manifest['fixtures']:
        name = item.get('filename', '')
        if not re.fullmatch(r'[A-Za-z0-9_.+\-]+\.jar', name) or name in names or item['id'] in ids:
            raise ValueError('Invalid or duplicate adapter fixture filename/ID')
        if not re.fullmatch('[0-9a-f]{128}', item.get('sha512', '')) or not 0 < item.get('size', 0) <= 100 * 1024 * 1024:
            raise ValueError('Invalid adapter fixture checksum/size')
        if not item.get('license', {}).get('id') or not item.get('version') or not item.get('projectUrl', '').startswith('https://'):
            raise ValueError('Adapter fixture license/version/source missing')
        if not item.get('sides') or set(item['sides']) - {'client', 'server'}:
            raise ValueError('Invalid adapter fixture sides')
        names.add(name); ids.add(item['id'])
    return manifest


def verify(source, manifest=None):
    source = Path(source)
    manifest = manifest or read_manifest()
    expected = {item['filename'] for item in manifest['fixtures']}
    if {p.name for p in source.glob('*.jar')} != expected:
        raise ValueError('Adapter fixture directory must contain exactly the pinned JARs')
    for item in manifest['fixtures']:
        path = source / item['filename']
        if path.is_symlink() or not path.is_file() or path.stat().st_size != item['size']:
            raise ValueError('Adapter fixture size/type mismatch: ' + item['filename'])
        with path.open('rb') as stream:
            if hashlib.file_digest(stream, 'sha512').hexdigest() != item['sha512']:
                raise ValueError('Adapter fixture checksum mismatch: ' + item['filename'])
    return manifest


def install(source, work, manifest):
    """Copy only verified fixtures into the isolated profile and verify the copied bytes."""
    verify(source, manifest)
    for side in ('server', 'client'):
        target = Path(work) / side / 'mods'
        target.mkdir(parents=True, exist_ok=True)
        for item in manifest['fixtures']:
            if side not in item['sides']:
                continue
            destination = target / item['filename']
            if destination.is_symlink():
                raise ValueError('Adapter fixture destination is a symlink')
            shutil.copyfile(Path(source) / item['filename'], destination)
            with destination.open('rb') as stream:
                if hashlib.file_digest(stream, 'sha512').hexdigest() != item['sha512']:
                    raise ValueError('Copied adapter fixture checksum mismatch')


def retry_delay(header, attempt):
    if header:
        try:
            seconds = float(header)
        except ValueError:
            try:
                seconds = parsedate_to_datetime(header).timestamp() - time.time()
            except (ValueError, TypeError, OverflowError):
                seconds = 2 ** attempt
        if math.isfinite(seconds):
            return max(0, seconds)
    return 2 ** attempt


def fetch(directory, manifest=None, *, opener=urllib.request.urlopen, clock=time.monotonic, sleep=time.sleep):
    """Sequential exact-byte download: finite attempts/deadlines and no early Retry-After retry."""
    manifest = manifest or read_manifest()
    directory = Path(directory)
    if directory.is_symlink():
        raise ValueError('Fixture download directory is a symlink')
    directory.mkdir(parents=True, exist_ok=True)
    expected = {item['filename'] for item in manifest['fixtures']}
    if {p.name for p in directory.glob('*.jar')} - expected:
        raise ValueError('Fixture download directory contains unpinned JARs')
    for item in manifest['fixtures']:
        target = directory / item['filename']
        if target.is_symlink():
            raise ValueError('Fixture download destination is a symlink')
        if target.is_file() and target.stat().st_size == item['size']:
            with target.open('rb') as stream:
                if hashlib.file_digest(stream, 'sha512').hexdigest() == item['sha512']:
                    continue
        url = item.get('url', '')
        parsed = urllib.parse.urlsplit(url)
        if parsed.scheme != 'https' or not parsed.hostname or parsed.username or parsed.password or parsed.fragment:
            raise ValueError('Fixture download requires an HTTPS publisher URL without credentials')
        deadline = clock() + 120
        for attempt in range(3):
            temporary = None; delay = 2 ** attempt
            try:
                request = urllib.request.Request(url, headers={'User-Agent': 'Rivet/compatibility-fixtures'})
                remaining = deadline - clock()
                if remaining <= 0:
                    raise TimeoutError('Fixture download deadline')
                with opener(request, timeout=min(10, remaining)) as response:
                    if urllib.parse.urlsplit(response.geturl()).scheme != 'https':
                        raise ValueError('Fixture redirect did not retain HTTPS')
                    fd, name = tempfile.mkstemp(prefix='.fixture-', suffix='.part', dir=directory)
                    temporary = Path(name); digest = hashlib.sha512(); size = 0
                    with os.fdopen(fd, 'wb') as output:
                        while True:
                            if clock() >= deadline:
                                raise TimeoutError('Fixture download deadline')
                            block = response.read(min(65536, item['size'] - size + 1))
                            if not block:
                                break
                            size += len(block)
                            if size > item['size']:
                                raise ValueError('Fixture download exceeds pinned size')
                            digest.update(block); output.write(block)
                        if size != item['size'] or digest.hexdigest() != item['sha512']:
                            raise ValueError('Fixture download checksum/size mismatch')
                        output.flush(); os.fsync(output.fileno())
                os.replace(temporary, target); temporary = None
                break
            except urllib.error.HTTPError as failure:
                retry_header = failure.headers.get('Retry-After') if failure.headers else None
                failure.close()
                if failure.code not in (429, 500, 502, 503, 504):
                    raise RuntimeError('Fixture source returned HTTP ' + str(failure.code) + ': ' + item['filename']) from None
                delay = retry_delay(retry_header, attempt)
                if attempt == 2 or delay > 30 or clock() + delay >= deadline:
                    raise RuntimeError('Fixture source is unavailable or rate limited: ' + item['filename']) from None
            except (OSError, TimeoutError):
                if attempt == 2 or clock() + delay >= deadline:
                    raise RuntimeError('Fixture download deadline/network failure: ' + item['filename']) from None
            finally:
                if temporary is not None:
                    temporary.unlink(missing_ok=True)
            sleep(delay)
    return verify(directory, manifest)


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--manifest', type=Path, default=MANIFEST)
    parser.add_argument('--output', '--fetch', dest='output', required=True, type=Path, help='Destination for the exact pinned fixtures')
    args = parser.parse_args()
    manifest = read_manifest(args.manifest)
    fetch(args.output, manifest)
    print('RIVET_ADAPTER_FIXTURES_OK count=' + str(len(manifest['fixtures'])))
