"""Opt-in real PostgreSQL backup rehearsal. Creates/drops only its own unique databases."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import uuid

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))
import server_backup as backup


@unittest.skipUnless(os.getenv('RIVET_TEST_BACKUP_CLASSPATH'), 'Requires isolated PostgreSQL and compiled core classpath')
class ServerBackupPostgres(unittest.TestCase):
    def test_real_dump_restore_preserves_identity_factors_notices_and_world(self):
        suffix = uuid.uuid4().hex
        source, target = 'rivet_backup_' + suffix, 'rivet_restore_' + suffix
        pg = backup.Postgres(os.getenv('RIVET_TEST_DB_HOST', '127.0.0.1'), int(os.getenv('RIVET_TEST_DB_PORT', '5432')),
                             os.getenv('RIVET_TEST_DB_USER', 'rivet_test'))
        created = []
        def sql(database, statement):
            return pg.run('psql', '--dbname', database, '-XqAt', '-v', 'ON_ERROR_STOP=1', input=statement,
                          capture_output=True, text=True).stdout
        def factors(operation, database, server):
            result = subprocess.run([str(Path(os.environ['JAVA_HOME']) / 'bin/java'), '-cp', os.environ['RIVET_TEST_BACKUP_CLASSPATH'],
                str(TOOLS / 'fixtures/BackupFactorProbe.java'), operation, database, str(server)], capture_output=True, text=True, check=True)
            self.assertIn('RIVET_BACKUP_FACTOR_OK', result.stdout)
        pg.run('createdb', '--maintenance-db=postgres', source)
        created.append(source)
        try:
            migrations = sorted((TOOLS.parent / 'core/src/main/resources/rivet/migrations').glob('*.sql'))
            with tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary).resolve()
                server, saved, restored = root / 'server', root / 'backup', root / 'restored'
                files = {
                    'config/rivet-server.toml': ('[database]\nhost="127.0.0.1"\nport=5432\ndatabase="' + source + '"\nusername="fixture"\npassword="fixture"\n').encode(),
                    'server.properties': b'level-name=world\n',
                    'world/level.dat': b'world-fixture',
                    'world/playerdata/player.dat': b'UUID/inventory/claim receipts fixture',
                    'world/rivet/trades/pending.json': b'{"fixture":"escrow and receipt snapshot"}',
                    'world/entities/r.0.0.mca': b'item entities fixture',
                    'rivet/pack/published/current.json': b'{"fixture":"publication manifest"}',
                }
                for name, content in files.items():
                    path = server / name
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_bytes(content)
                factors('seed', source, server)
                self.assertEqual(str(len(migrations)), sql(source, 'SELECT max(version) FROM rivet.schema_versions').strip())
                files['rivet/auth-identity.p12'] = (server / 'rivet/auth-identity.p12').read_bytes()
                sql(source, """INSERT INTO rivet.notices(recipient,body) VALUES ('00000000-0000-0000-0000-000000000021','{"title":"Restore fixture"}');
                    INSERT INTO rivet.community_events(topic,entity,recipient,created) VALUES ('groups','backup-fixture','fixture',1);
                    INSERT INTO rivet.auth_backup_codes(account,digest) VALUES ('00000000-0000-0000-0000-000000000021','fixture-hashed-code');""")
                snapshot_query = '\n'.join("SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]') FROM rivet." + table + ' t;'
                    for table in ('schema_versions', 'auth_accounts', 'auth_factors', 'auth_backup_codes', 'notices', 'community_events'))
                before = sql(source, snapshot_query)
                manifest = backup.create(server, saved, source, pg, True)
                self.assertTrue(manifest['factorsRequired'])
                backup.verify(saved)
                created.append(target)  # Unique name belongs only to this fixture, including failed restores.
                backup.restore(saved, restored, target, pg)
                self.assertEqual(before, sql(target, snapshot_query))
                self.assertEqual(before, sql(source, snapshot_query))
                factors('verify', target, restored)
                for name in files:
                    if name not in ('server.properties', 'config/rivet-server.toml'):
                        self.assertEqual(files[name], (restored / name).read_bytes())
                key = restored / 'rivet/auth-factors.key'
                matching_key = key.read_bytes()
                key.write_bytes(os.urandom(32))
                with self.assertRaises(subprocess.CalledProcessError):
                    factors('verify', target, restored)
                key.write_bytes(matching_key)
                factors('verify', target, restored)
                self.assertEqual(before, sql(target, snapshot_query))
        finally:
            for database in reversed(created):
                pg.run('dropdb', '--if-exists', database)


if __name__ == '__main__':
    unittest.main()
