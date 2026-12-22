import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
import urllib.error
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import adapter_fixtures


class AdapterFixturesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(); self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name); self.source = self.root / 'mods'; self.source.mkdir()
        self.data = b'pinned jar'; (self.source / 'example.jar').write_bytes(self.data)
        self.manifest = dict(schema=1, fixtures=[dict(id='example', filename='example.jar', version='1',
            sha512=hashlib.sha512(self.data).hexdigest(), size=len(self.data), license=dict(id='MIT'),
            projectUrl='https://example.org/project', sides=['server'])])

    def test_pinned_bytes_install_on_declared_side_only(self):
        adapter_fixtures.install(self.source, self.root / 'work', self.manifest)
        self.assertEqual(self.data, (self.root / 'work/server/mods/example.jar').read_bytes())
        self.assertFalse((self.root / 'work/client/mods/example.jar').exists())

    def test_modified_or_additional_jar_is_rejected(self):
        (self.source / 'example.jar').write_bytes(b'changed jar')
        with self.assertRaises(ValueError): adapter_fixtures.verify(self.source, self.manifest)
        (self.source / 'example.jar').write_bytes(self.data); (self.source / 'extra.jar').write_bytes(b'other')
        with self.assertRaises(ValueError): adapter_fixtures.verify(self.source, self.manifest)

    def test_missing_license_unsafe_filename_and_symlink_rejected(self):
        for key, value in [('filename', '../example.jar'), ('license', {}), ('sha512', 'invalid')]:
            invalid = json.loads(json.dumps(self.manifest)); invalid['fixtures'][0][key] = value
            file = self.root / 'manifest.json'; file.write_text(json.dumps(invalid))
            with self.assertRaises(ValueError): adapter_fixtures.read_manifest(file)
        (self.source / 'example.jar').unlink(); (self.root / 'elsewhere.jar').write_bytes(self.data)
        (self.source / 'example.jar').symlink_to(self.root / 'elsewhere.jar')
        with self.assertRaises(ValueError): adapter_fixtures.verify(self.source, self.manifest)

    def test_checked_in_manifest_contains_exact_reference_versions_and_licenses(self):
        manifest = adapter_fixtures.read_manifest()
        self.assertEqual(9, len(manifest['fixtures']))
        self.assertEqual('21.1.250', manifest['neoforge'])
        self.assertTrue(all(item['versionId'] and item['projectId'] and item['license']['id'] for item in manifest['fixtures']))

    def fixture_response(self, data=None):
        class Response(io.BytesIO):
            def geturl(self): return 'https://publisher.example/fixture.jar'
        return Response(self.data if data is None else data)

    def test_pinned_download_and_warm_cache_make_one_then_zero_requests(self):
        self.manifest['fixtures'][0]['url'] = 'https://publisher.example/fixture.jar'
        (self.source / 'example.jar').unlink(); requests = []
        def open_fixture(request, **kwargs):
            requests.append(request.full_url); return self.fixture_response()
        adapter_fixtures.fetch(self.source, self.manifest, opener=open_fixture)
        adapter_fixtures.fetch(self.source, self.manifest, opener=open_fixture)
        self.assertEqual(['https://publisher.example/fixture.jar'], requests)

    def test_retry_after_is_observed_and_long_cooldown_does_not_retry_early(self):
        self.manifest['fixtures'][0]['url'] = 'https://publisher.example/fixture.jar'
        (self.source / 'example.jar').unlink(); requests = []; sleeps = []
        def open_fixture(request, **kwargs):
            requests.append(request)
            if len(requests) == 1:
                raise urllib.error.HTTPError(request.full_url, 429, 'limit', {'Retry-After': '2'}, None)
            return self.fixture_response()
        adapter_fixtures.fetch(self.source, self.manifest, opener=open_fixture, sleep=sleeps.append)
        self.assertEqual(2, len(requests)); self.assertEqual([2], sleeps)
        (self.source / 'example.jar').unlink(); requests.clear(); sleeps.clear()
        def blocked(request, **kwargs):
            requests.append(request)
            raise urllib.error.HTTPError(request.full_url, 429, 'limit', {'Retry-After': '3600'}, None)
        with self.assertRaisesRegex(RuntimeError, 'rate limited'):
            adapter_fixtures.fetch(self.source, self.manifest, opener=blocked, sleep=sleeps.append)
        self.assertEqual(1, len(requests)); self.assertEqual([], sleeps)

    def test_changed_bytes_or_https_downgrade_do_not_replace_existing_file(self):
        self.manifest['fixtures'][0]['url'] = 'https://publisher.example/fixture.jar'
        (self.source / 'example.jar').write_bytes(b'previous')
        with self.assertRaisesRegex(ValueError, 'checksum'):
            adapter_fixtures.fetch(self.source, self.manifest, opener=lambda *a, **kw: self.fixture_response(b'bad'))
        self.assertEqual(b'previous', (self.source / 'example.jar').read_bytes())
        self.assertEqual([], list(self.source.glob('*.part')))
        response = self.fixture_response(); response.geturl = lambda: 'http://downgrade.example/fixture.jar'
        with self.assertRaisesRegex(ValueError, 'HTTPS'):
            adapter_fixtures.fetch(self.source, self.manifest, opener=lambda *a, **kw: response)
        self.assertEqual(b'previous', (self.source / 'example.jar').read_bytes())

    def test_unavailable_source_stops_after_three_attempts(self):
        self.manifest['fixtures'][0]['url'] = 'https://publisher.example/fixture.jar'
        (self.source / 'example.jar').unlink(); requests = []; sleeps = []
        def unavailable(request, **kwargs):
            requests.append(request); raise urllib.error.HTTPError(request.full_url, 503, 'unavailable', {}, None)
        with self.assertRaisesRegex(RuntimeError, 'unavailable'):
            adapter_fixtures.fetch(self.source, self.manifest, opener=unavailable, sleep=sleeps.append)
        self.assertEqual(3, len(requests)); self.assertEqual([1, 2], sleeps)


if __name__ == '__main__': unittest.main()
