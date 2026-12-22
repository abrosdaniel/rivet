"""Run a UI scenario using the same compiled runtime as the network regressions."""
import os
import argparse
from pathlib import Path
import subprocess
import sys
from ci_runtime import restore
from map_network import command, prepare

def main(argv=None):
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--work', type=Path, default=root / '.local/ci-ui',
                        help='Isolated UI profile; use a distinct directory for concurrent runs')
    args = parser.parse_args(argv)
    for key in ('RIVET_TEST_RUNTIME', 'JAVA_HOME', 'RIVET_UI_LANGUAGE'):
        if not os.environ.get(key):
            parser.error('Missing ' + key + '; see CONTRIBUTING.md for runtime preparation')
    work = args.work.resolve()
    # Validate the frozen source identity before writing any profile configuration.
    restore(root, Path(os.environ['RIVET_TEST_RUNTIME']), work)
    prepare(root, work, 5432, 'rivet_test', 25579)
    (work / 'client/options.txt').write_text('onboardAccessibility:false\nlang:' + os.environ['RIVET_UI_LANGUAGE'] + '\n')
    env = dict(os.environ, RIVET_UI_RENDER_STRICT="true")
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java')
    try:
        result = subprocess.run(command(work, java, 'client') + ['--width', '1280', '--height', '1024'],
                                cwd=work / 'client', env=env, timeout=300)
    except subprocess.TimeoutExpired:
        print('UI scenario did not finish within 300 seconds; see the profile logs', file=sys.stderr)
        return 1
    return result.returncode


if __name__ == '__main__':
    raise SystemExit(main())
