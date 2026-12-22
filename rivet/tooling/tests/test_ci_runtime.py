import json
from pathlib import Path
import platform
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ci_runtime as m


class Runtime(unittest.TestCase):
    def test_dependency_lock_change_invalidates_runtime(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            lock = root / 'rivet/mod/gradle.lockfile'
            lock.parent.mkdir(parents=True)
            lock.write_text('library:1.0=compileClasspath\n')
            with patch.object(m.subprocess, 'check_output', return_value=b'rivet/mod/gradle.lockfile\0'):
                before = m.runtime_inputs(root)
                lock.write_text('library:1.1=compileClasspath\n')
                self.assertNotEqual(before, m.runtime_inputs(root))

    def test_dirty_inputs_include_untracked_and_deleted_sources_but_not_agent_notes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / 'rivet/core/src/main/java/Added.java'
            source.parent.mkdir(parents=True)
            source.write_text('class Added {}')
            notes = root / 'ai/CONTEXT.md'
            notes.parent.mkdir()
            notes.write_text('first')
            names = b'rivet/core/src/main/java/Added.java\0ai/CONTEXT.md\0'
            with patch.object(m.subprocess, 'check_output', return_value=names):
                first = m.runtime_inputs(root)
                notes.write_text('second')
                self.assertEqual(first, m.runtime_inputs(root))
                source.write_text('class Added { int value; }')
                second = m.runtime_inputs(root)
                self.assertNotEqual(first, second)
                source.unlink()
                self.assertNotEqual(second, m.runtime_inputs(root))

    def test_changed_inputs_cannot_be_exported_as_tested_runtime(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'build-inputs.json').write_text(json.dumps({'inputs': 'before'}))
            with patch.object(m, 'identity', return_value={'inputs': 'after'}):
                with self.assertRaisesRegex(ValueError, 'changed after preparation'):
                    m.export(root, root, root / 'runtime')
            self.assertFalse((root / 'runtime').exists())

    def test_mid_build_edit_fails_instead_of_certifying_changed_sources(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict('os.environ', {}, clear=True):
            root = Path(tmp)
            with patch.object(m, 'identity', side_effect=[{'inputs': 'before'}, {'inputs': 'after'}]), patch.object(m.subprocess, 'run'):
                with self.assertRaisesRegex(ValueError, 'changed during preparation'):
                    m.build_or_restore(root, root, root / 'init.gradle')
            self.assertFalse((root / 'build-inputs.json').exists())
            self.assertEqual('failed', json.loads((root / 'prepare-metrics.json').read_text())['status'])

    def test_failed_preparation_retains_timing_and_stays_failed(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict('os.environ', {}, clear=True):
            root = Path(tmp)
            with patch.object(m, 'identity', return_value={'inputs': 'abc'}), patch.object(m.subprocess, 'run', side_effect=subprocess.CalledProcessError(1, 'gradlew')):
                with self.assertRaises(subprocess.CalledProcessError):
                    m.build_or_restore(root, root, root / 'init.gradle', extra_tasks=['build'])
            metrics = json.loads((root / 'prepare-metrics.json').read_text())
            self.assertEqual('failed', metrics['status'])
            self.assertIn('build', metrics['tasks'])
            self.assertGreaterEqual(metrics['seconds'], 0)

    def test_verification_and_fixture_packaging_share_one_gradle_invocation(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict('os.environ', {}, clear=True):
            root = Path(tmp)
            with patch.object(m, 'identity', return_value={'inputs': 'abc'}), patch.object(m.subprocess, 'run') as build:
                m.build_or_restore(root, root, root / 'init.gradle',
                                   extra_tasks=[':mod:compatibilityTestJar', 'build'])
            build.assert_called_once()
            command = build.call_args.args[0]
            self.assertEqual(str(root / 'gradle'), command[command.index('--project-cache-dir') + 1])
            for task in (':mod:classes', ':mod:compileUiHarnessJava', ':mod:prepareServerRun',
                         ':mod:prepareClientRun', ':mod:compatibilityTestJar', 'build'):
                self.assertIn(task, command)
            self.assertTrue(build.call_args.kwargs['check'])

    def test_verification_cannot_silently_reuse_a_prepared_runtime(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict('os.environ', RIVET_TEST_RUNTIME=tmp):
            with patch.object(m.subprocess, 'run') as build:
                with self.assertRaisesRegex(ValueError, 'must build its own runtime'):
                    m.build_or_restore(Path(tmp), Path(tmp), Path(tmp) / 'init.gradle', extra_tasks=['build'])
                build.assert_not_called()

    def test_relocation_preserves_suite_isolation_and_rejects_other_commit(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source, work = root / 'artifact', root / 'suite with spaces'
            dev = source / 'build/mod/moddev'
            dev.mkdir(parents=True)
            (dev / 'clientRunVmArgs.txt').write_text('-DlegacyClassPath.file=@RIVET_RUNTIME@/build/mod/moddev/clientLegacyClasspath.txt')
            (dev / 'clientLegacyClasspath.txt').write_text('@RIVET_RUNTIME@/dependencies/a.jar\n')
            (source / 'runtime.json').write_text(json.dumps(dict(schema=2, commit='abc', inputs='input-hash', system=platform.system(), machine=platform.machine())))
            with patch.object(m, 'revision', return_value='abc'), patch.object(m, 'runtime_inputs', return_value='input-hash'):
                m.restore(root, source, work)
            self.assertIn(str(work / 'build'), (work / 'build/mod/moddev/clientRunVmArgs.txt').read_text())
            self.assertTrue((work / 'build/mod/moddev/clientRunVmArgs.txt').read_text().startswith('"'))
            self.assertEqual(str(source / 'dependencies/a.jar') + '\n', (work / 'build/mod/moddev/clientLegacyClasspath.txt').read_text())
            self.assertFalse((work / 'server').exists())
            self.assertIn(m.TOKEN, (dev / 'clientLegacyClasspath.txt').read_text())
            with patch.object(m, 'revision', return_value='different'), patch.object(m, 'runtime_inputs', return_value='input-hash'):
                with self.assertRaisesRegex(ValueError, 'commit/platform'):
                    m.restore(root, source, root / 'other')

    def test_invalid_prepared_runtime_never_falls_back_to_build(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict('os.environ', RIVET_TEST_RUNTIME=tmp):
            with patch.object(m.subprocess, 'run') as build:
                with self.assertRaises(FileNotFoundError):
                    m.build_or_restore(Path(tmp), Path(tmp), Path(tmp) / 'init.gradle')
                build.assert_not_called()

    def test_runtime_keeps_host_native_and_shared_data(self):
        with patch.object(m.platform, 'system', return_value='Windows'), patch.object(m.platform, 'machine', return_value='AMD64'):
            self.assertEqual(['linux', 'macos'], m.native_resource_filter('/x/io/github/humbleui/skija', ['linux', 'windows', 'macos', 'Other.class']))
            self.assertEqual(['arm64'], m.native_resource_filter('/x/io/github/humbleui/skija/windows', ['x64', 'arm64', 'shared']))
            self.assertEqual([], m.native_resource_filter('/x/assets', ['linux', 'arm64']))

        with patch.object(m.platform, 'system', return_value='Linux'), patch.object(m.platform, 'machine', return_value='x86_64'):
            self.assertEqual(['windows', 'macos'], m.native_resource_filter('/x/io/github/humbleui/skija', ['linux', 'windows', 'macos']))
            self.assertEqual(['arm64'], m.native_resource_filter('/x/io/github/humbleui/skija/linux', ['x64', 'arm64']))
        with patch.object(m.platform, 'machine', return_value='unknown'):
            self.assertEqual([], m.native_resource_filter('/x/io/github/humbleui/skija', ['linux', 'windows', 'macos']))
