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
        result = m.plan("workflow_dispatch", "refs/heads/main", "main", False, True)
        self.assertTrue(result["full"])
        self.assertTrue(result["publish"])
        self.assertEqual(3, len(result["platforms"]))
        self.assertEqual([17, 18], result["postgres"])

    def test_published_version_needs_only_fast_checks(self):
        result = m.plan("push", "refs/heads/main", "main", True)
        self.assertFalse(result["full"])
        self.assertFalse(result["publish"])

    def test_only_explicit_release_on_main_is_eligible(self):
        studio = 'rivet/mod/src/main/java/dev/abros/rivet/server/ServerStudio.java'
        result = m.plan('push', 'refs/heads/main', 'main', False, paths=[studio])
        self.assertFalse(result['full'] or result['publish'])
        self.assertEqual(['studio'], result['suites'])
        self.assertEqual(['java', 'postgres', 'ui', 'map-network'], result['checks'])
        for event, ref, tagged in [('push', 'main', False), ('pull_request', 'main', False),
                                   ('workflow_dispatch', 'fix', False), ('workflow_dispatch', 'main', True)]:
            self.assertFalse(m.plan(event, 'refs/heads/' + ref, 'main', tagged, True)['publish'])
        all_suites = ['data', 'appearance', 'terrain', 'studio']
        self.assertEqual(all_suites, m.plan('workflow_dispatch', 'refs/heads/main', 'main', False, paths=[studio])['suites'])
        self.assertEqual(all_suites, m.map_suites([studio, 'unknown']))
        self.assertEqual(all_suites, m.map_suites([studio, studio.replace('ServerStudio', 'MapTile')]))

    def test_manual_verification_cannot_publish_by_default(self):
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
        result = m.plan('workflow_dispatch', 'refs/heads/main', 'main', False, True, paths=['README.md'])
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

    def test_feature_push_unions_owners_and_keeps_recovery_for_trade(self):
        src = 'rivet/mod/src/main/java/dev/abros/rivet/'
        studio = src + 'client/StudioCamera.java'
        self.assertEqual(['java', 'ui', 'map-network'], m.affected([studio]))
        self.assertEqual(['java', 'postgres', 'ui', 'map-network', 'trade', 'trade-durability'],
                         m.affected([studio, src + 'server/TradeItems.java']))
        self.assertEqual(list(m.CHECKS), m.affected([studio, 'rivet/core/build.gradle']))

    def test_version_branch_always_runs_every_platform_without_publishing(self):
        for runner in ('macos-26-intel', 'macos-15-intel', 'macos-latest'):
            plan = m.plan('push', 'refs/heads/verify/rivet-2.14.0', 'main', False,
                          paths=['README.md'], macos=runner)
            self.assertTrue(plan['full'])
            self.assertFalse(plan['publish'])
            self.assertEqual(list(m.CHECKS), plan['checks'])
            self.assertEqual(['ubuntu-latest', 'windows-latest', runner], plan['platforms'])
            self.assertEqual([17, 18], plan['postgres'])

    def test_reuse_requires_exact_successful_push_and_both_live_artifacts(self):
        sha = 'a' * 40
        run = dict(id=19, head_sha=sha, head_branch='verify/rivet-2.14.0', event='push',
                   conclusion='success', path='.github/workflows/ci.yml', head_repository={'full_name': 'a/b'})
        files = [dict(name=name, expired=False) for name in ('release-intent', 'rivet-ubuntu-latest')]

        def lookup(**changes):
            def get(endpoint):
                if endpoint.startswith('actions/workflows/ci.yml/runs?'):
                    return {'workflow_runs': [dict(run, **changes)]}
                self.assertEqual('actions/runs/19/artifacts?per_page=100', endpoint)
                return {'artifacts': files}
            return m.verified_run('a/b', sha, '2.14.0', get)

        self.assertEqual(19, lookup())
        self.assertEqual(19, lookup(event='workflow_dispatch', head_branch='main'))
        self.assertIsNone(lookup(event='push', head_branch='main'))
        for key, value in dict(head_sha='b' * 40, event='pull_request', path='other.yml',
                               head_branch='verify/rivet-2.13.0', conclusion='cancelled',
                               head_repository={'full_name': 'fork/b'}).items():
            self.assertIsNone(lookup(**{key: value}))
        files[1]['expired'] = True
        self.assertIsNone(lookup())
        files.pop()
        self.assertIsNone(lookup())
