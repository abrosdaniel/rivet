"""Check the downloadable Rivet reference against the checkout and offline examples."""
import json
from pathlib import Path
import re
from urllib.parse import urlsplit
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
SITE = ROOT / "build/docs-site"
DOCS = ROOT / "docs"


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def main():
    public = {
        "AGENTS.md": DOCS / "agents/AGENTS.txt",
        "LICENSE": ROOT / "LICENSE",
        "openapi.json": ROOT / "rivet/core/src/main/resources/rivet/api/openapi.json",
        "rivet_mcp.py": ROOT / "rivet/tooling/rivet_mcp.py",
        "llms.txt": SITE / "llms.txt",
        "llms-full.txt": SITE / "llms-full.txt",
    }
    public["examples/Star.json"] = DOCS / "server/examples/Star.json"

    for name in ("StudioGate.java", "status.mjs", "check-status.mjs", "rift.rivetstudio"):
        public["examples/" + name] = DOCS / "agents/examples" / name
    for name in ("material.json", "effect.rfx"):
        public["examples/eclipse/" + name] = DOCS / "server/examples/eclipse" / name
    api = ROOT / "rivet/api/src/main/java"
    for file in (api / "dev/abros/rivet/api").glob("*.java"):
        public["java-api/" + file.relative_to(api).as_posix()] = file
    require("java-api/dev/abros/rivet/api/IntegrationApi.java" in public, "No Java API")
    with ZipFile(SITE / "agents/rivet-agent-kit.zip") as kit:
        files = kit.namelist()
        require(len(files) == len(set(files)) and set(files) == set(public) | {"VERSION.txt"},
                "Missing, duplicate or unapproved agent kit entries")
        for name, file in public.items():
            require(kit.read(name) == file.read_bytes(), f"Stale file in agent kit: {name}")
        version = re.search(r"^rivetVersion=(\S+)$", (ROOT / "gradle.properties").read_text(), re.M)[1]
        require(kit.read("VERSION.txt").decode().splitlines()[0] == "Rivet " + version, "Wrong release")
        require(kit.read("openapi.json") == (SITE / "api/openapi.json").read_bytes(), "OpenAPI mismatch")
        schema = json.loads(kit.read("openapi.json"))
        for path in ("capabilities", "server/status"):
            require("get" in schema["paths"]["/api/v1/" + path], "Missing endpoint " + path)
        index = kit.read("llms.txt").decode()
        full = kit.read("llms-full.txt").decode()
        for section in ("agents", "api", "players", "server"):
            for page in (DOCS / section).glob("*.md"):
                require(page.relative_to(DOCS).as_posix() + " · " in full, f"Missing chapter {page.name}")
        require("/rivet/ai/" not in full and "/rivet/blob/main/ai/" not in full, "Internal link in kit")
        for href in re.findall(r"\]\(([^)]+)\)", index):
            path = urlsplit(href).path
            require(path.startswith("/rivet/"), "Unexpected reference " + href)
            target = SITE / path.removeprefix("/rivet/")
            require((target / "index.html" if target.is_dir() else target).is_file(), "Missing page " + path)
        project = json.loads(kit.read("examples/rift.rivetstudio"))
        require(project["format"] == 2 and project["length"] == 15000, "Studio guide length changed")
        cues = [c["cue"] for track in project["tracks"] for c in track["clips"]]
        require(len({c["id"] for c in cues}) == len(cues), "Duplicate cue")
        require(all(c["kind"] in {"TITLE", "EFFECT"} and "command" not in c for c in cues),
                "The first event must be self-contained")
        wait = next(a["ms"] for a in project["anchors"] if a["stop"] == "WAIT")
        rift = next(c for c in cues if c.get("effect", {}).get("type") == "RIFT")
        require(wait == 6000 and rift["start"] <= wait < rift["start"] + rift["duration"]
                and rift["motion"]["pause"] == "LOOP", "The rift must loop at the wait anchor")
        print(f"Rivet {version}: {len(files)} public files verified")


if __name__ == "__main__":
    main()
