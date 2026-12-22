import copy
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from map_profile import measurement_plan, validate_mixed, validate_work


class MapProfileTest(unittest.TestCase):
    @staticmethod
    def metrics():
        mixed = dict(policy='shared', terrainTiles=9, regionUploads=24, minimapUploads=1,
                     uploadedPixelsPreserved=True, explorationPreserved=True, uninterruptibleUnitsIncluded=True,
                     tickChargesPreserved=True, accountedTicks=12,
                     neighborBiomeInvalidation=True, partialScanRestarted=True,
                     sampleConvergenceFrame=14, uploadConvergenceFrame=8, portraitConvergenceFrame=11,
                     allConvergenceFrame=14, terrainCrc32={str(i): 'abc' for i in range(9)},
                     stageWork={kind: dict(admitted=20) for kind in ('SAMPLE', 'UPLOAD', 'PORTRAIT')})
        return dict(framePolicy='shared', framesPerWave=128, profilingDisabledOutsideMeasurement=True,
                    waves=[dict(mixed=copy.deepcopy(mixed), pixelCrc32={str(i): 'def' for i in range(20)}) for _ in range(8)])

    def test_both_policies_are_interleaved_with_reversed_process_order(self):
        self.assertEqual(measurement_plan('mixed', 3, 'both'), [
            (1, 'accounting'), (1, 'shared'), (2, 'shared'), (2, 'accounting'), (3, 'accounting'), (3, 'shared')])
        self.assertEqual(measurement_plan('mixed', 3, 'shared'), [(1, 'shared'), (2, 'shared'), (3, 'shared')])
        with self.assertRaises(ValueError):
            measurement_plan('mixed', 2, 'both')
        self.assertEqual(len(measurement_plan('terrain', 1, 'both')), 1)

    def test_requires_actual_consumers_and_convergence_not_only_success_marker(self):
        for mutate in (
            lambda row: row['mixed'].update(uploadedPixelsPreserved=False),
            lambda row: row['mixed'].update(explorationPreserved=False),
            lambda row: row['mixed'].update(uninterruptibleUnitsIncluded=False),
            lambda row: row['mixed'].update(tickChargesPreserved=False),
            lambda row: row['mixed'].update(neighborBiomeInvalidation=False),
            lambda row: row['mixed'].update(partialScanRestarted=False),
            lambda row: row['mixed'].update(sampleConvergenceFrame=0),
            lambda row: row['mixed']['stageWork']['UPLOAD'].update(admitted=0),
            lambda row: row['pixelCrc32'].pop('1'),
        ):
            with self.subTest(mutate=mutate):
                metrics = self.metrics();mutate(metrics['waves'][4])
                with self.assertRaises(ValueError):
                    validate_mixed(metrics, 'shared')

    def test_rejects_changed_pixels_after_deferred_work(self):
        for target in ('portrait', 'terrain'):
            metrics = self.metrics();row = metrics['waves'][3]
            (row['pixelCrc32'] if target == 'portrait' else row['mixed']['terrainCrc32'])['1'] = 'changed'
            with self.assertRaisesRegex(ValueError, 'pixels changed'):
                validate_mixed(metrics, 'shared')

    def test_binds_policy_and_complete_measured_wave_evidence(self):
        metrics = self.metrics()
        self.assertEqual(validate_mixed(metrics, 'shared'), (metrics['waves'][0]['pixelCrc32'], metrics['waves'][0]['mixed']['terrainCrc32']))
        with self.assertRaises(ValueError):
            validate_mixed(metrics, 'accounting')
        metrics['profilingDisabledOutsideMeasurement'] = False
        with self.assertRaises(ValueError):
            validate_mixed(metrics, 'shared')
        metrics['profilingDisabledOutsideMeasurement'] = True
        metrics['waves'].pop()
        with self.assertRaises(ValueError):
            validate_mixed(metrics, 'shared')

    def test_accepts_only_fresh_profiles_or_prepared_classes_without_profile_data(self):
        with tempfile.TemporaryDirectory() as parent:
            work = Path(parent) / 'work'
            self.assertEqual(validate_work(work), work.resolve())
            (work / 'build').mkdir(parents=True)
            (work / 'build/classes').mkdir()
            self.assertEqual(validate_work(work), work.resolve())
            (work / 'server').mkdir()
            with self.assertRaises(ValueError):
                validate_work(work)
            self.assertTrue((work / 'server').is_dir())

    def test_rejects_symlink_build_and_existing_diagnostics(self):
        with tempfile.TemporaryDirectory() as parent:
            work = Path(parent) / 'work';work.mkdir()
            target = Path(parent) / 'classes';target.mkdir()
            (work / 'build').symlink_to(target, target_is_directory=True)
            with self.assertRaises(ValueError):
                validate_work(work)
            (work / 'build').unlink();(work / 'measurements.json').write_text('evidence')
            with self.assertRaises(ValueError):
                validate_work(work)


if __name__ == '__main__':
    unittest.main()
