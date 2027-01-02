"""Release scheduling must not bypass a platform or a UI scenario."""
from pathlib import Path
import json
import os
import re
import subprocess
import sys
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[3]


class Workflow(unittest.TestCase):
    def test_release_does_not_cancel_push_and_cancelled_runs_skip_aggregates(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        group = re.search(r'^  group: (.+)$', text, re.M).group(1)
        self.assertIn('${{ github.event_name }}', group)
        self.assertIn('${{ github.ref }}', group)
        for job in ('java', 'verified'):
            section = text.split(f'\n  {job}:\n', 1)[1].split('    runs-on:', 1)[0]
            self.assertIn('if: ${{ !cancelled()', section)
            self.assertNotIn('always()', section)

    def test_active_run_rejects_missing_or_unsuccessful_required_checks(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        gate = textwrap.dedent(text.split("<<'PYVERIFY'\n", 1)[1].split('\n          PYVERIFY', 1)[0])
        jobs = {'plan': {'result': 'success', 'outputs': {'checks': '["java"]'}},
                'contracts': {'result': 'success'}, 'java': {'result': 'success'},
                'ui': {'result': 'skipped'}}
        for result in ('success', 'failure', 'cancelled', 'skipped', None):
            with self.subTest(result=result):
                if result is None:
                    del jobs['java']
                else:
                    jobs['java']['result'] = result
                check = subprocess.run([sys.executable, '-c', gate], capture_output=True, text=True,
                                       env={**os.environ, 'RESULTS': json.dumps(jobs)})
                self.assertEqual(result == 'success', check.returncode == 0, check.stderr)
                if result != 'success':
                    self.assertIn('Required checks did not pass: java', check.stderr)

    def test_historical_upgrade_uses_pinned_release_bounded_download_and_safe_artifacts(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        job = text.split('  permissions:\n', 1)[1].split('  trade:\n', 1)[0]
        steps = [step for step in job.split('      - ') if 'historical_restore_smoke.py' in step]
        self.assertEqual(1, len(steps))
        step = steps[0]
        pin = json.loads((ROOT / 'rivet/tooling/fixtures/history/release.json').read_text())
        name = pin['asset'].rsplit('/', 1)[1]
        self.assertEqual('rivet-2.12.3-mc1.21.1-neoforge.jar', name)
        self.assertRegex(pin['sha256'], r'^[0-9a-f]{64}$')
        self.assertIn('--output historical-release/' + name + ' ' + pin['asset'], step)
        for option in ("--proto '=https'", "--proto-redir '=https'", '--max-time 60', '--retry 2', '--retry-max-time 180'):
            self.assertIn(option, step)
        for unsafe in ('--insecure', '--retry-all-errors', '--retry-delay'):
            self.assertNotIn(unsafe, step)
        self.assertIn('timeout-minutes: 8', step)
        self.assertIn('test "${#bundles[@]}" -eq 1', step)
        self.assertIn('--runtime native-runtime', step)
        self.assertIn('--container "$DATABASE_CONTAINER"', step)
        self.assertLess(job.index('backup_restore_smoke.py'), job.index('historical_restore_smoke.py'))
        uploads = [part for part in job.split('      - ') if 'name: historical-restore-rehearsal' in part]
        self.assertEqual(1, len(uploads))
        self.assertIn('if: always()', uploads[0])
        paths = {line.strip() for line in uploads[0].split('path: |\n', 1)[1].splitlines() if line.strip()}
        names = {'historical-restore-report.json', 'fixture-compile.log', 'schema-downgrade.log', 'server-downgrade.log'}
        names.update(side + '-' + phase + '.log' for side in ('server', 'client') for phase in
                     ('historical-seed', 'candidate-upgrade', 'candidate-restart', 'baseline-rollback'))
        self.assertEqual({'historical-restore/' + name for name in names}, paths)

    def test_backup_restore_uses_pg18_tools_and_uploads_only_safe_diagnostics(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        job = text.split('  permissions:\n', 1)[1].split('  trade:\n', 1)[0]
        self.assertIn('image: postgres:18', job)
        self.assertIn('DATABASE_CONTAINER: ${{ job.services.database.id }}', job)
        self.assertIn('backup_restore_smoke.py backup-restore --database-port 5432 --container "$DATABASE_CONTAINER"', job)
        self.assertLess(job.index('role_network.py'), job.index('backup_restore_smoke.py'))
        artifacts = [step for step in job.split('      - ') if 'name: backup-restore-rehearsal' in step]
        self.assertEqual(1, len(artifacts))
        self.assertIn('if: always()', artifacts[0])
        paths = artifacts[0].split('path: |\n', 1)[1].splitlines()
        self.assertEqual({'backup-restore/' + name for name in (
            'backup-restore-report.json', 'server-seed.log', 'client-seed.log',
            'server-verify.log', 'client-verify.log', 'server-missing-factor.log',
            'server-wrong-factor.log', 'server-missing-identity.log')}, {line.strip() for line in paths if line.strip()})

    def test_each_java_build_verifies_the_shipped_dependency_inventory(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        for name, following in (('java-linux', 'java-platforms'), ('java-platforms', 'java')):
            job = text.split('  ' + name + ':\n', 1)[1].split('  ' + following + ':\n', 1)[0]
            self.assertIn('run: python3 rivet/tooling/dependency_inventory.py rivet/mod/build/libs/rivet-*-mc1.21.1-neoforge.jar --output dependency-inventory.json --provenance build-provenance.json', job)
            self.assertIn('            dependency-inventory.json', job)
            self.assertIn('            build-provenance.json', job)
            self.assertLess(job.index('build_provenance.py begin'), job.index('- name: Build'))
            self.assertLess(job.index('- name: Build'), job.index('build_provenance.py finish'))
            self.assertLess(job.index('build_provenance.py finish'), job.index('dependency_inventory.py'))
            self.assertLess(job.index('dependency_inventory.py'), job.index('actions/upload-artifact'))

    def test_explicit_release_and_independent_identity_checks(self):
        ci = (ROOT / '.github/workflows/ci.yml').read_text()
        release = (ROOT / '.github/workflows/release.yml').read_text()
        self.assertIn("github.event.workflow_run.event == 'workflow_dispatch'", release)
        self.assertNotIn("github.event.workflow_run.event == 'push'", release)
        self.assertIn('commits/main', release)
        self.assertIn("github.event_name == 'workflow_dispatch' && inputs.publish", ci)
        job = ci.split('  permissions:\n', 1)[1].split('  trade:\n', 1)[0]
        self.assertIn('suite: [identity, recovery]', job)
        for group, scripts in [('identity', ('auth_hybrid_smoke', 'auth_mixed_smoke')),
                               ('recovery', ('role_network', 'backup_restore_smoke', 'historical_restore_smoke'))]:
            for script in scripts:
                step, = [step for step in job.split('      - ') if script + '.py' in step]
                self.assertIn(f"if: matrix.suite == '{group}'", step)

    def test_release_requires_exact_artifact_provenance_from_the_verified_run(self):
        text = (ROOT / '.github/workflows/release.yml').read_text()
        self.assertIn('RUN_ID: ${{ github.event.workflow_run.id }}', text)
        self.assertIn('RUN_ID: ${{ steps.gate.outputs.source }}', text)
        self.assertIn('RIVET_TEST_RUN: ${{ steps.gate.outputs.source }}', text)
        self.assertIn("intent['commit'] != os.environ['COMMIT']", text)
        self.assertIn('--publish --signed-updates --require-provenance', text)

    def test_studio_sequence_requires_two_clients_and_restart(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        job = text.split('  map-network:\n', 1)[1].split('  builder:\n', 1)[0]
        self.assertIn('suite: ${{ fromJSON(needs.plan.outputs.suites) }}', job)
        run = next(step for step in job.split('      - ') if 'studio_network.py' in step)
        self.assertIn("if: matrix.suite == 'studio'", run)
        self.assertIn('createdb -U rivet_test rivet_studio_ci', run)
        self.assertIn('--sequence-only --database rivet_studio_ci', run)
        self.assertNotIn('continue-on-error', run)
        self.assertIn('--facing-only --database rivet_studio_facing', job)
        self.assertIn('studio-facing/*.log', job)
        self.assertIn('studio-live/*.log', job)
        self.assertIn('studio-live/*/failure-captures/*.png', job)
        runner = (ROOT / 'rivet/tooling/studio_network.py').read_text()
        self.assertIn('("sequence", "reopen", "library", "layers")', runner)

    def test_real_shutdown_timeout_probe_is_required_in_data_shard(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        native = text.split('  map-network:\n', 1)[1].split('  builder:\n', 1)[0]
        self.assertIn("if: matrix.suite == 'data'", native)
        self.assertIn('run: python3 rivet/tooling/shutdown_network.py shutdown-network', native)
        self.assertIn('shutdown-network/shutdown.log', native)
        self.assertIn('createdb -U rivet_test rivet_shutdown_modules', native)
        self.assertIn('shutdown-modules --scope modules --database rivet_shutdown_modules', native)
        self.assertIn('shutdown-modules/shutdown.log', native)
        self.assertIn('shutdown-modules/scenario-metrics.json', native)
        self.assertIn('createdb -U rivet_test rivet_shutdown_storage', native)
        self.assertIn('shutdown-storage --scope storage --database rivet_shutdown_storage', native)
        self.assertIn('shutdown-storage/shutdown.log', native)
        self.assertIn('shutdown-storage/scenario-metrics.json', native)

    def test_report_privacy_is_required_and_keeps_only_safe_diagnostics(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        native = text.split('  map-network:\n', 1)[1].split('  builder:\n', 1)[0]
        steps = native.split('      - ')
        run = next(step for step in steps if 'reports_smoke.py' in step)
        self.assertIn("if: matrix.suite == 'data'", run)
        self.assertIn('createdb -U rivet_test rivet_reports_live', run)
        self.assertIn('--database rivet_reports_live', run)
        self.assertNotIn('continue-on-error', run)
        upload = next(step for step in steps if 'name: reports-live-regression' in step)
        self.assertIn("if: always() && matrix.suite == 'data'", upload)
        self.assertEqual({'reports-live/' + name for name in ('reports-report.json', 'prepare.log',
                         'server.log', 'client.log', 'mutator.log')},
                         {line.strip() for line in upload.split('path: |\n', 1)[1].splitlines() if line.strip()})

    def test_trade_matrix_runs_complete_chains_and_keeps_failure_evidence(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        trade = text.split('  trade:\n', 1)[1].split('  api-proxy:\n', 1)[0]
        self.assertIn('suite: [recovery, inventory, moderation, appearance]', trade)
        self.assertIn('fail-fast: false', trade)
        self.assertIn('--prepare --suite "$TRADE_SUITE"', trade)
        self.assertIn('trade-${{ matrix.suite }}-regression-logs', trade)
        self.assertIn('if: always()', trade)
        self.assertIn('trade-network/scenario-metrics.json', trade)
        self.assertIn('trade-network/client/failure-captures/*.png', trade)

    def test_real_adapter_matrix_is_pinned_and_required(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        adapters = text.split('  adapters:\n', 1)[1].split('  permissions:\n', 1)[0]
        self.assertIn('suite: [optional, chat, indexor, render]', adapters)
        self.assertIn('fail-fast: false', adapters)
        self.assertIn('adapter_fixtures.py --manifest', adapters)
        self.assertIn('chat) manifest=brewin', adapters)
        self.assertIn('render) manifest=render_adapters', adapters)
        for runner in ('optional_adapters_smoke.py', 'chat_adapters_smoke.py', 'indexor_smoke.py', 'render_adapters_smoke.py'):
            self.assertIn(runner, adapters)
        self.assertIn('--database rivet_adapters --database-port 5432', adapters)
        self.assertIn('compatibility-report.json', adapters)
        self.assertIn('if: always()', adapters)
        self.assertIn('if: failure()', adapters)
        self.assertIn('gh run download "$RUN_ID" --name native-runtime', adapters)
        self.assertNotIn('./gradlew', adapters)
        isolation = [step for step in adapters.split('      - ') if 'adapter_isolation_smoke.py' in step]
        self.assertEqual(1, len(isolation))
        self.assertIn("if: matrix.suite == 'indexor'", isolation[0])
        self.assertIn('createdb -h 127.0.0.1 -p 5432 -U rivet_test rivet_adapter_isolation', isolation[0])
        self.assertIn('--database rivet_adapter_isolation', isolation[0])
        self.assertNotIn('continue-on-error', isolation[0])
        self.assertIn('adapter-isolation/isolation-report.json', adapters)
        self.assertIn('adapter-isolation/*.log', adapters)

    def test_native_build_gate_is_not_skipped_when_gradle_setup_is_combined(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        linux = text.split('  java-linux:\n', 1)[1].split('  java-platforms:\n', 1)[0]
        self.assertIn('ci_runtime.py prepare native-build native-runtime --verify', linux)
        self.assertIn("if: needs.plan.outputs.native != 'true'", linux)
        self.assertIn('run: ./gradlew build --no-daemon', linux)

    def test_platform_builds_serialize_gradle_projects_and_keep_diagnostics(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        platforms = text.split('  java-platforms:\n', 1)[1].split('  java:\n', 1)[0]
        self.assertIn('run: ./gradlew build --no-daemon --no-parallel --stacktrace', platforms)
        self.assertNotIn('continue-on-error', platforms)

    def test_every_ui_marker_is_verified_once_per_language(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        ui = text.split('  ui:\n', 1)[1].split('  modules:\n', 1)[0]
        self.assertIn('language: [ru_ru, en_us]', ui)
        self.assertIn('suite: [components, interaction, layout]', ui)
        markers = re.findall(r'verify_ui_snapshots.py[^\n]* (RIVET_\w+)', ui)
        self.assertCountEqual(markers, ['RIVET_RELEASE_CORRECTIONS_OK', 'RIVET_APPROVED_UI_OK',
            'RIVET_NESTED_UI_OK', 'RIVET_HUD_UI_OK', 'RIVET_NATIVE_OK', 'RIVET_ADAPTIVE_UI_OK',
            'RIVET_REORDER_UI_OK', 'RIVET_TAB_LAYOUT_OK', 'RIVET_AUDIT_FIXES_UI_OK'])
        # Each launch and its verifier must belong to the same shard.
        for name in ('pack', 'approved', 'nested', 'hud', 'tasks', 'adaptive', 'reorder', 'tab', 'settings'):
            steps = [step for step in ui.split('      - ') if 'visual-' + name + '.log' in step and 'upload-artifact' not in step]
            shards = [re.search(r"if: matrix.suite == '([^']+)'", step).group(1) for step in steps]
            self.assertEqual(1, len(set(shards)), name)

    def test_release_gate_still_requires_all_java_platforms(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        gate = text.split('  java:\n', 1)[1].split('  postgres:\n', 1)[0]
        self.assertIn('needs: [plan, java-linux, java-platforms]', gate)
        self.assertIn('test "$LINUX" = success', gate)
        self.assertIn('test "$PLATFORMS" = success', gate)
        self.assertIn('os: ${{ fromJSON(needs.plan.outputs.platforms) }}', text)
        self.assertIn('          - os: ubuntu-latest', text)
        self.assertIn('    runs-on: ${{ matrix.os }}', text)
        for name in ('ui', 'modules', 'map-network', 'builder', 'envelope', 'adapters', 'permissions', 'trade', 'trade-durability'):
            self.assertIn('  ' + name + ':\n    needs: [plan, java-linux]', text)
        self.assertIn('needs: [plan, java, contracts, postgres, ui, modules, map-network, builder, envelope, adapters, permissions, trade, trade-durability, api-proxy]', text)

    def test_every_linux_gui_job_installs_egl(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        installs = [line for line in text.splitlines() if 'apt-get install' in line and 'xvfb' in line]
        self.assertEqual(8, len(installs))
        self.assertTrue(all('libegl1' in line.split() for line in installs))

    def test_ui_harness_completion_matches_verifier_format(self):
        workflow = (ROOT / '.github/workflows/ci.yml').read_text()
        markers = re.findall(r'verify_ui_snapshots.py[^\n]* (RIVET_\w+)', workflow)
        sources = '\n'.join(p.read_text() for p in (ROOT / 'rivet/mod/src/uiHarness').rglob('*.java'))
        for marker in markers:
            with self.subTest(marker=marker):
                reports = re.findall(r'"' + marker + r'([^"\n]*)"', sources)
                self.assertEqual(1, len(reports))
                self.assertTrue(reports[0].startswith(': frames='), reports[0])

    def test_native_trade_durability_is_required_and_reuses_runtime(self):
        text = (ROOT / '.github/workflows/ci.yml').read_text()
        job = text.split('  trade-durability:\n', 1)[1].split('  api-proxy:\n', 1)[0]
        self.assertIn('shard: [0, 1, 2, 3]', job)
        self.assertIn('fail-fast: false', job)
        self.assertIn("if: contains(fromJSON(needs.plan.outputs.checks), 'trade-durability')", job)
        self.assertIn('gh run download "$RUN_ID" --name native-runtime', job)
        self.assertIn('--list-databases', job)
        self.assertIn('trade_crash_matrix.py trade-crash --shard "$DURABILITY_SHARD"', job)
        self.assertNotIn('./gradlew', job)
        self.assertNotIn('continue-on-error', job)
        for artifact in ('matrix-metrics.json', 'kill-proof.json', 'crash-fixture.json'):
            self.assertIn(artifact, job)
        trade = text.split('  trade:\n', 1)[1].split('  trade-durability:\n', 1)[0]
        self.assertIn("if: matrix.suite == 'recovery'", trade)
        self.assertIn('trade_storage_smoke.py trade-storage --database rivet_trade_storage_ci', trade)
        self.assertIn('trade-storage/trade-storage-report.json', trade)
