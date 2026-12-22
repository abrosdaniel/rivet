import importlib.util
from pathlib import Path
import unittest
import sys
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

spec = importlib.util.spec_from_file_location("ci_plan", Path(__file__).resolve().parents[1] / "ci_plan.py")
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

class CiPlan(unittest.TestCase):
    def test_pr_and_branch_push_are_fast_and_cannot_publish(self):
        for event, ref in [("pull_request", "refs/pull/1/merge"), ("push", "refs/heads/fix"), ("push", "refs/tags/v1.0.0")]:
            result = m.plan(event, ref, "main", False)
            self.assertFalse(result["full"])
            self.assertFalse(result["publish"])
            self.assertEqual(["ubuntu-latest"], result["platforms"])
            self.assertEqual([18], result["postgres"])

    def test_new_default_branch_release_requires_complete_matrix(self):
        result = m.plan("push", "refs/heads/main", "main", False)
        self.assertTrue(result["full"])
        self.assertTrue(result["publish"])
        self.assertEqual(3, len(result["platforms"]))
        self.assertEqual([17, 18], result["postgres"])

    def test_published_version_needs_only_fast_checks(self):
        result = m.plan("push", "refs/heads/main", "main", True)
        self.assertFalse(result["full"])
        self.assertFalse(result["publish"])

    def test_manual_fast_check_cannot_publish(self):
        self.assertFalse(m.plan("workflow_dispatch", "refs/heads/main", "main", False, False)["publish"])

    def test_manual_full_checks_work_on_branches_without_publishing(self):
        result = m.plan("workflow_dispatch", "refs/heads/fix", "main", False)
        self.assertTrue(result["full"])
        self.assertFalse(result["publish"])

    def test_docs_do_not_start_game_or_database(self):
        result = m.plan('pull_request', 'refs/pull/1/merge', 'main', False, paths=['docs/server/index.md', 'README.md'])
        self.assertEqual([], result['checks'])
        self.assertFalse(result['native'])

    def test_fixture_changes_select_owner_and_shared_changes_select_all(self):
        result = m.plan('push', 'refs/heads/fix', 'main', False, paths=['rivet/mod/src/uiHarness/java/dev/abros/rivet/client/TradeHarness.java'])
        self.assertEqual(['java', 'trade', 'trade-durability'], result['checks'])
        for path in ['.github/workflows/ci.yml', 'rivet/tooling/ci_runtime.py', 'rivet/core/src/main/java/A.java']:
            self.assertEqual(list(m.CHECKS), m.affected([path]))

    def test_adapter_runner_change_selects_its_required_native_gate(self):
        for name in ('optional_adapters_smoke.py', 'chat_adapters_smoke.py', 'indexor_smoke.py', 'adapter_isolation_smoke.py', 'render_adapters_smoke.py', 'adapter_fixtures.py'):
            result = m.plan('pull_request', 'refs/pull/1/merge', 'main', False, paths=['rivet/tooling/' + name])
            self.assertEqual(['java', 'adapters'], result['checks'])
            self.assertTrue(result['native'])
        self.assertIn('adapters', m.CHECKS)
        self.assertEqual(['java', 'adapters'], m.affected(['rivet/mod/src/uiHarness/java/dev/abros/rivet/server/AdapterIsolationFixture.java']))

    def test_backup_changes_require_the_authenticated_restore_gate(self):
        for path in ('rivet/tooling/backup_restore_smoke.py', 'rivet/tooling/server_backup.py',
                     'rivet/tooling/historical_restore_smoke.py',
                     'rivet/tooling/fixtures/history/release.json',
                     'rivet/tooling/fixtures/history/HistoryServer.java',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/client/BackupRestoreHarness.java',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/server/BackupRestoreFixture.java',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/fixture/BackupRestoreData.java'):
            with self.subTest(path=path):
                result = m.plan('pull_request', 'refs/pull/1/merge', 'main', False, paths=[path])
                self.assertEqual(['java', 'permissions'], result['checks'])
                self.assertTrue(result['native'])

    def test_release_cannot_skip_checks_even_for_docs_only(self):
        result = m.plan('push', 'refs/heads/main', 'main', False, paths=['README.md'])
        self.assertTrue(result['publish'])
        self.assertEqual(list(m.CHECKS), result['checks'])

    def test_mixed_auth_fixtures_require_real_game_and_api_consumer(self):
        for path in ('rivet/tooling/auth_mixed_smoke.py',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/server/MixedAuthFixture.java',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/client/MixedAuthHarness.java',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/harness/MixedAuthData.java'):
            with self.subTest(path=path):
                self.assertEqual(['java', 'permissions'], m.affected([path]))

    def test_hybrid_race_fixtures_require_real_authenticated_consumer(self):
        for path in ('rivet/tooling/auth_hybrid_smoke.py',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/server/HybridAuthFixture.java',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/client/HybridAuthHarness.java',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/harness/HybridAuthData.java'):
            with self.subTest(path=path):
                self.assertEqual(['java', 'permissions'], m.affected([path]))

    def test_reports_fixtures_require_two_real_administrators(self):
        for path in ('rivet/tooling/reports_smoke.py',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/server/ReportsFixture.java',
                     'rivet/mod/src/uiHarness/java/dev/abros/rivet/client/ReportsHarness.java'):
            with self.subTest(path=path):
                self.assertEqual(['java', 'map-network'], m.affected([path]))

    def test_native_shards_are_disjoint_and_complete(self):
        import map_network
        flattened = [name for names in map_network.SUITES.values() for name in names]
        self.assertEqual(len(flattened), len(set(flattened)))
        self.assertEqual({s[0] for s in map_network.SCENARIOS}, set(flattened))

    def test_crash_runner_requires_complete_native_durability_gate(self):
        for name in ('trade_crash.py', 'trade_crash_matrix.py'):
            result = m.plan('pull_request', 'refs/pull/1/merge', 'main', False, paths=['rivet/tooling/' + name])
            self.assertEqual(['java', 'trade', 'trade-durability'], result['checks'])
            self.assertTrue(result['native'])
        self.assertIn('trade-durability', m.affected(None))
        self.assertIn('trade-durability', m.affected(['unknown']))
