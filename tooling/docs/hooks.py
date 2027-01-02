"""Keep repository-file links usable on Pages without copying their contents."""
import re
from pathlib import Path
from urllib.parse import quote

ROOT = Path(__file__).resolve().parents[2]
DOCS = ROOT / "docs"


def on_page_markdown(markdown, page, config, files):
    markdown = re.sub(
        r"^> \[!IMPORTANT\]\n((?:>[^\n]*(?:\n|$))+)",
        lambda m: '!!! important "Важно"\n\n' + "\n".join(
            "    " + line.removeprefix("> ") for line in m[1].splitlines()
        ) + "\n",
        markdown, flags=re.M,
    )

    def replace(match):
        target = match.group(1)
        if target.startswith(("#", "/")) or ":" in target:
            return match.group(0)
        path, sep, fragment = target.partition("#")
        resolved = (DOCS / page.file.src_uri).parent.joinpath(path).resolve()
        if resolved.is_relative_to(DOCS):
            return match.group(0)
        if not resolved.is_relative_to(ROOT) or not resolved.is_file():
            raise ValueError(f"Invalid repository link in {page.file.src_uri}: {target}")
        url = "https://github.com/abrosdaniel/rivet/blob/main/" + quote(resolved.relative_to(ROOT).as_posix())
        return "](" + url + ("#" + fragment if sep else "") + ")"

    # Preserve examples inside fenced code blocks.
    parts = re.split(r"(^```[^\n]*\n.*?^```\s*$)", markdown, flags=re.M | re.S)
    return "".join(part if i % 2 else re.sub(r"\]\(([^)]+)\)", replace, part) for i, part in enumerate(parts))


def slugify(value, separator):
    """Match existing GitHub heading links, including Cyrillic and double hyphens."""
    return re.sub(r"[^\w\- ]", "", value.lower()).replace(" ", separator)


def on_files(files, config):
    """Build the public kit from this revision's guides and public contracts only."""
    from io import BytesIO
    from urllib.parse import urljoin
    from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED
    from mkdocs.structure.files import File

    version = re.search(r"^rivetVersion=(\S+)$", (ROOT / "gradle.properties").read_text(
        encoding="utf-8"), re.MULTILINE).group(1)
    schema = (ROOT / "rivet/core/src/main/resources/rivet/api/openapi.json").read_bytes()
    base = config.site_url.rstrip("/") + "/"
    title = f"# Rivet {version}\n\n> Справочник по установленному моду, Studio и публичным API. Сверяйте версию сервера.\n"
    index, full = [title], [title]
    for label, section in (("Ивенты и ИИ", "agents"), ("Публичные API", "api"),
                           ("Игрокам", "players"), ("Владельцам серверов", "server")):
        index.append("## " + label + "\n")
        pages = sorted((DOCS / section).glob("*.md"), key=lambda p: (p.name != "index.md", p.name))
        if section == "players":
            pages.insert(0, DOCS / "player-guide.md")
        for path in pages:
            uri = path.relative_to(DOCS).as_posix()
            page = files.get_file_from_path(uri)
            source = path.read_text(encoding="utf-8")
            heading = re.search(r"^# (.+)$", source, re.MULTILINE).group(1)
            address = urljoin(base, page.url)
            index.append(f"- [{heading}]({address})")
            full.append(f"\n---\n\n{uri} · {address}\n")
            # Resolve links outside code blocks before flattening the directory hierarchy.
            def link(match):
                target = match[1]
                if ":" in target or target.startswith("/"):
                    return match[0]
                target_path, sep, fragment = target.partition("#")
                resolved = (path.parent / target_path).resolve() if target_path else path
                if resolved.is_relative_to(DOCS):
                    ref = resolved.relative_to(DOCS).as_posix()
                    entry = files.get_file_from_path(ref)
                    dest = urljoin(base, entry.url if entry else ref)
                elif resolved.is_relative_to(ROOT):
                    dest = config.repo_url.rstrip("/") + "/blob/main/" + resolved.relative_to(ROOT).as_posix()
                else:
                    raise ValueError(f"Unknown link in {uri}")
                return "](" + dest + sep + fragment + ")"

            parts = re.split(r"(^```[^\n]*\n.*?^```\s*$)", source, flags=re.M | re.S)
            for i in range(0, len(parts), 2):
                parts[i] = re.sub(r"\]\(([^)]+)\)", link, parts[i])
                parts[i] = re.sub(r"^</?div[^>]*>\s*$|\{ \.rivet-button[^}]*\}", "", parts[i], flags=re.M)
            full.append("".join(parts))
        index.append("")
    index.extend(["## Файлы", "", f"- [OpenAPI]({base}api/openapi.json)",
                  f"- [Комплект для агента]({base}agents/rivet-agent-kit.zip)",
                  f"- [Все главы]({base}llms-full.txt)", ""])
    public = {"llms.txt": "\n".join(index).encode(), "llms-full.txt": "\n".join(full).encode(),
              "api/openapi.json": schema}
    contents = {
        "VERSION.txt": f"Rivet {version}\n{base}\n".encode(),
        "AGENTS.md": (DOCS / "agents/AGENTS.txt").read_bytes(),
        "LICENSE": (ROOT / "LICENSE").read_bytes(),
        "openapi.json": schema, "llms.txt": public["llms.txt"], "llms-full.txt": public["llms-full.txt"],
        "rivet_mcp.py": (ROOT / "rivet/tooling/rivet_mcp.py").read_bytes(),
    }
    contents["examples/Star.json"] = (DOCS / "server/examples/Star.json").read_bytes()

    for name in ("StudioGate.java", "status.mjs", "check-status.mjs", "rift.rivetstudio"):
        contents["examples/" + name] = (DOCS / "agents/examples" / name).read_bytes()
    for name in ("effect.rfx", "material.json"):
        contents["examples/eclipse/" + name] = (DOCS / "server/examples/eclipse" / name).read_bytes()
    for source in sorted((ROOT / "rivet/api/src/main/java/dev/abros/rivet/api").glob("*.java")):
        contents["java-api/dev/abros/rivet/api/" + source.name] = source.read_bytes()
    bundle = BytesIO()
    with ZipFile(bundle, "w") as archive:
        for name, data in sorted(contents.items()):
            archive.writestr(ZipInfo(name), data, compress_type=ZIP_DEFLATED)
    public["agents/rivet-agent-kit.zip"] = bundle.getvalue()
    for name, data in public.items():
        files.append(File.generated(config, name, content=data))
    return files
