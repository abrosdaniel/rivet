"""Select checks and look up a verified candidate for explicit releases."""
import argparse
import json
import re
import sys
import os
import subprocess
from pathlib import Path


CHECKS = ('java', 'postgres', 'ui', 'modules', 'map-network', 'permissions', 'trade', 'trade-durability', 'api-proxy', 'builder', 'envelope', 'adapters')


def owner(path):
    match = re.fullmatch(r"rivet/(core|mod)/src/(?:main|test|uiHarness)/java/dev/abros/rivet/(?:core|client|server)/(.+)\.java", path)
    if not match:
        return None
    name = match[2]
    for prefixes, checks in (
        (("Studio", "ClientStudio", "ServerStudio"), ("map-network", "ui")),
        (("Map", "ClientMap", "MiniMap", "map/"), ("map-network", "ui")),
        (("Trade", "ClientTrade", "ServerTrade", "trade/"), ("trade", "ui")),
        (("Auth", "ClientAuth", "auth/"), ("permissions", "api-proxy", "ui")),
        (("Chat", "ClientChat"), ("map-network", "adapters", "ui")),
        (("Skin", "ClientSkin", "skins/"), ("map-network", "adapters", "ui")),
    ):
        if name.startswith(prefixes):
            return checks
    return None


def affected(paths):
    if paths is None:
        return list(CHECKS)  # Missing diff must never skip verification.
    selected = set()
    for path in paths:
        if path.startswith(('docs/', 'ai/')) or path.endswith('.md') or path == 'mkdocs.yml':
            continue
        if path.startswith('rivet/tooling/tests/'):
            continue  # contracts always runs
        if path.startswith('rivet/tooling/fixtures/history/'):
            selected.update(('java', 'permissions'))
            continue
        tooling = {'combined_update.py': 'builder', 'reports_smoke.py': 'map-network',
                   'trade_network.py': 'trade', 'trade_storage_smoke.py': 'trade',
                   'trade_crash.py': 'trade-durability', 'trade_crash_matrix.py': 'trade-durability',
                   'role_network.py': 'permissions', 'auth_hybrid_smoke.py': 'permissions', 'auth_mixed_smoke.py': 'permissions',
                   'backup_restore_smoke.py': 'permissions', 'server_backup.py': 'permissions',
                   'historical_restore_smoke.py': 'permissions',
                   'envelope_smoke.py': 'envelope', 'api_proxy_smoke.py': 'api-proxy',
                   'optional_adapters_smoke.py': 'adapters', 'indexor_smoke.py': 'adapters',
                   'adapter_isolation_smoke.py': 'adapters',
                   'chat_adapters_smoke.py': 'adapters', 'render_adapters_smoke.py': 'adapters', 'adapter_fixtures.py': 'adapters'}
        name = Path(path).name
        if path.startswith('rivet/tooling/') and name in tooling:
            selected.update(('java', tooling[name]))
            continue
        # Specific fixture rules take precedence over production families.
        if '/uiHarness/' in path or '/compatibilityTest/' in path:
            domain = next((value for prefix, value in [('Trade', 'trade'), ('ServerTrade', 'trade'), ('MapTerrain', 'map-network'),
                ('CombinedUpdate', 'builder'), ('ChatCompatibility', 'map-network'), ('Reports', 'map-network'),
                ('BackupRestore', 'permissions'), ('HybridAuth', 'permissions'), ('MixedAuth', 'permissions'), ('AdapterIsolation', 'adapters')]
                if name.startswith(prefix)), None)
            if domain:
                selected.update(('java', domain))
                continue
        checks = owner(path)
        if checks:
            selected.update(("java", *checks))
            if path.startswith("rivet/core/") or "/server/" in path:
                selected.add("postgres")
            continue
        selected.update(CHECKS)
    if selected.intersection(('trade', 'trade-durability')):
        selected.update(('trade', 'trade-durability'))
    return [name for name in CHECKS if name in selected]


def map_suites(paths):
    # Narrow the matrix only if every relevant change belongs to Studio.
    for path in paths or ():
        if 'map-network' in affected([path]) and not (
                owner(path) and Path(path).stem.startswith(('Studio', 'ClientStudio', 'ServerStudio'))):
            return ['data', 'appearance', 'terrain', 'studio']
    return ['studio'] if paths else ['data', 'appearance', 'terrain', 'studio']


def plan(event, ref, default_branch, published, publish_requested=False, paths=None, macos="macos-26-intel"):
    default = ref == "refs/heads/" + default_branch
    manual = event == "workflow_dispatch"
    verification = re.fullmatch(r"refs/heads/verify/rivet-\d+\.\d+\.\d+", ref)
    full = manual or (event == "push" and bool(verification))
    checks = list(CHECKS) if full else affected(paths)
    return dict(full=full, publish=manual and publish_requested and default and not published,
                checks=checks, suites=map_suites(None if full else paths),
                native=any(c in checks for c in ("ui", "modules", "map-network", "permissions", "trade", "trade-durability", "builder", "envelope", "adapters")),
                platforms=["ubuntu-latest", "windows-latest", macos] if full else ["ubuntu-latest"],
                postgres=[17, 18] if full else [18])


def verified_run(repository, sha, version, get, default_branch="main"):
    """Reuse only full checks of this exact revision, never an ordinary push."""
    branch = f"verify/rivet-{version}"
    runs = get(f"actions/workflows/ci.yml/runs?head_sha={sha}&status=success")
    for run in runs["workflow_runs"]:
        if (run["head_sha"] != sha or (run["event"], run["head_branch"]) not in
                (("push", branch), ("workflow_dispatch", default_branch))
                or run["conclusion"] != "success" or run["head_repository"]["full_name"] != repository
                or run["path"] != ".github/workflows/ci.yml"):
            continue
        number = int(run["id"])
        artifacts = get(f"actions/runs/{number}/artifacts?per_page=100")
        names = {a["name"] for a in artifacts["artifacts"] if not a["expired"]}
        if {"release-intent", "rivet-ubuntu-latest"} <= names:
            return number
    return None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--event", required=True)
    parser.add_argument("--ref", required=True)
    parser.add_argument("--default-branch", required=True)
    parser.add_argument("--publish", choices=("true", "false"), default="false")
    parser.add_argument("--base", help="Diff base from the event, never shell-interpolated")
    parser.add_argument("--macos", default="")
    args = parser.parse_args()
    macos = args.macos or "macos-26-intel"
    if macos not in ("macos-latest", "macos-26-intel", "macos-15-intel"):
        parser.error("Unsupported macOS runner")
    root = Path(__file__).resolve().parents[2]
    match = re.search(r"^rivetVersion=(\d+\.\d+\.\d+)$", (root / "gradle.properties").read_text(), re.M)
    if not match:
        raise ValueError("Missing release version")
    tagged = subprocess.check_output(["git", "-C", str(root), "tag", "--list", "v" + match[1]], text=True).strip()
    paths = None
    if args.event == "push" and args.base == "0" * 40 and args.ref.startswith("refs/heads/"):
        base = subprocess.run(["git", "merge-base", "HEAD", "refs/remotes/origin/" + args.default_branch],
                              cwd=root, text=True, capture_output=True)
        if base.returncode == 0:
            args.base = base.stdout.strip()
    if args.base and re.fullmatch(r"[0-9a-f]{40}", args.base) and set(args.base) != {'0'}:
        try:
            paths = subprocess.check_output(['git', '-C', str(root), 'diff', '--no-renames', '--name-only',
                args.base, 'HEAD', '--'], text=True).splitlines()
        except subprocess.CalledProcessError:
            pass
    result = plan(args.event, args.ref, args.default_branch, bool(tagged), args.publish == "true", paths, macos)
    if args.publish == "true" and not result["publish"]:
        parser.error("Publish requires a manual run on the default branch and an untagged version")
    if result["publish"] and os.environ.get("GH_TOKEN"):
        repository = os.environ["GITHUB_REPOSITORY"]
        sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()

        def get(endpoint):
            return json.loads(subprocess.check_output(["gh", "api", f"repos/{repository}/{endpoint}"],
                                                      text=True, timeout=30))
        try:
            run = verified_run(repository, sha, match[1], get, args.default_branch)
        except (OSError, subprocess.SubprocessError, KeyError, TypeError, ValueError):
            print("Cannot confirm prior verification. Running full checks.", file=sys.stderr)
            run = None
        if run:
            result.update(source=run, checks=[], native=False)
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        mode = "Publish" if result["publish"] else "Full verification" if result["full"] else "Affected components"
        with open(summary, "a", encoding="utf-8") as out:
            print(f"## Rivet {match[1]} · {mode}", file=out)
            if "source" in result:
                print(f"Reusing the tested bundle from run {result['source']} for the same commit.", file=out)
            print("Required jobs: " + ", ".join(["contracts", *result["checks"]]), file=out)
            if "map-network" in result["checks"]:
                print("\nNetwork suites: " + ", ".join(result["suites"]), file=out)
    for key, value in result.items():
        print(key + "=" + json.dumps(value, separators=(",", ":")))


if __name__ == "__main__":
    main()
