import sys
import io
from pathlib import Path
import tempfile
import unittest
from collections import Counter
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import trade_network


class TradeNetwork(unittest.TestCase):
    def test_ci_shards_cover_every_stage_and_preserve_recovery_chains(self):
        stages = [name for suite in trade_network.SUITES for name, _ in trade_network.suite_stages(suite)]
        self.assertEqual(set(name for name, _ in trade_network.STAGES + trade_network.APPEARANCE), set(stages))
        repeated = {name: count for name, count in Counter(stages).items() if count > 1}
        self.assertEqual({'seed': 3, 'offer': 2}, repeated)
        for suite, chain in {
            'recovery': ('offer', 'counter', 'draftLeave', 'draftObserver', 'draftReturn', 'edit',
                         'complete', 'claimA', 'claimB', 'resume', 'gift', 'giftAccept', 'fullResult', 'notices'),
            'inventory': ('cursorDisconnect', 'cursorReconnect'),
            'moderation': ('offer', 'cards', 'admin', 'frozenOwner', 'adminResume', 'adminCancel', 'adminReturn', 'adminReturnB', 'adminQueuedRevoke', 'navigation'),
            'appearance': ('hdReview', 'hdReload', 'officialCape', 'officialCapeReload'),
        }.items():
            positions = [trade_network.SUITES[suite].index(stage) for stage in chain]
            self.assertEqual(sorted(positions), positions, suite)

    def test_suite_cannot_silently_filter_required_stages(self):
        for flags in (['--stage', 'seed'], ['--hd-check'], ['--review']):
            with patch.object(sys, 'argv', ['trade_network.py', 'unused', '--suite', 'recovery', *flags]), patch.object(sys, 'stderr', new=io.StringIO()), patch.object(trade_network.subprocess, 'Popen') as popen:
                with self.assertRaises(SystemExit) as failure:
                    trade_network.main()
                self.assertEqual(2, failure.exception.code)
                popen.assert_not_called()

    def test_prepare_refuses_existing_world_before_writes_or_processes(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            config = work / 'server/server.properties'
            config.parent.mkdir()
            config.write_text('server-port=25565\n')
            with patch.object(sys, 'argv', ['trade_network.py', str(work), '--prepare']), patch.object(trade_network.subprocess, 'run') as run, patch.object(trade_network.subprocess, 'Popen') as popen:
                with self.assertRaisesRegex(ValueError, 'new work directory'):
                    trade_network.main()
            self.assertEqual('server-port=25565\n', config.read_text())
            run.assert_not_called()
            popen.assert_not_called()

    def test_fixture_player_names_and_recovery_stages(self):
        names = [stage for stage, _ in trade_network.STAGES]
        self.assertEqual(len(names), len(set(names)))
        for _, player in trade_network.STAGES:
            self.assertRegex(player, r'^[A-Za-z0-9_]{1,16}$')
        for stage in ('resume', 'cursorDisconnect', 'cursorReconnect', 'adminDenied', 'adminReturn', 'adminReturnB'):
            self.assertIn(stage, names)
