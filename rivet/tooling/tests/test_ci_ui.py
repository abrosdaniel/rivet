import contextlib
import io
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ci_ui


class UiRunner(unittest.TestCase):
    def test_missing_or_stale_runtime_never_prepares_or_launches_a_profile(self):
        with patch.dict(os.environ, {}, clear=True), patch.object(ci_ui, 'prepare') as prepare, \
                patch.object(ci_ui, 'restore') as restore, patch.object(ci_ui.subprocess, 'run') as run:
            with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                ci_ui.main([])
            prepare.assert_not_called(); restore.assert_not_called(); run.assert_not_called()
            os.environ.update(RIVET_TEST_RUNTIME='/missing', JAVA_HOME='/jdk', RIVET_UI_LANGUAGE='ru_ru')
            restore.side_effect = ValueError('Source mismatch')
            with self.assertRaisesRegex(ValueError, 'Source mismatch'):
                ci_ui.main([])
            prepare.assert_not_called(); run.assert_not_called()

    def test_distinct_profiles_keep_their_cwd_classpaths_and_exit_failures(self):
        with tempfile.TemporaryDirectory() as folder:
            env = dict(RIVET_TEST_RUNTIME=str(Path(folder) / 'runtime'), JAVA_HOME='/jdk', RIVET_UI_LANGUAGE='ru_ru')
            with patch.dict(os.environ, env, clear=True), patch.object(ci_ui, 'restore') as restore, \
                    patch.object(ci_ui, 'command', return_value=['java']), patch.object(ci_ui.subprocess, 'run') as run:
                run.return_value.returncode = 19
                for name in ('first', 'second'):
                    work = (Path(folder) / name).resolve()
                    self.assertEqual(19, ci_ui.main(['--work', str(work)]))
                    restore.assert_called_with(Path(ci_ui.__file__).resolve().parents[2], Path(env['RIVET_TEST_RUNTIME']), work)
                    kwargs = run.call_args.kwargs
                    self.assertEqual(work / 'client', kwargs['cwd'])
                    self.assertIn(str(work / 'build/mod/classes/java/main'), kwargs['env']['MOD_CLASSES'])
                    self.assertEqual('true', kwargs['env']['RIVET_UI_RENDER_STRICT'])
                    self.assertIn('lang:ru_ru', (work / 'client/options.txt').read_text())
                    self.assertEqual(['--width', '1280', '--height', '1024'], run.call_args.args[0][-4:])


if __name__ == '__main__':
    unittest.main()
