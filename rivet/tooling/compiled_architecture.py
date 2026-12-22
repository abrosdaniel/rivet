"""Check API/Core class dependencies with the same JDK 21 used by the build.

jdeps follows class-file references and descriptors, not arbitrary UTF-8 strings.
Dependencies need not resolve: an absent Minecraft class is still a forbidden
edge. Optional adapters may retain reflection names in string constants.
JDK 21 jdeps omits CLASS-retained annotations; this check complements the source
boundary check and does not claim to validate every class-file attribute.
"""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys


# Shared with the JDK-only Gradle check. JarJar is a standalone archive inspector.
POLICY = json.loads(Path(__file__).with_name('architecture-policy.json').read_text(encoding='utf-8'))
EDGE = re.compile(r'^\s+(\S+)\s+->\s+(\S+)\s+\S.*$')


def jdk_tool(name):
    suffix = '.exe' if os.name == 'nt' else ''
    home = os.environ.get('JAVA_HOME')
    if home:
        candidate = Path(home) / 'bin' / (name + suffix)
        if candidate.is_file():
            return str(candidate)
    candidate = shutil.which(name)
    if candidate:
        return candidate
    raise ValueError('JDK 21 is required; missing ' + name)


def run_jdeps(executable, arguments):
    result = subprocess.run([str(executable), *arguments], capture_output=True,
                            text=True, encoding='utf-8', errors='replace', timeout=120)
    if result.returncode:
        raise ValueError('jdeps failed: ' + (result.stderr or result.stdout).strip())
    return result.stdout


def require_jdk21(executable):
    version = run_jdeps(executable, ['--version']).strip()
    if not re.fullmatch(r'21(?:[.\-+][\w.\-+]*)?', version):
        raise ValueError('Compiled architecture checks require JDK 21 jdeps; found ' + version)


def forbidden(module, target):
    rule = POLICY[module]
    if target.startswith(tuple(rule['allowed'])):
        return False
    return target.startswith(tuple(rule['forbidden']))


def check_module(module, directories, executable):
    roots = [Path(directory).resolve() for directory in directories]
    classes = []
    for root in roots:
        if not root.is_dir():
            raise ValueError(module + ': compiled class directory is missing: ' + str(root))
        found = list(root.rglob('*.class'))
        if not found:
            raise ValueError(module + ': compiled class directory is empty: ' + str(root))
        classes.extend(found)
    if not classes:
        raise ValueError(module + ': no compiled class directories supplied')
    output = run_jdeps(executable, ['-verbose:class', '-filter:none', '-q', *map(str, roots)])
    edges = set()
    for line in output.splitlines():
        match = EDGE.fullmatch(line)
        if match:
            edges.add(match.groups())
        elif line[:1].isspace() and line.strip():
            raise ValueError('Unrecognized jdeps dependency output: ' + line.strip())
    if not edges:
        raise ValueError(module + ': jdeps produced no class dependencies')
    return {'classes': len(classes), 'edges': len(edges),
            'violations': sorted((source, target) for source, target in edges if forbidden(module, target))}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--api', type=Path, action='append', required=True, help='Compiled API classes directory')
    parser.add_argument('--core', type=Path, action='append', required=True, help='Compiled Core classes directory')
    parser.add_argument('--jdeps', help='JDK 21 jdeps executable (defaults to JAVA_HOME/bin/jdeps or PATH)')
    args = parser.parse_args(argv)
    try:
        executable = args.jdeps or jdk_tool('jdeps')
        require_jdk21(executable)
        results = {module: check_module(module, getattr(args, module), executable) for module in POLICY}
    except (OSError, ValueError, subprocess.TimeoutExpired) as error:
        print('Compiled architecture check failed: ' + str(error), file=sys.stderr)
        return 1
    failed = False
    for module, result in results.items():
        for source, target in result['violations']:
            print(f'{module}: forbidden dependency {source} -> {target}', file=sys.stderr)
            failed = True
        print(f'{module}: checked {result["classes"]} compiled classes, {result["edges"]} dependency edges')
    if not failed:
        print('RIVET_COMPILED_ARCHITECTURE_OK')
    return int(failed)


if __name__ == '__main__':
    raise SystemExit(main())
