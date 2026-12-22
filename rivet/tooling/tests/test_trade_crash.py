import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock
import uuid
import hashlib

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from trade_crash import (confirm_escrow_commit, verify_recovery, confirm_v2_commit, confirm_v2_pending,
                         read_v2_proof, v2_anchors, verify_v2_tombstones, main)


class TradeCrashProofTest(unittest.TestCase):
    def test_proof_requires_committed_snapshot_and_saved_player(self):
        with tempfile.TemporaryDirectory() as temporary:
            world = Path(temporary)
            journal = world / 'rivet/trades'
            journal.mkdir(parents=True)
            (world / 'playerdata').mkdir()
            book = dict(deals={'deal': dict(left=[], right=[])}, cursors={})
            (journal / 'book.json').write_text(json.dumps(book))
            with self.assertRaisesRegex(RuntimeError, 'exactly one saved player'):
                confirm_escrow_commit(world, 'drop')
            (world / 'playerdata/test.dat').write_bytes(b'synthetic saved player')
            proof = confirm_escrow_commit(world, 'drop')
            self.assertEqual(0, proof['escrow'])
            self.assertEqual(64, len(proof['playerSha256']))
            (journal / 'pending.json').write_text('{}')
            with self.assertRaisesRegex(RuntimeError, 'journal commit'):
                confirm_escrow_commit(world, 'drop')

    def test_cursor_ownership_differs_from_world_drop(self):
        with tempfile.TemporaryDirectory() as temporary:
            world = Path(temporary)
            journal = world / 'rivet/trades'
            journal.mkdir(parents=True)
            (world / 'playerdata').mkdir()
            (world / 'playerdata/test.dat').write_bytes(b'synthetic saved player')
            book = dict(deals={'deal': dict(left=[], right=[])}, cursors={'player': {'data': 'item', 'count': 64}})
            (journal / 'book.json').write_text(json.dumps(book))
            self.assertEqual(64, confirm_escrow_commit(world, 'cursor')['cursor'])
            with self.assertRaisesRegex(RuntimeError, 'escrow/cursor'):
                confirm_escrow_commit(world, 'drag')

    def test_conserved_total_must_also_have_the_right_owner(self):
        with tempfile.TemporaryDirectory() as temporary:
            log = Path(temporary) / 'recovery.log'
            log.write_text('RIVET_TRADE_CRASH_RECOVERY expected=64 actual=64 escrow=64 cursor=0 inventory=0 world=0')
            verify_recovery(log, 'drop', 'sync')
            with self.assertRaisesRegex(RuntimeError, 'ownership'):
                verify_recovery(log, 'drop', None)
            log.write_text('RIVET_TRADE_CRASH_RECOVERY expected=64 actual=64 escrow=0 cursor=0 inventory=0 world=64')
            verify_recovery(log, 'drop', None)
            verify_recovery(log, 'drag', 'autosave')
            with self.assertRaisesRegex(RuntimeError, 'ownership'):
                verify_recovery(log, 'drag', 'write')


class TradeV2CrashProofTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.world = Path(self.temporary.name)
        self.root = self.world / 'rivet/trades'
        self.target = 'v2-' + str(uuid.uuid4())
        self.directory = self.root / self.target
        self.directory.mkdir(parents=True)
        self.player = self.world / 'playerdata/test.dat'
        self.player.parent.mkdir()
        self.player.write_bytes(b'synthetic current physical save')
        self.write(self.root / 'CURRENT', dict(format=2, target=self.target))
        self.write(self.directory / 'HEAD', dict(format=2, sequence=12, hash='a' * 64))
        self.write(self.directory / 'PREPARED', dict(format=2, sequence=0, hash='0' * 64, transaction=''))

    @staticmethod
    def write(path, value):
        path.write_text(json.dumps(value))

    def proof(self, **changes):
        anchors = v2_anchors(self.world)
        proof = dict(storage='v2', nonce='requested', deal=str(uuid.uuid4()), target=self.target,
                     sequence=12, headHash='a' * 64, escrow=0, cursor=0,
                     headSha256=anchors['headSha256'], preparedSha256=anchors['preparedSha256'])
        proof.update(changes)
        return proof

    def test_commit_uses_live_proof_and_never_legacy_book(self):
        (self.root / 'book.json').write_text('unreadable obsolete legacy state')
        result = confirm_v2_commit(self.world, 'drop', self.proof())
        self.assertFalse(result['pending'])
        self.assertEqual(hashlib.sha256(self.player.read_bytes()).hexdigest(), result['playerSha256'])

    def test_current_head_must_match_live_query(self):
        proof = self.proof()
        self.write(self.directory / 'HEAD', dict(format=2, sequence=14, hash='b' * 64))
        with self.assertRaisesRegex(RuntimeError, 'differs from durable'):
            confirm_v2_commit(self.world, 'drop', proof)

    def test_exact_anchor_bytes_are_verified(self):
        proof = self.proof()
        with (self.directory / 'HEAD').open('a') as stream:
            stream.write('\n')
        with self.assertRaisesRegex(RuntimeError, 'differs from durable'):
            confirm_v2_commit(self.world, 'drop', proof)

    def test_commit_rejects_cursor_owner_mismatch(self):
        proof = self.proof(cursor=64)
        self.assertEqual(64, confirm_v2_commit(self.world, 'cursor', proof)['cursor'])
        with self.assertRaisesRegex(RuntimeError, 'escrow/cursor'):
            confirm_v2_commit(self.world, 'drag', proof)

    def test_prepared_anchor_is_unresolved_not_acknowledged(self):
        baseline = self.proof(escrow=64)
        self.write(self.directory / 'PREPARED', dict(format=2, sequence=13, hash='b' * 64, transaction=str(uuid.uuid4())))
        proof = confirm_v2_pending(self.world, 'drop', 'after-sync', baseline)
        self.assertTrue(proof['pending'])
        self.assertEqual(13, proof['prepared']['sequence'])
        with self.assertRaisesRegex(RuntimeError, 'journal commit'):
            confirm_v2_commit(self.world, 'drop', baseline)

    def test_failure_requires_same_store_and_prior_live_baseline(self):
        baseline = self.proof(escrow=64)
        with self.assertRaisesRegex(RuntimeError, 'unresolved v2 handoff'):
            confirm_v2_pending(self.world, 'drop', 'write', baseline)
        self.write(self.directory / 'PREPARED', dict(format=2, sequence=13, hash='b' * 64, transaction=str(uuid.uuid4())))
        for changed in (dict(target='v2-' + str(uuid.uuid4())), dict(sequence=14), dict(escrow=0)):
            with self.subTest(changed=changed), self.assertRaisesRegex(RuntimeError, 'unresolved v2 handoff'):
                confirm_v2_pending(self.world, 'drop', 'sync', dict(baseline, **changed))

    def test_metadata_requires_bounded_canonical_anchor(self):
        for prepared in (dict(format=2, sequence=True, hash='0' * 64, transaction=''),
                         dict(format=2, sequence=0, hash='a' * 64, transaction=''),
                         dict(format=2, sequence=14, hash='a' * 64, transaction=str(uuid.uuid4())),
                         dict(format=2, sequence=13, hash='a' * 64, transaction='../other')):
            self.write(self.directory / 'PREPARED', prepared)
            with self.subTest(prepared=prepared), self.assertRaises(RuntimeError):
                v2_anchors(self.world)
        (self.directory / 'PREPARED').write_bytes(b' ' * 4097)
        with self.assertRaisesRegex(RuntimeError, 'bounded'):
            v2_anchors(self.world)

    def test_target_cannot_escape_fixture_directory(self):
        self.write(self.root / 'CURRENT', dict(format=2, target='../elsewhere'))
        with self.assertRaisesRegex(RuntimeError, 'target identity'):
            v2_anchors(self.world)

    def test_live_marker_requires_unique_requested_nonce(self):
        log = self.world / 'server.log'
        proof = self.proof()
        marker = 'server prefix RIVET_TRADE_CRASH_PROOF ' + json.dumps(proof) + '\n'
        log.write_text(marker)
        self.assertEqual(proof, read_v2_proof(log, 'requested'))
        with self.assertRaisesRegex(RuntimeError, 'unique live'):
            read_v2_proof(log, 'different')
        log.write_text(marker + marker)
        with self.assertRaisesRegex(RuntimeError, 'unique live'):
            read_v2_proof(log, 'requested')

    def test_tombstones_require_actual_recovery_marker(self):
        log = self.world / 'recovery.log'
        log.write_text('RIVET_TRADE_CRASH_TOMBSTONES 1\n')
        verify_v2_tombstones(log, 'sync')
        with self.assertRaisesRegex(RuntimeError, 'tombstones'):
            verify_v2_tombstones(log, None)
        log.write_text('RIVET_TRADE_CRASH_TOMBSTONES 0\n')
        verify_v2_tombstones(log, 'autosave')
        verify_v2_tombstones(log, None)
        with self.assertRaisesRegex(RuntimeError, 'tombstones'):
            verify_v2_tombstones(log, 'write')
        log.write_text('RIVET_TRADE_CRASH_RECOVERY_OK\n')
        with self.assertRaisesRegex(RuntimeError, 'tombstones'):
            verify_v2_tombstones(log, 'sync')

    def test_existing_23_case_ownership_matrix_keeps_native_pickup_boundary(self):
        # Three clean transfers, twelve faults, remote/drag recovery, and six pickup/control cases.
        cases = [(operation, None, None, False) for operation in ('drop', 'drag', 'cursor')]
        cases += [('drop', fault, None, False) for fault in (
            'serialize', 'write', 'sync', 'after-write', 'after-sync', 'autosave',
            'uuid', 'marker', 'chunk', 'join-uuid', 'join-marker', 'join-items')]
        cases += [('drop', 'sync', None, False), ('drag', 'sync', None, False)]
        cases += [('drop', None, pickup, vanilla) for pickup in ('before', 'after', 'player-save') for vanilla in (False, True)]
        self.assertEqual(23, len(cases))
        log = self.world / 'recovery.log'
        for operation, fault, pickup, vanilla in cases:
            rejected = fault is not None and fault != 'autosave'
            if pickup == 'player-save':
                ownership = (128, 0, 0, 64, 64)
            elif rejected and operation == 'drop':
                ownership = (64, 64, 0, 0, 0)
            elif operation == 'cursor' or rejected:
                ownership = (64, 0, 64, 0, 0)
            else:
                ownership = (64, 0, 0, 0, 64)
            total, escrow, cursor, inventory, world = ownership
            log.write_text(f'RIVET_TRADE_CRASH_RECOVERY expected={total} actual={total} escrow={escrow} cursor={cursor} inventory={inventory} world={world}\n')
            with self.subTest(operation=operation, fault=fault, pickup=pickup, vanilla=vanilla):
                verify_recovery(log, operation, fault, pickup)

    def test_prepared_legacy_fixture_is_rejected_with_or_without_compatibility_flag(self):
        work = self.world / 'prepared'; work.mkdir()
        fixture = dict(database='rivet_trade_crash_test', databasePort=15432, operation='drop', fault=None)
        arguments = ['trade_crash.py', str(work), '--prepared', '--database-port', '15432', '--database', 'rivet_trade_crash_test']
        self.write(work / 'crash-fixture.json', dict(fixture=fixture, port=25565))
        for flags in ([], ['--storage-v2']):
            with self.subTest(flags=flags), mock.patch('sys.argv', arguments + flags), mock.patch.dict('os.environ', RIVET_TEST_DB_PASSWORD='fixture-only-test'):
                with self.assertRaisesRegex(RuntimeError, 'identity differs'):
                    main()
