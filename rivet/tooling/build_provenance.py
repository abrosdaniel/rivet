"""Bind a successful CI build to its inputs and the exact artifact bytes."""
import argparse
import hashlib
import json
import os
from pathlib import Path

from ci_runtime import identity


def write_new(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('x', encoding='utf-8') as stream:
        json.dump(value, stream, indent=2)
        stream.write('\n')


def begin(root, output):
    # Only public CI identifiers. Never copy the runner environment or commands
    # containing credentials into an artifact.
    write_new(output, dict(schema=1, source=identity(root),
                           run=os.environ.get('GITHUB_RUN_ID', ''),
                           attempt=os.environ.get('GITHUB_RUN_ATTEMPT', '')))


def finish(root, started, bundle, output):
    before = json.loads(started.read_text(encoding='utf-8'))
    if before.get('schema') != 1 or before.get('source') != identity(root):
        raise ValueError('Build sources changed; refusing artifact provenance')
    if bundle.is_symlink() or not bundle.is_file():
        raise ValueError('Expected a regular build artifact')
    with bundle.open('rb') as stream:
        checksum = hashlib.file_digest(stream, 'sha256').hexdigest()
    if before['source'] != identity(root):
        raise ValueError('Build sources changed while recording artifact')
    # Workflow ordering supplies successful build/test completion. This record
    # is an integrity manifest, not a signature or proof of unrun native suites.
    result = dict(before, artifact=bundle.name, bytes=bundle.stat().st_size, sha256=checksum)
    write_new(output, result)
    return result


def verify(root, artifact, run=None, expected_artifact=None):
    manifests = list(artifact.rglob('build-provenance.json'))
    if len(manifests) != 1:
        raise ValueError('Expected exactly one build provenance manifest')
    proof = json.loads(manifests[0].read_text(encoding='utf-8'))
    current = identity(root)
    source = proof.get('source', {})
    if proof.get('schema') != 1 or any(source.get(key) != current[key] for key in ('commit', 'inputs')):
        raise ValueError('Artifact sources do not match the release checkout')
    if run is not None and proof.get('run') != run:
        raise ValueError('Artifact belongs to another CI run')
    name = proof.get('artifact', '')
    if not name or Path(name).name != name or '/' in name or '\\' in name:
        raise ValueError('Invalid artifact name')
    if expected_artifact is not None and name != expected_artifact:
        raise ValueError('Recorded artifact is not the requested release bundle')
    bundles = list(artifact.rglob(name))
    if len(bundles) != 1 or bundles[0].is_symlink() or not bundles[0].is_file():
        raise ValueError('Expected exactly one recorded artifact')
    with bundles[0].open('rb') as stream:
        checksum = hashlib.file_digest(stream, 'sha256').hexdigest()
    if checksum != proof.get('sha256') or bundles[0].stat().st_size != proof.get('bytes'):
        raise ValueError('Artifact bytes differ from the verified build')
    return proof


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='action', required=True)
    capture = commands.add_parser('begin')
    capture.add_argument('--output', type=Path, required=True)
    seal = commands.add_parser('finish')
    seal.add_argument('--started', type=Path, required=True)
    seal.add_argument('--bundle', type=Path, required=True)
    seal.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    if args.action == 'begin':
        begin(root, args.output)
    else:
        finish(root, args.started, args.bundle, args.output)


if __name__ == '__main__':
    main()
