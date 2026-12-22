"""Inventory the bytes actually shipped inside a universal Rivet bundle."""
import argparse
from contextlib import contextmanager
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import tempfile
import xml.etree.ElementTree as ET
import zipfile

LIBRARY_LICENSES = {
    'com.zaxxer:HikariCP': ('Apache-2.0', ['META-INF/licenses/Skija-Apache.txt']),
    'io.github.humbleui:skija-shared': ('Apache-2.0', ['META-INF/licenses/Skija-Apache.txt']),
    'io.github.humbleui:types': ('Apache-2.0', ['META-INF/licenses/Skija-Apache.txt']),
    'org.apache.httpcomponents.client5:httpclient5': ('Apache-2.0', ['META-INF/LICENSE']),
    'org.apache.httpcomponents.core5:httpcore5': ('Apache-2.0', ['META-INF/LICENSE']),
    'org.apache.httpcomponents.core5:httpcore5-h2': ('Apache-2.0', ['META-INF/LICENSE']),
    'org.bouncycastle:bcprov-jdk18on': ('MIT', ['META-INF/LICENSE.md']),
    'org.bouncycastle:bcutil-jdk18on': ('MIT', ['META-INF/LICENSE.md']),
    'org.bouncycastle:bcpkix-jdk18on': ('MIT', ['META-INF/LICENSE.md']),
    'org.java-websocket:Java-WebSocket': ('MIT', ['META-INF/licenses/Java-WebSocket.txt']),
    'org.postgresql:postgresql': ('BSD-2-Clause', ['META-INF/LICENSE']),
}

# Skija's release changelog pins Skia; Skia DEPS pins ICU. Review on dependency upgrades.
NATIVE_SOURCES = {'0.143.18': dict(skia='m143-da51f0d60e-5', icu='74.2',
    icuCommit='364118a1d9da24bb5b770ac3d762ac144d6da5a4',
    source='https://github.com/google/skia/blob/da51f0d60e/DEPS')}


def digest(stream):
    return hashlib.file_digest(stream, 'sha256').hexdigest()


def members(archive):
    entries = archive.infolist()
    names = [entry.filename for entry in entries]
    if len(entries) > 200_000 or len(names) != len(set(names)):
        raise ValueError('Duplicate entries or excessive archive size')
    for entry in entries:
        path = PurePosixPath(entry.filename)
        if path.is_absolute() or '..' in path.parts or '\\' in entry.filename or entry.file_size > 256 * 1024 * 1024:
            raise ValueError('Unsafe archive entry: ' + entry.filename)
    return names


@contextmanager
def nested(archive, name):
    entry = archive.getinfo(name)
    if entry.file_size > 256 * 1024 * 1024:
        raise ValueError('Nested archive too large')
    with tempfile.TemporaryFile() as target:
        with archive.open(entry) as source:
            shutil.copyfileobj(source, target, 128 * 1024)
        target.seek(0)
        with zipfile.ZipFile(target) as child:
            members(child)
            yield child


def entry_component(archive, entry_path, **values):
    entry = archive.getinfo(entry_path)
    with archive.open(entry) as stream:
        checksum = digest(stream)
    return dict(path=entry_path, bytes=entry.file_size, compressedBytes=entry.compress_size,
                sha256=checksum, **values)


def verification(path):
    namespace = {'v': 'https://schema.gradle.org/dependency-verification'}
    result = {}
    tree = ET.parse(path)
    for component in tree.findall('v:components/v:component', namespace):
        coordinate = ':'.join(component.attrib[key] for key in ('group', 'name', 'version'))
        for artifact in component.findall('v:artifact', namespace):
            result[(coordinate, artifact.attrib['name'])] = {
                child.attrib['value'] for child in artifact.findall('v:sha256', namespace)}
    return result


def maven_metadata(archive):
    result = []
    for name in archive.namelist():
        if name.startswith('META-INF/maven/') and name.endswith('/pom.properties'):
            properties = {key: value.strip() for key, value in
                          re.findall(r'^([A-Za-z]+)=(.*)$', archive.read(name).decode('utf-8'), re.M)}
            result.append(dict(path=name, **properties))
    return sorted(result, key=lambda item: item['path'])


def inventory(bundle, checksums=None, provenance=None):
    bundle = Path(bundle)
    with bundle.open('rb') as stream:
        checksum = digest(stream)
    if provenance is not None and provenance.get('sha256') != checksum:
        raise ValueError('Bundle does not match the tested provenance')
    result = dict(schema=1, bundle=dict(name=bundle.name, bytes=bundle.stat().st_size, sha256=checksum),
                  components=[], duplicateClasses=[], provenance=provenance,
                  limitations=['Native distribution versions are recorded; their internal static libraries are not a complete upstream SBOM.',
                               'License identifiers describe upstream declarations and link to notices actually shipped.',
                               'A checksum baseline establishes byte integrity, not independent publisher provenance.'])
    with zipfile.ZipFile(bundle) as outer:
        members(outer)
        metadata = outer.read('META-INF/neoforge.mods.toml').decode('utf-8')
        match = re.search(r'^version\s*=\s*"([^"]+)"', metadata, re.M)
        if not match:
            raise ValueError('Bundle version metadata missing')
        version = match[1]
        if 'LICENSE' not in outer.namelist():
            raise ValueError('Rivet license missing')
        result['bundle']['version'] = version
        result['components'].append(dict(kind='bootstrap', path='.', version=version,
                                         sha256=checksum, license='MIT', licensePaths=['LICENSE']))
        result['components'].append(entry_component(outer, 'rivet/game.jar', kind='game', version=version, license='MIT', licensePaths=['outer:LICENSE']))
        with nested(outer, 'rivet/game.jar') as game:
            names = members(game)
            classes = {}
            def inspect_classes(archive, owner):
                for name in archive.namelist():
                    if name.endswith('.class') and not name.endswith('module-info.class') and not name.startswith('META-INF/versions/'):
                        previous = classes.setdefault(name, owner)
                        if previous != owner:
                            result['duplicateClasses'].append(dict(name=name, owners=[previous, owner]))
            inspect_classes(game, 'game')
            if any('Harness' in name or 'UiKitPreview' in name for name in names if name.endswith('.class')):
                raise ValueError('Test harness in production bundle')
            jar_metadata = json.loads(game.read('META-INF/jarjar/metadata.json'))
            recorded = set()
            skia_version = None
            for library in jar_metadata['jars']:
                identity, versions, path = library['identifier'], library['version'], library['path']
                coordinate = identity['group'] + ':' + identity['artifact']
                if coordinate in recorded or path not in names or coordinate not in LIBRARY_LICENSES:
                    raise ValueError('Unreviewed, duplicate or missing embedded dependency: ' + coordinate)
                recorded.add(coordinate)
                license_id, references = LIBRARY_LICENSES[coordinate]
                item = entry_component(game, path, kind='jarjar', coordinate=coordinate,
                                       version=versions['artifactVersion'], runtimeRange=versions['range'],
                                       license=license_id, licensePaths=[])
                if checksums is not None:
                    accepted = checksums.get((coordinate + ':' + item['version'], PurePosixPath(path).name), set())
                    if item['sha256'] not in accepted:
                        raise ValueError('Embedded dependency differs from reviewed verification metadata: ' + coordinate)
                with nested(game, path) as archive:
                    inspect_classes(archive, coordinate)
                    child_names = archive.namelist()
                    for reference in references:
                        if reference in child_names:
                            item['licensePaths'].append(path + '!/' + reference)
                        elif reference in names:
                            item['licensePaths'].append(reference)
                        else:
                            raise ValueError('Embedded dependency license missing: ' + coordinate)
                    item['additionalNoticePaths'] = sorted(name for name in child_names if not name.endswith('/')
                        and (name.upper().endswith(('LICENSE', 'LICENSE.TXT', 'LICENSE.MD', 'NOTICE', 'NOTICE.TXT'))))
                    # Drivers may shade libraries instead of nesting a second JAR. Preserve their own Maven metadata.
                    item['embeddedMavenMetadata'] = maven_metadata(archive)
                result['components'].append(item)
                if coordinate == 'io.github.humbleui:skija-shared':
                    skia_version = item['version']
            with nested(game, 'rivet/helper.jar') as helper:
                helper_names = helper.namelist()
                if 'LICENSE' not in helper_names or 'META-INF/licenses/Gson-Apache.txt' not in helper_names:
                    raise ValueError('Helper Gson license missing')
                helper_metadata = maven_metadata(helper)
            result['components'].append(entry_component(game, 'rivet/helper.jar', kind='helper', version=version,
                license='MIT AND Apache-2.0', licensePaths=['rivet/helper.jar!/LICENSE', 'rivet/helper.jar!/META-INF/licenses/Gson-Apache.txt'],
                embeddedMavenMetadata=helper_metadata, process='separate updater JVM'))
            for name in names:
                if name.startswith('io/github/humbleui/skija/') and name.endswith(('.dll', '.so', '.dylib', '.dat')):
                    references = ['META-INF/licenses/Skija-Apache.txt', 'META-INF/licenses/Skia-BSD.txt', 'META-INF/licenses/ICU-Unicode.txt']
                    if skia_version not in NATIVE_SOURCES or not all(path in names for path in references):
                        raise ValueError('Native version or notices missing')
                    data = name.endswith('.dat')
                    result['components'].append(entry_component(game, name, kind='native-data' if data else 'native',
                        version=NATIVE_SOURCES[skia_version]['icu'] if data else skia_version,
                        license='Unicode-3.0' if data else 'Apache-2.0 AND BSD-3-Clause AND Unicode-3.0', licensePaths=references,
                        distribution='Skija ' + skia_version,
                        upstreamSourceVersions=NATIVE_SOURCES[skia_version],
                        noticeScope='ICU data notice' if data else 'Skija/Skia and known ICU distribution notices; not a complete static-link SBOM'))
                elif name.startswith('assets/rivet/font/') and name.endswith('.ttf'):
                    if name != 'assets/rivet/font/notosans.ttf' or 'META-INF/licenses/NotoSans-OFL.txt' not in names:
                        raise ValueError('Font license policy missing')
                    result['components'].append(entry_component(game, name, kind='font', name='Noto Sans',
                        license='OFL-1.1', licensePaths=['META-INF/licenses/NotoSans-OFL.txt']))
            result['components'].sort(key=lambda component: component['path'])
    if result['duplicateClasses']:
        raise ValueError('Classes duplicated between game and embedded libraries: ' + result['duplicateClasses'][0]['name'])
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('bundle', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--verification', type=Path, default=Path(__file__).resolve().parents[2] / 'gradle/verification-metadata.xml')
    parser.add_argument('--provenance', type=Path, help='Manifest captured for these exact tested bytes')
    args = parser.parse_args()
    report = inventory(args.bundle, verification(args.verification),
                       json.loads(args.provenance.read_text()) if args.provenance else None)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open('x') as output:
        json.dump(report, output, indent=2, ensure_ascii=False)
        output.write('\n')
    print('Verified ' + str(len(report['components'])) + ' shipped components; no duplicate classes')


if __name__ == '__main__':
    main()
