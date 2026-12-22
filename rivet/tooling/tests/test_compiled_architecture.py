"""Compile genuine class files so descriptors cannot masquerade as string checks."""
from contextlib import redirect_stderr, redirect_stdout
import io
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import compiled_architecture as architecture
import ci_runtime


class CompiledArchitectureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jdeps = architecture.jdk_tool('jdeps')
        architecture.require_jdk21(cls.jdeps)  # Required, never skip a missing CI JDK.
        cls.directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.directory.cleanup)
        cls.root = Path(cls.directory.name)
        sources = {
            'net/minecraft/world/Item.java': 'package net.minecraft.world; public class Item {}',
            'net/minecraft/GameMark.java': 'package net.minecraft; @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) public @interface GameMark {}',
            'net/neoforged/jarjar/selection/JarSelector.java': 'package net.neoforged.jarjar.selection; public class JarSelector {}',
            'net/neoforged/jarjar/metadata/Metadata.java': 'package net.neoforged.jarjar.metadata; public class Metadata {}',
            'net/neoforged/neoforge/Game.java': 'package net.neoforged.neoforge; public class Game {}',
            'dev/abros/rivet/client/Screen.java': 'package dev.abros.rivet.client; public class Screen {}',
            'com/google/gson/JsonObject.java': 'package com.google.gson; public class JsonObject {}',
        }
        dependencies = cls.root / 'dependencies'
        cls.compile(sources, dependencies)
        cls.compiled = cls.root / 'compiled'
        cls.compile({
            'fixture/DescriptorOnly.java': 'package fixture; public class DescriptorOnly { private net.minecraft.world.Item[] items; private net.minecraft.world.Item transfer(net.minecraft.world.Item item) { return null; } }',
            'fixture/BodyOnly.java': 'package fixture; public class BodyOnly { public Object create() { return new net.minecraft.world.Item(); } }',
            'fixture/SignatureOnly.java': 'package fixture; public class SignatureOnly { java.util.List<net.minecraft.world.Item> items; }',
            'fixture/Annotated.java': 'package fixture; @net.minecraft.GameMark public class Annotated {}',
            'fixture/Reflective.java': 'package fixture; public class Reflective { String descriptor = "[Lnet/minecraft/world/Item;"; public Object load() throws Exception { return Class.forName("net.minecraft.world.Item"); } }',
            'fixture/JarJar.java': 'package fixture; public class JarJar { net.neoforged.jarjar.selection.JarSelector selector; net.neoforged.jarjar.metadata.Metadata metadata; }',
            'fixture/Loader.java': 'package fixture; public class Loader { net.neoforged.neoforge.Game game; }',
            'fixture/Ui.java': 'package fixture; public class Ui { dev.abros.rivet.client.Screen screen; }',
            'fixture/Storage.java': 'package fixture; public class Storage { java.sql.Connection connection; }',
            'fixture/Json.java': 'package fixture; public class Json { com.google.gson.JsonObject json; }',
        }, cls.compiled, dependencies)

    @classmethod
    def compile(cls, sources, output, classpath=None):
        paths = []
        for relative, body in sources.items():
            path = cls.root / 'sources' / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(body, encoding='utf-8')
            paths.append(str(path))
        arguments = [architecture.jdk_tool('javac'), '--release', '21', '-g:none', '-d', str(output)]
        if classpath:
            arguments += ['--class-path', str(classpath)]
        subprocess.run(arguments + paths, check=True, capture_output=True, text=True, timeout=60)

    def classes(self, name):
        # Only this fixture is analyzed; dependency stubs deliberately remain unresolved.
        output = self.root / 'selected' / name / 'fixture'
        output.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(self.compiled / 'fixture' / (name + '.class'), output / (name + '.class'))
        return output.parent

    def test_descriptors_bodies_generics_and_runtime_annotations_are_real_edges(self):
        for name, target in [('DescriptorOnly', 'net.minecraft.world.Item'),
                             ('BodyOnly', 'net.minecraft.world.Item'),
                             ('SignatureOnly', 'net.minecraft.world.Item'),
                             ('Annotated', 'net.minecraft.GameMark')]:
            with self.subTest(name=name):
                result = architecture.check_module('core', [self.classes(name)], self.jdeps)
                self.assertIn(('fixture.' + name, target), result['violations'])

    def test_reflection_names_and_descriptor_shaped_strings_are_not_edges(self):
        for module in ('api', 'core'):
            result = architecture.check_module(module, [self.classes('Reflective')], self.jdeps)
            self.assertEqual([], result['violations'])
            self.assertEqual(1, result['classes'])

    def test_only_core_accepts_standalone_jarjar_and_json_sql(self):
        for name in ('JarJar', 'Json', 'Storage'):
            with self.subTest(name=name):
                self.assertEqual([], architecture.check_module('core', [self.classes(name)], self.jdeps)['violations'])
                self.assertTrue(architecture.check_module('api', [self.classes(name)], self.jdeps)['violations'])
        for name in ('Loader', 'Ui'):
            self.assertTrue(architecture.check_module('core', [self.classes(name)], self.jdeps)['violations'])

    def test_missing_empty_and_invalid_outputs_fail_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for path in (root / 'absent', root):
                with self.assertRaisesRegex(ValueError, 'missing|empty'):
                    architecture.check_module('api', [path], self.jdeps)
            (root / 'Broken.class').write_bytes(b'not a class file')
            with self.assertRaisesRegex(ValueError, 'jdeps failed|no class dependencies'):
                architecture.check_module('api', [root], self.jdeps)

    def test_cli_reports_forbidden_edge_and_never_marks_failure_successful(self):
        for fixture, status in [('Reflective', 0), ('DescriptorOnly', 1)]:
            stdout, stderr = io.StringIO(), io.StringIO()
            with redirect_stdout(stdout), redirect_stderr(stderr):
                result = architecture.main(['--api', str(self.classes(fixture)),
                                            '--core', str(self.classes('JarJar')), '--jdeps', self.jdeps])
            self.assertEqual(status, result)
            self.assertEqual(status == 0, 'RIVET_COMPILED_ARCHITECTURE_OK' in stdout.getvalue())
            if status:
                self.assertIn('fixture.DescriptorOnly -> net.minecraft.world.Item', stderr.getvalue())

    def test_unrecognized_dependency_output_and_wrong_jdk_fail_closed(self):
        with patch.object(architecture, 'run_jdeps', return_value='17.0.1'):
            with self.assertRaisesRegex(ValueError, 'JDK 21'):
                architecture.require_jdk21('jdeps')
        with patch.object(architecture, 'run_jdeps', return_value='   unexpected format\n'):
            with self.assertRaisesRegex(ValueError, 'Unrecognized jdeps'):
                architecture.check_module('core', [self.classes('Reflective')], self.jdeps)

    def test_build_policy_and_hook_changes_invalidate_prepared_runtime(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            names = ['rivet/tooling/architecture-policy.json', 'gradle/compiled-architecture.gradle']
            for name in names:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text('before', encoding='utf-8')
            with patch.object(ci_runtime.subprocess, 'check_output', return_value='\0'.join(names).encode()):
                before = ci_runtime.runtime_inputs(root)
                for name in names:
                    (root / name).write_text('after', encoding='utf-8')
                    after = ci_runtime.runtime_inputs(root)
                    self.assertNotEqual(before, after, name)
                    before = after


if __name__ == '__main__':
    unittest.main()
