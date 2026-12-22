from pathlib import Path
import sys
import unittest
import tempfile
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from adapter_fixtures import read_manifest
import render_adapters_smoke


class RenderAdapterMatrixTest(unittest.TestCase):
    def test_capture_switch_is_respected_for_all_cases_and_inherited_paths(self):
        keys = ('RIVET_UPSTREAM_RENDER_CAPTURES', 'RIVET_RENDER_CAPTURES', 'RIVET_RENDER_ADAPTER_SCREENSHOTS')
        for enabled in (None, 'false', 'true'):
            env = {key: '/inherited/path' for key in keys}
            if enabled is not None:
                env['RIVET_UI_SCREENSHOTS'] = enabled
            for case in render_adapters_smoke.CASES:
                actual = render_adapters_smoke.capture_environment(env, Path('/fixture'), case)
                expected = ({keys[0]} if case == 'upstream' else set(keys[1:])) if enabled == 'true' else set()
                self.assertEqual(expected, set(actual) & set(keys))
                for key in expected:
                    self.assertEqual(str(Path('/fixture/captures') / case), actual[key])
            self.assertEqual('/inherited/path', env[keys[0]])

    def test_one_mod_off_cases_retain_other_renderers_and_never_install_server_holograms_on_client(self):
        manifest = read_manifest(Path(render_adapters_smoke.__file__).with_name('fixtures') / 'render_adapters.json')
        expected = {'upstream': {'emotecraft', '3dskinlayers'}, 'normal': {'emotecraft', '3dskinlayers', 'freecam'},
                    'hd': {'emotecraft', '3dskinlayers', 'freecam'},
                    'no-emote': {'3dskinlayers', 'freecam'}, 'no-3d': {'emotecraft', 'freecam'},
                    'utilities': {'emotecraft', '3dskinlayers', 'freecam'}}
        for case, ids in expected.items():
            self.assertEqual(ids, {item['id'] for item in render_adapters_smoke.client_fixtures(manifest, case)})
        self.assertEqual(['server'], next(item for item in manifest['fixtures'] if item['id'] == 'elite-holograms')['sides'])

    def test_upstream_control_contains_no_rivet_dependent_subscribers(self):
        prefix = 'dev/abros/rivet/compattests/'
        allowed = ['META-INF/neoforge.mods.toml', prefix + 'CompatibilityHarnessMod.class',
                   prefix + 'UpstreamRenderHarness.class', prefix + 'UpstreamRenderHarness$Vertices.class']
        with tempfile.TemporaryDirectory() as folder:
            source = Path(folder) / 'all.jar'; target = Path(folder) / 'control.jar'
            with zipfile.ZipFile(source, 'w') as archive:
                for name in allowed + [prefix + 'OptionalAdaptersHarness.class', 'dev/abros/rivet/Rivet.class']:
                    archive.writestr(name, name)
            render_adapters_smoke.control_jar(source, target)
            with zipfile.ZipFile(target) as archive:
                self.assertEqual(set(allowed), set(archive.namelist()))
            with zipfile.ZipFile(source, 'w') as archive:
                archive.writestr(allowed[0], 'metadata')
            with self.assertRaisesRegex(ValueError, 'Missing standalone'):
                render_adapters_smoke.control_jar(source, target)


if __name__ == '__main__':
    unittest.main()
