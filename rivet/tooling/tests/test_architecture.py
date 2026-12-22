"""Enforce existing dependency boundaries, without forbidding intentional compatibility shims."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[3]


def imports(text):
    # Java import declarations may share a physical line in existing sources.
    return re.findall(r'\bimport\s+(?:static\s+)?([\w.*]+)\s*;', text)


def code_references(text):
    # Ignore documentation, reflection names and JSON fixtures, but check fully
    # qualified types as well as imports. Neither inline declarations nor spacing
    # around the package separators may bypass the dependency boundary.
    literals = r'"""(?:\\[\s\S]|(?!""")[\s\S])*"""|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/'
    code = re.sub(literals, ' ', text)
    return [re.sub(r'\s+', '', name) for name in
            re.findall(r'\b[A-Za-z_$][\w$]*(?:\s*\.\s*(?:[A-Za-z_$][\w$]*|\*))+', code)]


class Architecture(unittest.TestCase):
    def test_api_stays_independent(self):
        forbidden = ('net.minecraft.', 'net.neoforged.', 'com.mojang.', 'org.lwjgl.',
                     'com.google.gson.', 'java.sql.', 'javax.sql.',
                     'dev.abros.rivet.core.', 'dev.abros.rivet.client.', 'dev.abros.rivet.server.')
        self.check_references('api', forbidden)

    def test_core_has_no_game_or_render_dependency(self):
        # JarJar metadata/selector is a standalone pack inspector, not the game runtime.
        forbidden = ('net.minecraft.', 'net.neoforged.neoforge.', 'net.neoforged.fml.',
                     'com.mojang.', 'org.lwjgl.', 'io.github.humbleui.skija.',
                     'dev.abros.rivet.client.', 'dev.abros.rivet.server.', 'dev.abros.rivet.mixin.')
        self.check_references('core', forbidden)

    def check_references(self, module, forbidden):
        failures = []
        for path in (ROOT / 'rivet' / module / 'src/main/java').rglob('*.java'):
            for name in code_references(path.read_text()):
                if name.startswith(forbidden):
                    failures.append(f'{path.relative_to(ROOT)}: {name}')
        self.assertEqual([], failures)

    def test_import_scan_handles_existing_dense_sources(self):
        self.assertEqual(['java.util.*', 'net.minecraft.Foo.bar'],
                         imports('import java.util.*;import static net.minecraft.Foo.bar;'))

    def test_dependency_scan_catches_inline_types_but_not_docs_or_literals(self):
        source = '''
            /* net.minecraft.Comment */ import java.util.*;
            // net.minecraft.LineComment
            String reflection = "net.minecraft.ReflectiveAdapter";
            String escaped = "quote: \\" net.minecraft.InsideString";
            char quote = '\\'';
            String block = """net.minecraft.TextBlock""";
            net . minecraft.Foo value;
            import static net.minecraft.Bar.create;
            void use() { net.minecraft.Baz.run(); }
        '''
        self.assertEqual(['java.util.*', 'net.minecraft.Foo', 'net.minecraft.Bar.create', 'net.minecraft.Baz.run'],
                         code_references(source))

    def test_screens_declare_ui_ownership_instead_of_inheriting_package_names(self):
        client = ROOT / 'rivet/mod/src/main/java/dev/abros/rivet/client'
        for path in client.glob('*.java'):
            for declaration in re.findall(r'\bclass\s+\w+\s+extends\s+(?:net\.minecraft\.client\.gui\.screens\.)?Screen[^\{]*', path.read_text()):
                self.assertIn('RivetUiScreen', declaration, str(path.relative_to(ROOT)))
        for name in ('UiTheme.java', 'ButtonHints.java'):
            self.assertNotIn('getPackageName()', (client / name).read_text())

    def test_agent_entrypoints_link_to_existing_guides(self):
        for name in ('AGENTS.md', 'CONTEXT.md', 'WORKFLOW.md', 'CHECKS.md'):
            path = ROOT / 'ai' / name
            for target in re.findall(r'\]\(([^)]+)\)', path.read_text()):
                if '://' in target or target.startswith('#'):
                    continue
                self.assertTrue((path.parent / target.split('#')[0]).exists(), f'{name}: {target}')
