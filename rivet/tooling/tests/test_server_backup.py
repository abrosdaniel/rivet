import json
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import tomllib
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import server_backup as backup


class FakePostgres:
    host, port, user = '127.0.0.1', 55432, 'fixture'

    def __init__(self, factors=False, fail=None, mutation=None):
        self.factors, self.fail, self.mutation, self.calls = factors, fail, mutation, []

    def factors_required(self, database):
        return self.factors

    def run(self, tool, *options, **kwargs):
        self.calls.append((tool, options))
        if tool == self.fail:
            raise subprocess.CalledProcessError(1, tool)
        if tool == 'pg_dump':
            kwargs['stdout'].write(b'PGDMP fixture')
            if self.mutation:
                self.mutation()


class ServerBackup(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        self.server, self.saved = self.root / 'source', self.root / 'saved'
        self.server.mkdir()
        self.files = {
            'server.properties': b'level-name=world\nserver-ip=0.0.0.0\nserver-port=25565\nenable-rcon=true\n',
            'config/rivet-server.toml': b'[database]\nhost="production.invalid"\nport=5432\ndatabase="source"\nusername="owner"\npassword="fixture-password"\n[pack]\nenabled=true\n[api.http]\n  enabled=true\n',
            'world/level.dat': b'world metadata',
            'world/playerdata/player.dat': b'UUID and inventory',
            'world/data/rivet_trades.dat': b'escrow and receipts',
            'world/entities/r.0.0.mca': b'claimed item entities',
            'rivet/auth-factors.key': bytes(range(32)),
            'rivet/auth-identity.p12': b'identity fixture',
            'rivet/pack/published/current.json': b'{"manifest":"fixed"}',
            'rivet/identity/adapter.json': b'{"uuid":"stable"}',
            'mods/rivet.jar': b'packaged revision',
            'indexor/identity.json': b'adapter identity',
        }
        for name, content in self.files.items():
            path = self.server / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)

    def create(self, pg=None):
        pg = pg or FakePostgres(factors=True)
        return backup.create(self.server, self.saved, 'source', pg, True, ['indexor'])

    def test_old_world_cannot_replace_active_world_in_verified_backup(self):
        (self.server / 'active').mkdir()
        (self.server / 'active/level.dat').write_bytes(b'current')
        (self.server / 'server.properties').write_text('level-name=world\nlevel-name:active\n')
        self.create()
        paths = {f['path'] for f in backup.verify(self.saved)['files']}
        self.assertIn('server/active/level.dat', paths)
        self.assertNotIn('server/world/level.dat', paths)

    def test_verify_rejects_old_snapshot_with_wrong_world(self):
        (self.server / 'server.properties').write_text('level-name:active\n')
        with patch.object(backup, 'world_name', return_value='world'):
            self.create()
        with self.assertRaisesRegex(ValueError, 'Backup world'):
            backup.verify(self.saved)

    def test_java_property_syntax_and_fail_closed(self):
        path = self.server / 'server.properties'
        for entry in ['level-name active', 'level-name = ac\\\n  tive', r'level\u002dname:\u0061ctive']:
            path.write_text('!level-name=ignored\n' + entry)
            self.assertEqual('active', backup.world_name(self.server))
        for entry in [r'level-name=\u00xx', r'level-name=..\/outside', 'level-name=']:
            path.write_text(entry)
            with self.assertRaises(ValueError):
                backup.world_name(self.server)

    def trade_fixture(self, identifier='01234567-89ab-cdef-0123-456789abcdef', missing=False):
        root = self.server / 'world/rivet/trades'
        root.mkdir(parents=True)
        source = {name: dict(bytes=-1, hash='') for name in
                  ('book.json', 'aborted-drops.json', 'notice-receipts.json')}
        if missing:
            source['book.json'] = dict(bytes=0, hash=hashlib.sha256(b'').hexdigest())
        (root / 'migration-v2.json').write_text(json.dumps(dict(id=identifier, source=source)))
        return root / 'legacy-backups' / identifier

    def test_empty_trade_backup_survives_file_only_snapshot(self):
        empty = self.trade_fixture()
        empty.mkdir(parents=True)
        self.create()
        destination = self.root / 'restore'
        backup.restore(self.saved, destination, 'rivet_restore_fixture', FakePostgres())
        restored = destination / empty.relative_to(self.server)
        self.assertTrue(restored.is_dir())
        self.assertEqual(list(restored.iterdir()), [])

    def test_missing_trade_file_is_not_an_empty_snapshot(self):
        self.trade_fixture(missing=True)
        self.create()
        pg = FakePostgres()
        with self.assertRaisesRegex(ValueError, 'Trade'):
            backup.restore(self.saved, self.root / 'restore', 'rivet_restore_fixture', pg)
        self.assertEqual(pg.calls, [])

    def test_trade_directory_requires_canonical_id(self):
        self.trade_fixture('../../escape')
        self.create()
        with self.assertRaisesRegex(ValueError, 'Trade'):
            backup.verify(self.saved)

    def test_complete_snapshot_restores_new_targets_and_retains_originals(self):
        self.create()
        manifest = backup.verify(self.saved)
        self.assertTrue(manifest['factorsRequired'])
        self.assertEqual(len(self.files) + 1, len(manifest['files']))
        pg = FakePostgres()
        destination = self.root / 'restored'
        backup.restore(self.saved, destination, 'rivet_restore_fixture', pg)
        restored = tomllib.loads((destination / 'config/rivet-server.toml').read_text())
        self.assertEqual('rivet_restore_fixture', restored['database']['database'])
        self.assertEqual('', restored['database']['password'])
        self.assertEqual('RIVET_RESTORE_DB_PASSWORD', restored['database']['passwordEnv'])
        self.assertEqual('127.0.0.1', restored['database']['host'])
        self.assertFalse(restored['pack']['enabled'])
        self.assertFalse(restored['api']['http']['enabled'])
        self.assertFalse(restored['api']['websocket']['enabled'])
        self.assertIn('server-ip=127.0.0.1\nserver-port=0', (destination / 'server.properties').read_text())
        self.assertEqual(['createdb', 'pg_restore'], [call[0] for call in pg.calls])
        self.assertIn('--single-transaction', pg.calls[1][1])
        self.assertNotIn('--clean', pg.calls[1][1])
        for name, expected in self.files.items():
            self.assertEqual(expected, (self.server / name).read_bytes())
            self.assertEqual(expected, (self.saved / 'server' / name).read_bytes())
            if name not in ('server.properties', 'config/rivet-server.toml'):
                self.assertEqual(expected, (destination / name).read_bytes())
        if os.name != 'nt':
            self.assertEqual(0o700, self.saved.stat().st_mode & 0o777)
            self.assertEqual(0o600, (self.saved / 'server/rivet/auth-factors.key').stat().st_mode & 0o777)

    def test_corrupt_missing_or_unlisted_files_reject_before_any_database_write(self):
        self.create()
        key = self.saved / 'server/rivet/auth-factors.key'
        original = key.read_bytes()
        for kind in ('corrupt', 'missing', 'extra'):
            with self.subTest(kind=kind):
                if kind == 'corrupt': key.write_bytes(bytes(32))
                if kind == 'missing': key.unlink()
                if kind == 'extra': (self.saved / 'extra').write_bytes(b'extra')
                pg = FakePostgres()
                with self.assertRaises(ValueError):
                    backup.restore(self.saved, self.root / 'restore', 'rivet_restore_fixture', pg)
                self.assertEqual([], pg.calls)
                key.write_bytes(original)
                (self.saved / 'extra').unlink(missing_ok=True)

    def test_factor_key_required_but_never_created_or_replaced(self):
        key = self.server / 'rivet/auth-factors.key'
        for value in (None, b'bad'):
            if value is None: key.unlink()
            else: key.write_bytes(value)
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, 'matching 32-byte'):
                self.create()
            self.assertFalse(self.saved.exists())
            self.assertEqual(value, key.read_bytes() if key.exists() else None)

    def test_failure_does_not_promote_backup_or_restore(self):
        for tool in ('pg_dump', 'pg_restore'):
            with self.subTest(tool=tool), self.assertRaises(subprocess.CalledProcessError):
                self.create(FakePostgres(fail=tool))
            self.assertFalse(self.saved.exists())
        with patch.object(backup, 'copy_private', side_effect=OSError('disk full or read-only')):
            with self.assertRaises(OSError): self.create()
        self.assertFalse(self.saved.exists())
        self.create()
        for tool in ('createdb', 'pg_restore'):
            pg = FakePostgres(fail=tool)
            target = self.root / ('restore-' + tool)
            with self.subTest(tool=tool), self.assertRaises(subprocess.CalledProcessError):
                backup.restore(self.saved, target, 'rivet_restore_fixture', pg)
            self.assertFalse(target.exists())
            self.assertNotIn('dropdb', [call[0] for call in pg.calls])

    def test_database_failure_never_exposes_private_copy_payload(self):
        failure = subprocess.CalledProcessError(1, 'pg_restore', stderr=b'permission denied; COPY private-message and fixture-password')
        with patch.object(backup.subprocess, 'run', side_effect=failure):
            with self.assertRaisesRegex(RuntimeError, 'pg_restore failed \\(permissions') as result:
                backup.Postgres('127.0.0.1', 5432, 'fixture').run('pg_restore', '--dbname', 'rivet_restore_fixture')
        self.assertNotIn('private-message', str(result.exception))
        self.assertNotIn('fixture-password', str(result.exception))
        self.assertIsNone(result.exception.__cause__)

    def test_late_world_mutation_invalidates_snapshot(self):
        pg = FakePostgres(mutation=lambda: (self.server / 'world/level.dat').write_bytes(b'changed'))
        with self.assertRaisesRegex(ValueError, 'changed'):
            self.create(pg)
        self.assertFalse(self.saved.exists())

    def test_new_target_stopped_server_and_database_identity_are_required(self):
        with self.assertRaises(ValueError):
            backup.create(self.server, self.saved, 'source', FakePostgres(), False)
        with self.assertRaisesRegex(ValueError, 'must match'):
            backup.create(self.server, self.saved, 'other', FakePostgres(), True)
        self.create()
        for target in ('source', 'other', 'rivet_restore_bad;DROP'):
            with self.subTest(target=target), self.assertRaises(ValueError):
                backup.restore(self.saved, self.root / 'restore', target, FakePostgres())
        existing = self.root / 'existing'
        existing.mkdir()
        with self.assertRaises(ValueError):
            backup.restore(self.saved, existing, 'rivet_restore_fixture', FakePostgres())

    def test_invalid_manifest_and_missing_identity_are_rejected(self):
        identity = self.server / 'rivet/auth-identity.p12'
        identity.unlink()
        with self.assertRaisesRegex(ValueError, 'existing rivet/auth-identity'):
            self.create()
        identity.write_bytes(b'identity')
        self.create()
        path = self.saved / 'manifest.json'
        original = path.read_bytes()
        for change in ('traversal', 'duplicate', 'negative-size', 'missing-identity'):
            manifest = json.loads(original)
            if change == 'traversal': manifest['files'][0]['path'] = '../outside'
            if change == 'duplicate': manifest['files'].append(manifest['files'][0])
            if change == 'negative-size': manifest['files'][0]['bytes'] = -1
            if change == 'missing-identity':
                manifest['files'] = [item for item in manifest['files'] if item['path'] != 'server/rivet/auth-identity.p12']
            payload = json.dumps(manifest).encode()
            path.write_bytes(payload)
            (self.saved / 'manifest.sha256').write_text(hashlib.sha256(payload).hexdigest())
            with self.subTest(change=change), self.assertRaises(ValueError):
                backup.verify(self.saved)

    @unittest.skipIf(os.name == 'nt', 'POSIX lock process; Windows lock is covered by native rehearsal')
    def test_running_world_file_lock_blocks_backup(self):
        script = 'import fcntl,sys; f=open(sys.argv[1],"a+b"); fcntl.lockf(f,fcntl.LOCK_EX); print("locked",flush=True); sys.stdin.read()'
        process = subprocess.Popen([sys.executable, '-c', script, str(self.server / 'world/session.lock')], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        try:
            self.assertEqual('locked', process.stdout.readline().strip())
            with self.assertRaisesRegex(ValueError, 'World is locked'):
                self.create()
            self.assertFalse(self.saved.exists())
        finally:
            process.communicate('', timeout=5)

    @unittest.skipIf(os.name == 'nt', 'Creating symlinks requires privilege on Windows')
    def test_symlinks_and_path_traversal_are_rejected(self):
        (self.server / 'rivet/link').symlink_to(self.server / 'world/level.dat')
        with self.assertRaisesRegex(ValueError, 'Symbolic'):
            self.create()
        for path in ('../outside', '/absolute', '.', 'a//b', 'a\\b'):
            with self.subTest(path=path), self.assertRaises(ValueError):
                backup.relative(path)


if __name__ == '__main__':
    unittest.main()
