import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location('dependency_inventory', Path(__file__).resolve().parents[1] / 'dependency_inventory.py')
inventory = importlib.util.module_from_spec(spec)
spec.loader.exec_module(inventory)


def archive(entries):
    target = io.BytesIO()
    with zipfile.ZipFile(target, 'w') as output:
        for name, body in entries.items():
            output.writestr(name, body)
    return target.getvalue()


def fixture(target, library_class='types/Example.class', license=True, version='0.2.0', body='bytecode'):
    library = archive({library_class: body})
    helper = archive({'LICENSE': 'MIT', 'META-INF/licenses/Gson-Apache.txt': 'Apache', 'rivet/Example.class': 'separate process'})
    metadata = {'jars': [dict(identifier=dict(group='io.github.humbleui', artifact='types'),
        version=dict(artifactVersion=version, range='[0.2.0]'), path='META-INF/jarjar/types-' + version + '.jar')]}
    game = {'rivet/Example.class': 'bytecode', 'rivet/helper.jar': helper,
            'META-INF/jarjar/metadata.json': json.dumps(metadata), metadata['jars'][0]['path']: library}
    if license:
        game['META-INF/licenses/Skija-Apache.txt'] = 'Apache'
    target.write_bytes(archive({'META-INF/neoforge.mods.toml': 'version="2.12.3"\n',
                                'LICENSE': 'MIT', 'rivet/game.jar': archive(game)}))
    return {('io.github.humbleui:types:' + version, 'types-' + version + '.jar'): {hashlib.sha256(library).hexdigest()}}


class DependencyInventoryTest(unittest.TestCase):
    def test_named_font_component_preserves_its_archive_path(self):
        with zipfile.ZipFile(io.BytesIO(archive({'assets/rivet/font/notosans.ttf': b'font bytes'}))) as jar:
            component = inventory.entry_component(jar, 'assets/rivet/font/notosans.ttf', kind='font', name='Noto Sans')
            self.assertEqual('assets/rivet/font/notosans.ttf', component['path'])
            self.assertEqual('Noto Sans', component['name'])

    def test_shipped_graph_preserves_runtime_range_and_process_boundary(self):
        with tempfile.TemporaryDirectory() as directory:
            bundle = Path(directory) / 'rivet.jar'
            checksums = fixture(bundle)
            proof = dict(sha256=hashlib.sha256(bundle.read_bytes()).hexdigest(), commit='reviewed')
            result = inventory.inventory(bundle, checksums, proof)
            library = next(item for item in result['components'] if item['kind'] == 'jarjar')
            self.assertEqual('[0.2.0]', library['runtimeRange'])
            self.assertEqual('0.2.0', library['version'])
            self.assertEqual('Apache-2.0', library['license'])
            self.assertEqual([], result['duplicateClasses'])
            self.assertEqual(proof, result['provenance'])
            self.assertEqual(4, len(result['components']))

    def test_changed_library_same_version_and_wrong_provenance_fail(self):
        with tempfile.TemporaryDirectory() as directory:
            bundle = Path(directory) / 'rivet.jar'
            checksums = fixture(bundle)
            fixture(bundle, body='different bytes')
            with self.assertRaisesRegex(ValueError, 'verification metadata'):
                inventory.inventory(bundle, checksums)
            with self.assertRaisesRegex(ValueError, 'tested provenance'):
                inventory.inventory(bundle, provenance=dict(sha256='0' * 64))

    def test_duplicate_game_library_classes_and_missing_license_fail(self):
        with tempfile.TemporaryDirectory() as directory:
            bundle = Path(directory) / 'rivet.jar'
            fixture(bundle, library_class='rivet/Example.class')
            with self.assertRaisesRegex(ValueError, 'Classes duplicated'):
                inventory.inventory(bundle)
            fixture(bundle, license=False)
            with self.assertRaisesRegex(ValueError, 'license missing'):
                inventory.inventory(bundle)

    def test_unsafe_archive_members_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            bundle = Path(directory) / 'rivet.jar'
            fixture(bundle, library_class='anything.class')
            # Entry validation applies before processing any nested data.
            with zipfile.ZipFile(io.BytesIO(archive({'../outside': 'invalid'}))) as unsafe:
                with self.assertRaisesRegex(ValueError, 'Unsafe archive entry'):
                    inventory.members(unsafe)
            with zipfile.ZipFile(io.BytesIO(archive({'native.dll': 'bytes'}))) as valid:
                self.assertEqual(['native.dll'], inventory.members(valid))

    def test_native_data_requires_exact_source_version_and_notice(self):
        with tempfile.TemporaryDirectory() as directory:
            bundle = Path(directory) / 'rivet.jar'
            fixture(bundle)
            with zipfile.ZipFile(bundle) as outer:
                outer_entries = {name: outer.read(name) for name in outer.namelist()}
            with zipfile.ZipFile(io.BytesIO(outer_entries['rivet/game.jar'])) as game:
                entries = {name: game.read(name) for name in game.namelist()}
            metadata = json.loads(entries['META-INF/jarjar/metadata.json'])
            metadata['jars'].append(dict(identifier=dict(group='io.github.humbleui', artifact='skija-shared'),
                version=dict(artifactVersion='0.143.18', range='[0.143.18]'), path='META-INF/jarjar/skija-shared-0.143.18.jar'))
            entries['META-INF/jarjar/metadata.json'] = json.dumps(metadata)
            entries['META-INF/jarjar/skija-shared-0.143.18.jar'] = archive({'skija/Example.class': b'code'})
            entries['io/github/humbleui/skija/windows/shared/icudtl.dat'] = b'ICU data'
            entries['META-INF/licenses/Skia-BSD.txt'] = b'BSD'
            outer_entries['rivet/game.jar'] = archive(entries)
            bundle.write_bytes(archive(outer_entries))
            with self.assertRaisesRegex(ValueError, 'Native version or notices missing'):
                inventory.inventory(bundle)
            entries['META-INF/licenses/ICU-Unicode.txt'] = b'Unicode'
            outer_entries['rivet/game.jar'] = archive(entries)
            bundle.write_bytes(archive(outer_entries))
            data = next(item for item in inventory.inventory(bundle)['components'] if item['kind'] == 'native-data')
            self.assertEqual('74.2', data['version'])
            self.assertEqual('Unicode-3.0', data['license'])
