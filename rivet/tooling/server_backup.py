"""Stopped-server backup with a verified manifest; rehearsal restores only into new targets."""
import argparse
import copy
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import subprocess
import tempfile
import tomllib
import uuid

from database_backup import IDENTIFIER

MAX_FILES = 1_000_000
BASE_PATHS = ('config', 'rivet', 'mods', 'server.properties', 'ops.json', 'whitelist.json',
              'banned-ips.json', 'banned-players.json', 'usercache.json')


def safe_path(path):
    path = Path(path).absolute()
    if any(part.is_symlink() for part in (path, *path.parents)):
        raise ValueError('Symbolic links are not supported in backup paths')
    return path.resolve()


def relative(value):
    value = str(value)
    path = PurePosixPath(value)
    if not value or value == '.' or path.is_absolute() or '..' in path.parts or '\\' in value or ':' in value or value != path.as_posix():
        raise ValueError('Use a normalized relative path inside the server')
    return value


def sha256(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def state(path):
    details = path.stat()
    return details.st_size, details.st_mtime_ns, details.st_ino


def private_directory(path):
    path.mkdir(mode=0o700, parents=False, exist_ok=False)
    os.chmod(path, 0o700)


def write_private(path, body):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'wb') as output:
        output.write(body)
        output.flush()
        os.fsync(output.fileno())


def copy_private(source, destination):
    destination.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    before = source.stat()
    with source.open('rb') as incoming, os.fdopen(os.open(destination, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'wb') as output:
        shutil.copyfileobj(incoming, output, 128 * 1024)
        output.flush()
        os.fsync(output.fileno())
    after = source.stat()
    if (before.st_size, before.st_mtime_ns, before.st_ino) != (after.st_size, after.st_mtime_ns, after.st_ino):
        raise ValueError('Source changed during stopped-server backup')


@contextmanager
def stopped_world(world):
    """Hold the same OS file-lock region used by Minecraft while copying and dumping."""
    lock = safe_path(world / 'session.lock')
    with lock.open('a+b') as handle:
        try:
            if os.name == 'nt':
                import msvcrt
                handle.seek(0)
                msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.lockf(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            raise ValueError('World is locked: stop the Minecraft server before backup') from None
        try:
            yield
        finally:
            if os.name == 'nt':
                handle.seek(0)
                msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                fcntl.lockf(handle, fcntl.LOCK_UN)


class Postgres:
    def __init__(self, host, port, user, container=None):
        if not IDENTIFIER.fullmatch(user) or not 1 <= port <= 65535:
            raise ValueError('Invalid test database connection')
        self.host, self.port, self.user = host, port, user
        self.prefix = ['docker', 'exec', '-i', '-e', 'PGPASSWORD', container] if container else []

    def run(self, tool, *options, **kwargs):
        connection = [] if tool == 'pg_restore' and '--list' in options else [
            '--host', self.host, '--port', str(self.port), '--username', self.user, '--no-password']
        if not kwargs.get('capture_output'):
            kwargs['stderr'] = subprocess.PIPE
        try:
            return subprocess.run([*self.prefix, tool, *connection, *options], check=True, **kwargs)
        except subprocess.CalledProcessError as failure:
            # pg_restore can quote a private COPY row or SQL payload in stderr.
            # Report only a finite operational category, never the database contents.
            detail = failure.stderr or ''
            if isinstance(detail, bytes):
                detail = detail.decode('utf-8', errors='replace')
            reason = next((label for needle, label in (
                ('password authentication failed', 'authentication'), ('connection refused', 'connection'),
                ('could not connect', 'connection'), ('permission denied', 'permissions'),
                ('already exists', 'target already exists'), ('no space left', 'disk full'),
                ('read-only file system', 'read-only filesystem'), ('unsupported version', 'tool version'),
            ) if needle in detail.lower()), 'database or tool error')
            raise RuntimeError(f'{tool} failed ({reason}, exit {failure.returncode}); no completed backup/restore was published') from None

    def factors_required(self, database):
        exists = self.run('psql', '--dbname', database, '-XAt', '-c',
            "SELECT EXISTS(SELECT FROM information_schema.tables WHERE table_schema='rivet' AND table_name='auth_factors')",
            capture_output=True, text=True).stdout.strip()
        if exists != 't':
            return False
        return self.run('psql', '--dbname', database, '-XAt', '-c',
            'SELECT EXISTS(SELECT FROM rivet.auth_factors WHERE secret IS NOT NULL OR pending IS NOT NULL)',
            capture_output=True, text=True).stdout.strip() == 't'


def properties_unescape(value):
    # java.util.Properties.load(Reader) removes unknown escapes and decodes one UTF-16 unit per \u.
    def decode(match):
        char = match[1]
        if char.startswith('u'):
            if len(char) != 5:
                raise ValueError('Malformed Unicode escape in server.properties')
            return chr(int(char[1:], 16))
        return {'t': '\t', 'n': '\n', 'r': '\r', 'f': '\f'}.get(char, char)
    text = re.sub(r'\\(u[0-9a-fA-F]{0,4}|.)', decode, value)
    return text.encode('utf-16-le', 'surrogatepass').decode('utf-16-le')


def world_name(server):
    text = (server / 'server.properties').read_text(encoding='utf-8')
    world = 'world'
    pending = ''
    for line in text.split('\n'):
        line = line.lstrip(' \t\f')
        if not pending and line.startswith(('#', '!')):
            continue
        line = pending + line
        if (len(line) - len(line.rstrip('\\'))) % 2:
            pending = line[:-1]
            continue
        pending = ''
        key, value = re.fullmatch(r'((?:\\.|[^\\:= \t\f])*)[ \t\f]*[=:]?[ \t\f]*(.*)', line).groups()
        if properties_unescape(key) == 'level-name':
            world = properties_unescape(value)
    if pending:
        raise ValueError('Incomplete continuation in server.properties')
    return relative(world)


def scan(server, roots, world):
    files = {}
    for name in sorted(set(roots)):
        source = safe_path(server / relative(name))
        if not source.exists():
            continue
        candidates = source.rglob('*') if source.is_dir() else [source]
        for item in candidates:
            safe_path(item)
            mode = item.lstat().st_mode
            if stat.S_ISDIR(mode):
                continue
            if not stat.S_ISREG(mode):
                raise ValueError('Only regular files can be backed up')
            path = item.relative_to(server).as_posix()
            if path == world + '/session.lock':
                continue
            files[path] = item
            if len(files) > MAX_FILES:
                raise ValueError('Backup file count exceeds limit')
    return files


def create(server, destination, database, postgres, stopped, extra=()):
    server, destination = safe_path(server), safe_path(destination)
    if not stopped:
        raise ValueError('Stop all server writers and pass --stopped before backup')
    if not IDENTIFIER.fullmatch(database):
        raise ValueError('Invalid database identifier')
    if destination.exists() or destination.is_relative_to(server):
        raise ValueError('Backup destination must be new and outside the server')
    for required in ('server.properties', 'config/rivet-server.toml'):
        if not (server / required).is_file():
            raise ValueError('Missing required server configuration: ' + required)
    settings = tomllib.loads((server / 'config/rivet-server.toml').read_text(encoding='utf-8'))
    if settings.get('database', {}).get('database') != database:
        raise ValueError('Backup database must match config/rivet-server.toml')
    world = world_name(server)
    if not (server / world / 'level.dat').is_file():
        raise ValueError('World level.dat is missing')
    roots = list(BASE_PATHS) + [world] + [relative(value) for value in extra]
    destination.parent.mkdir(parents=True, exist_ok=True)
    pending = Path(tempfile.mkdtemp(prefix=destination.name + '.partial-', dir=destination.parent))
    os.chmod(pending, 0o700)
    with stopped_world(server / world):
        files = scan(server, roots, world)
        states = {name: state(path) for name, path in files.items()}
        factors = postgres.factors_required(database)
        identity = factors or settings.get('auth', {}).get('mode', 'false') != 'false'
        if identity and 'rivet/auth-identity.p12' not in files:
            raise ValueError('Auth backup requires the existing rivet/auth-identity.p12')
        if factors and ('rivet/auth-factors.key' not in files or files['rivet/auth-factors.key'].stat().st_size != 32):
            raise ValueError('Encrypted TOTP records require the matching 32-byte rivet/auth-factors.key')
        manifest = dict(schema=1, createdAt=datetime.now(timezone.utc).isoformat(), database=database,
            world=world, scopes=sorted(set(roots)), factorsRequired=factors, identityRequired=identity, files=[],
            notes=['Stopped-server snapshot; restore database and world together.',
                   'Client personal maps and external adapter directories require their own explicit backup.',
                   'Rivet caches are retained conservatively; session.lock is recreated at startup.'])
        for name, source in sorted(files.items()):
            target = pending / 'server' / name
            copy_private(source, target)
            manifest['files'].append(dict(path='server/' + name, bytes=target.stat().st_size, sha256=sha256(target)))
        dump = pending / 'database.dump'
        with os.fdopen(os.open(dump, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'wb') as output:
            postgres.run('pg_dump', '--format=custom', '--no-owner', '--no-acl', '--dbname', database, stdout=output)
            output.flush()
            os.fsync(output.fileno())
        with dump.open('rb') as archive:
            postgres.run('pg_restore', '--list', stdin=archive, stdout=subprocess.DEVNULL)
        manifest['files'].append(dict(path='database.dump', bytes=dump.stat().st_size, sha256=sha256(dump)))
        # A file added or removed during copying also invalidates the snapshot.
        if set(files) != set(scan(server, roots, world)) or any(state(path) != states[name] for name, path in files.items()):
            raise ValueError('Source file set changed during backup')
        payload = (json.dumps(manifest, ensure_ascii=False, indent=2) + '\n').encode()
        write_private(pending / 'manifest.json', payload)
        write_private(pending / 'manifest.sha256', (hashlib.sha256(payload).hexdigest() + '\n').encode())
        if destination.exists():
            raise ValueError('Backup target appeared during preparation')
        pending.rename(destination)
    return manifest


def trade_backup_directory(world):
    """File-only manifests omit an empty migration backup required by TradeMigration."""
    root = world / 'rivet/trades'
    state = root / 'migration-v2.json'
    if not state.exists():
        return None
    if not state.is_file() or state.stat().st_size > 16384:
        raise ValueError('Invalid Trade migration metadata')
    data = json.loads(state.read_text(encoding='utf-8'))
    identifier = data.get('id') if isinstance(data, dict) else None
    try:
        if not isinstance(identifier, str) or str(uuid.UUID(identifier)) != identifier:
            raise ValueError
    except ValueError as error:
        raise ValueError('Invalid Trade migration identifier') from error
    source = data.get('source')
    if not isinstance(source, dict) or set(source) != {'book.json', 'aborted-drops.json', 'notice-receipts.json'}:
        raise ValueError('Invalid Trade migration file set')
    directory = root / 'legacy-backups' / identifier
    for name, proof in source.items():
        path = directory / name
        if proof == {'bytes': -1, 'hash': ''} and not path.exists():
            continue
        if not path.is_file() or proof != {'bytes': path.stat().st_size, 'hash': sha256(path)}:
            raise ValueError('Trade migration backup missing or inconsistent')
    return directory


def verify(directory):
    directory = safe_path(directory)
    manifest_path = safe_path(directory / 'manifest.json')
    if manifest_path.stat().st_size > 256 * 1024 * 1024:
        raise ValueError('Backup manifest too large')
    payload = manifest_path.read_bytes()
    checksum_path = safe_path(directory / 'manifest.sha256')
    if checksum_path.stat().st_size > 128 or hashlib.sha256(payload).hexdigest() != checksum_path.read_text().strip():
        raise ValueError('Backup manifest checksum mismatch')
    manifest = json.loads(payload)
    if not isinstance(manifest, dict) or manifest.get('schema') != 1 or not isinstance(manifest.get('files'), list) or len(manifest['files']) > MAX_FILES:
        raise ValueError('Unsupported backup manifest')
    if not isinstance(manifest.get('database'), str) or not IDENTIFIER.fullmatch(manifest['database']) or not isinstance(manifest.get('factorsRequired'), bool) or not isinstance(manifest.get('identityRequired'), bool):
        raise ValueError('Invalid backup database metadata')
    names = set()
    for item in manifest['files']:
        if not isinstance(item, dict) or type(item.get('bytes')) is not int or item['bytes'] < 0 or not isinstance(item.get('sha256'), str) or not re.fullmatch('[0-9a-f]{64}', item['sha256']):
            raise ValueError('Invalid backup file metadata')
        name = relative(item['path'])
        if name in names or (name != 'database.dump' and not name.startswith('server/')):
            raise ValueError('Invalid backup file identity')
        names.add(name)
        source = safe_path(directory / name)
        if not source.is_file() or source.stat().st_size != item['bytes'] or sha256(source) != item['sha256']:
            raise ValueError('Backup file missing or checksum mismatch: ' + name)
    required = {'database.dump', 'server/server.properties', 'server/config/rivet-server.toml',
                'server/' + relative(manifest['world']) + '/level.dat'}
    if manifest.get('factorsRequired'):
        required.add('server/rivet/auth-factors.key')
    if manifest['identityRequired']:
        required.add('server/rivet/auth-identity.p12')
    if not required.issubset(names):
        raise ValueError('Backup is incomplete')
    if world_name(directory / 'server') != manifest['world']:
        raise ValueError('Backup world does not match server.properties')
    if manifest['factorsRequired'] and (directory / 'server/rivet/auth-factors.key').stat().st_size != 32:
        raise ValueError('Invalid backed-up TOTP key length')
    actual = set()
    for path in directory.rglob('*'):
        safe_path(path)
        mode = path.lstat().st_mode
        if stat.S_ISREG(mode):
            actual.add(path.relative_to(directory).as_posix())
        elif not stat.S_ISDIR(mode):
            raise ValueError('Unexpected non-regular backup file')
    if actual != names | {'manifest.json', 'manifest.sha256'}:
        raise ValueError('Unexpected or unlisted backup files')
    trade_backup_directory(directory / 'server' / manifest['world'])
    return manifest


def restore_config(path, postgres, target):
    original = path.read_text(encoding='utf-8')
    parsed = tomllib.loads(original)
    expected = copy.deepcopy(parsed)
    database = parsed.get('database', {})
    if not isinstance(database, dict):
        raise ValueError('Invalid restored database settings')
    values = dict(host=postgres.host, port=postgres.port, database=target, username=postgres.user,
                  password='', passwordEnv='RIVET_RESTORE_DB_PASSWORD', pool=database.get('pool', 8),
                  sslMode=database.get('sslMode', 'disable'), sslCert=database.get('sslCert', ''))
    replacement = '[database]\n# Isolated restore; supply its password through RIVET_RESTORE_DB_PASSWORD.\n'
    replacement += '\n'.join(key + ' = ' + json.dumps(value, ensure_ascii=False) for key, value in values.items()) + '\n\n'
    expected['database'] = values
    result, count = re.subn(r'^\[database\][^\n]*\n.*?(?=^\[|\Z)', lambda _: replacement, original, count=1, flags=re.M | re.S)
    if count != 1 or tomllib.loads(result)['database'] != values:
        raise ValueError('Cannot safely redirect restored database settings')
    # A rehearsal must not expose copied API/Builder listeners on production ports.
    for section in ('pack', 'api.http', 'api.websocket'):
        target_section = expected
        for key in section.split('.'):
            target_section = target_section.setdefault(key, {})
            if not isinstance(target_section, dict):
                raise ValueError('Invalid restored listener settings')
        target_section['enabled'] = False
        pattern = r'(^\[' + re.escape(section) + r'\][^\n]*\n)(.*?)(?=^\[|\Z)'
        def disable(match):
            body, found = re.subn(r'^\s*enabled\s*=.*$', 'enabled = false', match[2], count=1, flags=re.M)
            return match[1] + (body if found else 'enabled = false\n' + body)
        result, found = re.subn(pattern, disable, result, count=1, flags=re.M | re.S)
        if not found:
            result += '\n[' + section + ']\nenabled = false\n'
    if tomllib.loads(result) != expected:
        raise ValueError('Cannot safely isolate restored listener settings')
    path.write_text(result, encoding='utf-8')


def restore(directory, destination, target, postgres):
    directory, destination = safe_path(directory), safe_path(destination)
    manifest = verify(directory)
    if not IDENTIFIER.fullmatch(target) or not target.startswith('rivet_restore_') or target == manifest['database']:
        raise ValueError('Restore requires a new rivet_restore_... database, different from the source')
    if destination.exists() or destination.is_relative_to(directory):
        raise ValueError('Restore server directory must be new and outside the backup')
    destination.parent.mkdir(parents=True, exist_ok=True)
    pending = Path(tempfile.mkdtemp(prefix=destination.name + '.partial-', dir=destination.parent))
    os.chmod(pending, 0o700)
    for item in manifest['files']:
        if item['path'].startswith('server/'):
            copy_private(directory / item['path'], pending / item['path'][len('server/'):])
    trade = trade_backup_directory(pending / manifest['world'])
    if trade is not None and not trade.exists():
        trade.parent.mkdir(mode=0o700, exist_ok=True)
        trade.mkdir(mode=0o700)
    restore_config(pending / 'config/rivet-server.toml', postgres, target)
    properties = pending / 'server.properties'
    text = properties.read_text(encoding='utf-8')
    overrides = {'server-ip': '127.0.0.1', 'server-port': '0', 'enable-rcon': 'false', 'enable-query': 'false'}
    for key in overrides:
        text = re.sub(r'^\s*' + re.escape(key) + r'\s*[=:].*\n?', '', text, flags=re.M)
    properties.write_text(text.rstrip() + '\n' + '\n'.join(key + '=' + value for key, value in overrides.items()) + '\n', encoding='utf-8')
    # Never DROP/CLEAN or restore over an existing DB. A failed restore remains a failed rehearsal.
    postgres.run('createdb', '--maintenance-db=postgres', target)
    with (directory / 'database.dump').open('rb') as archive:
        postgres.run('pg_restore', '--dbname', target, '--no-owner', '--no-acl', '--exit-on-error', '--single-transaction', stdin=archive)
    write_private(pending / 'rivet-restore.json', (json.dumps(dict(schema=1, database=target,
        manifestSha256=sha256(directory / 'manifest.json'), originalDatabase=manifest['database'])) + '\n').encode())
    if destination.exists():
        raise ValueError('Restore target appeared during preparation')
    pending.rename(destination)
    return manifest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='operation', required=True)
    backup = commands.add_parser('create')
    backup.add_argument('--server', type=Path, required=True)
    backup.add_argument('--output', type=Path, required=True)
    backup.add_argument('--database', required=True)
    backup.add_argument('--stopped', action='store_true')
    backup.add_argument('--include', action='append', default=[])
    check = commands.add_parser('verify')
    check.add_argument('backup', type=Path)
    rehearsal = commands.add_parser('restore-test')
    rehearsal.add_argument('backup', type=Path)
    rehearsal.add_argument('--server', type=Path, required=True)
    rehearsal.add_argument('--target-database', required=True)
    for command in (backup, rehearsal):
        command.add_argument('--host', default='127.0.0.1')
        command.add_argument('--port', type=int, default=5432)
        command.add_argument('--user', required=True)
        command.add_argument('--container')
    args = parser.parse_args()
    if args.operation == 'verify':
        result = verify(args.backup)
    else:
        postgres = Postgres(args.host, args.port, args.user, args.container)
        if args.operation == 'create':
            result = create(args.server, args.output, args.database, postgres, args.stopped, args.include)
        else:
            result = restore(args.backup, args.server, args.target_database, postgres)
    print('Verified backup files: ' + str(len(result['files'])))
    if args.operation == 'restore-test':
        print('Restored to new targets with loopback Minecraft and Builder/API listeners disabled. Set RIVET_RESTORE_DB_PASSWORD before starting; verify identity, TOTP, inventories and adapter settings in isolation.')


if __name__ == '__main__':
    main()
