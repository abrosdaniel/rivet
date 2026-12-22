import copy
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ui_consumer_profile as profile


class UiConsumerProfileTest(unittest.TestCase):
    @staticmethod
    def record():
        return dict(variant='current', fixtureInputs='fixture', warmFrames=120, measuredFrames=240,
                    fixedUnderlay=True, actualTradeTransport=True, directTerrainVerified=True, syntheticTabPlayers=96,
                    syntheticMapMarkers=4096, tradeRows=14, tradeDatasetSha256='a' * 64, glyphPixelCrc='bd3b2ad7', loadedClasses={str(i): 'hash' for i in range(7)},
                    scenes=[dict(scene=scene, pixelCrc32='12345678', endpointPixelsEqual=True,
                                 terrainCrc32={str(i): 'cafef00d' for i in range(9)} if scene == 'worldmap-4096' else {},
                                 consumerAssertions=True, fontScopeRestored=True,
                                 **{metric: dict(mean=2, p50=1, p95=3, p99=3, max=3) for metric in profile.METRICS})
                            for scene in profile.SCENES])

    def test_real_comparison_requires_three_interleaved_pairs(self):
        self.assertEqual(profile.plan(3, False), [(1, 'before'), (1, 'current'), (2, 'current'), (2, 'before'), (3, 'before'), (3, 'current')])
        with self.assertRaises(ValueError):
            profile.plan(2, False)
        self.assertEqual(profile.plan(1, True), [(1, 'before'), (1, 'current')])

    def test_requires_each_actual_consumer_and_its_correctness_evidence(self):
        for mutate in (
            lambda row: row['scenes'].pop(),
            lambda row: row['scenes'][2].update(endpointPixelsEqual=False),
            lambda row: row['scenes'][3].update(fontScopeRestored=False),
            lambda row: row.update(actualTradeTransport=False),
            lambda row: row.update(directTerrainVerified=False),
            lambda row: row.update(tradeRows=10),
            lambda row: row.update(fixtureInputs='old'),
            lambda row: row['scenes'][0]['renderCpuNanos'].update(mean=float('nan')),
            lambda row: row.update(glyphPixelCrc=None),
            lambda row: row['loadedClasses'].update({'0': 'tampered'}),
            lambda row: row['scenes'][0].update(terrainCrc32={}),
        ):
            with self.subTest(mutate=mutate):
                record = self.record(); mutate(record)
                with self.assertRaises((ValueError, TypeError)):
                    profile.validate_record(record, 'current', 'fixture', {str(i): 'hash' for i in range(7)})

    def test_signature_detects_pixel_and_persisted_dataset_changes(self):
        record = self.record(); expected = profile.validate_record(record, 'current', 'fixture', {str(i): 'hash' for i in range(7)})
        changed = copy.deepcopy(record); changed['scenes'][1]['pixelCrc32'] = 'cafef00d'
        self.assertNotEqual(expected, profile.validate_record(changed, 'current', 'fixture', {str(i): 'hash' for i in range(7)}))
        changed = copy.deepcopy(record); changed['tradeDatasetSha256'] = 'b' * 64
        self.assertNotEqual(expected, profile.validate_record(changed, 'current', 'fixture', {str(i): 'hash' for i in range(7)}))
        changed = copy.deepcopy(record); changed['scenes'][0]['terrainCrc32']['0'] = 'deadbeef'
        self.assertNotEqual(expected, profile.validate_record(changed, 'current', 'fixture', {str(i): 'hash' for i in range(7)}))

    def fixture_classes(self, root):
        for name in ('before', 'current'):
            folder = root / name / profile.PREFIX; folder.mkdir(parents=True)
            for owner in ('UiFont', 'UiCanvas', 'UiCanvasLifecycle', 'UiRenderMetrics', 'TradeClient'):
                (folder / (owner + '.class')).write_bytes(owner.encode())
            for owner in ('UiTextMetrics', 'SkiaUiBackend'):
                (folder / (owner + '.class')).write_bytes((name + owner).encode())
            (folder / ('UiTextMetrics$' + name + '.class')).write_bytes(name.encode())
        return profile.family_files(root / 'before', profile.FAMILIES)

    def test_overlay_replaces_only_selected_families_including_removed_nested_classes(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); pinned = self.fixture_classes(root)
            with patch.object(profile, 'BEFORE', pinned):
                proof = profile.prepare_before(root / 'current', root / 'before', root / 'output')
            self.assertEqual(profile.family_files(root / 'output', profile.FAMILIES), pinned)
            self.assertFalse((root / 'output' / profile.PREFIX / 'UiTextMetrics$current.class').exists())
            self.assertEqual((root / 'output' / profile.PREFIX / 'TradeClient.class').read_bytes(), b'TradeClient')
            self.assertEqual(proof['identicalOtherMainFiles'], 5)

    def test_refuses_tampered_baseline_or_changed_shared_instrumentation(self):
        for target in ('UiTextMetrics', 'UiRenderMetrics', 'UiCanvas'):
            with self.subTest(target=target), tempfile.TemporaryDirectory() as temp:
                root = Path(temp); pinned = self.fixture_classes(root)
                (root / 'before' / profile.PREFIX / (target + '.class')).write_bytes(b'changed')
                with patch.object(profile, 'BEFORE', pinned), self.assertRaises(ValueError):
                    profile.prepare_before(root / 'current', root / 'before', root / 'output')
                self.assertFalse((root / 'output').exists())

    def test_refuses_symlink_in_unrelated_runtime_owner(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); pinned = self.fixture_classes(root)
            path = root / 'current' / profile.PREFIX / 'TradeClient.class'; path.unlink()
            path.symlink_to(root / 'before' / profile.PREFIX / 'TradeClient.class')
            with patch.object(profile, 'BEFORE', pinned), self.assertRaises(ValueError):
                profile.prepare_before(root / 'current', root / 'before', root / 'output')

    def test_configuration_keeps_credentials_in_environment_and_disables_public_services(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / 'config.toml'
            path.write_text('[database]\nusername = "rivet_test"\npasswordEnv = "RIVET_TEST_DB_PASSWORD"\n'
                            '[pack]\nenabled = true\n[api.http]\nenabled = true\n[api.websocket]\nenabled = true\n')
            profile.configure(path, 'isolated_user')
            value = path.read_text()
            self.assertEqual(value.count('enabled = false'), 3)
            self.assertIn('username = "isolated_user"', value)
            self.assertIn('passwordEnv = "RIVET_TEST_DB_PASSWORD"', value)
            path.write_text('[database]\nusername = "old"\n')
            with self.assertRaises(ValueError):
                profile.configure(path, 'isolated_user')


if __name__ == '__main__':
    unittest.main()
