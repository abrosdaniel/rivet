"""Package and publish the tested Rivet commit using the runner's GitHub CLI."""
import argparse
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import time
import zipfile
from pathlib import Path


ATTEMPTS = 4


def transient(error):
    message = (error.stderr or "") + (error.output or "")
    return bool(re.search(r"HTTP (?:429|500|502|503|504)\b", message) or
                re.search(r"connection reset|unexpected EOF|TLS handshake timeout|i/o timeout", message, re.I))


def backoff(attempt):
    delay = 5 * 2 ** attempt
    print(f"Temporary GitHub failure; retry in {delay}s ({attempt + 2}/{ATTEMPTS})", file=sys.stderr)
    time.sleep(delay)


def run(*args):
    # Only reads retry here. Release mutations reconcile remote state separately.
    writes = ("-X", "--method", "-f", "-F", "--field", "--raw-field", "--input")
    api_read = args[:2] == ("gh", "api") and not any(
        arg == flag or arg.startswith(flag + "=") for arg in args[2:] for flag in writes)
    readable = api_read or args[:3] == ("gh", "release", "download")
    for attempt in range(ATTEMPTS):
        try:
            return subprocess.check_output(args, text=True, stderr=subprocess.PIPE).strip()
        except subprocess.CalledProcessError as error:
            if error.stderr:
                print(error.stderr.rstrip(), file=sys.stderr)
            if not readable or not transient(error) or attempt == ATTEMPTS - 1:
                raise
            backoff(attempt)


def releases(repository):
    pages = json.loads(run("gh", "api", f"repos/{repository}/releases", "--paginate", "--slurp"))
    return [release for page in pages for release in page]


def change_release(repository, tag, commit, *args):
    """A failed POST may already have succeeded. Reconcile before retrying writes."""
    operation = args[2]
    for attempt in range(ATTEMPTS):
        try:
            return run(*args)
        except subprocess.CalledProcessError as error:
            if not transient(error) and not (operation == "create" and "HTTP 422" in (error.stderr or "")):
                raise
            existing = next((r for r in releases(repository) if r["tag_name"] == tag), None)
            if existing:
                if existing["target_commitish"] != commit:
                    raise ValueError("Release belongs to another commit; refusing retry") from error
                if not existing["draft"]:
                    if operation == "edit":
                        return ""  # Publication succeeded; only its response was lost.
                    raise ValueError("Release is already published; refusing to overwrite assets") from error
                if operation == "create":
                    return ""  # Resume the matching draft without a duplicate POST.
            elif operation != "create":
                raise ValueError("Release disappeared; refusing mutation retry") from error
            if not transient(error) or attempt == ATTEMPTS - 1:
                raise
            backoff(attempt)


def version(root):
    values = re.findall(r"^rivetVersion=(.+)$", (root / "gradle.properties").read_text(), re.M)
    if len(values) != 1 or not re.fullmatch(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)", values[0]):
        raise ValueError("rivetVersion must be a release version, for example 1.0.0")
    return values[0]


def package(root, artifact, output, provenance=None):
    number = version(root)
    name = f"rivet-{number}-mc1.21.1-neoforge.jar"
    if provenance is not None and provenance.get('artifact') != name:
        raise ValueError('Recorded artifact is not the requested release bundle')
    jars = list(artifact.rglob(name))
    if len(jars) != 1:
        raise ValueError(f"Expected exactly one tested {name}, found {len(jars)}")
    with zipfile.ZipFile(jars[0]) as jar:
        if "rivet/game.jar" not in jar.namelist():
            raise ValueError("Expected the complete Rivet bundle")
        with zipfile.ZipFile(io.BytesIO(jar.read("rivet/game.jar"))) as game:
            protocols = json.loads(game.read("rivet/protocols.json"))
        if set(protocols) != {"pack", "auth", "menu", "helper"} or any(type(v) is not int or not 1 <= v <= 1000000 for v in protocols.values()):
            raise ValueError("Invalid bundled protocol versions")
    output.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(jars[0], output / name)
    if provenance is not None:
        with (output / name).open('rb') as stream:
            copied = hashlib.file_digest(stream, 'sha256').hexdigest()
        if copied != provenance.get('sha256') or (output / name).stat().st_size != provenance.get('bytes'):
            raise ValueError('Copied release bundle differs from the verified build')
    repository = os.environ.get("GITHUB_REPOSITORY", "abrosdaniel/rivet")
    neo = re.search(r"^neoVersion=(.+)$", (root / "gradle.properties").read_text(), re.M)
    if neo is None:
        raise ValueError("Missing neoVersion")
    descriptor = dict(schemaVersion=1, version=number, protocols=protocols, artifacts=[dict(
        minecraft="1.21.1", neoForge=neo[1], java=21,
        url=f"https://github.com/{repository}/releases/download/v{number}/{name}",
        sha256=hashlib.sha256((output / name).read_bytes()).hexdigest(),
        size=(output / name).stat().st_size, helperProtocolVersion=protocols["helper"])])
    core = output / "core.json"
    core.write_text(json.dumps(descriptor, indent=2) + "\n")
    files = [output / name, core]
    sums = output / "SHA256SUMS.txt"
    sums.write_text("".join(hashlib.sha256(p.read_bytes()).hexdigest() + "  " + p.name + "\n" for p in files))
    return files + [sums]


def validate_protocol_change(current, previous):
    """A.B.C: a wire change requires increasing A, even in patch backports."""
    if current["version"].split(".")[0] == previous["version"].split(".")[0]:
        if "protocols" not in previous or current["protocols"] != previous["protocols"]:
            raise ValueError("Network protocols changed within the same A. Increase the major version A before publishing.")


def publish(root, artifact, output, signed_updates=False, provenance=None):
    number = version(root)
    tag = "v" + number
    repository = os.environ["GITHUB_REPOSITORY"]
    commit = os.environ.get("RIVET_RELEASE_COMMIT") or os.environ["GITHUB_SHA"]
    if run("git", "rev-parse", "HEAD") != commit:
        raise ValueError("Checkout does not match the tested commit")
    available = releases(repository)
    existing = next((r for r in available if r["tag_name"] == tag), None)
    if existing and not existing["draft"]:
        if signed_updates:
            package(root, artifact, output, provenance)
            published = json.loads(run("gh", "release", "download", tag, "--repo", repository, "--pattern", "core.json", "--output", "-"))
            if published != json.loads((output / "core.json").read_text()):
                raise ValueError("Published release differs from the tested bundle; refusing mirror replacement")
            from update_catalog import signed_release, publish_static
            signed_release(root, output)
            publish_static(root, output)
        print(f"{tag} is already published; nothing to do")
        return
    refs = run("git", "ls-remote", "origin", "refs/tags/" + tag)
    if refs:
        run("git", "fetch", "origin", "refs/tags/" + tag)
        if run("git", "rev-parse", "FETCH_HEAD^{commit}") != commit:
            raise ValueError("Existing release tag belongs to another commit; increase rivetVersion")
    if existing and existing["target_commitish"] != commit:
        raise ValueError("Draft belongs to another commit; retry its original run or use a new version")
    notes = root / "rivet/RELEASE_NOTES.md"
    if not notes.is_file() or not notes.read_text(encoding="utf-8").strip():
        raise ValueError("Fill rivet/RELEASE_NOTES.md before publishing")
    files = package(root, artifact, output, provenance)
    if signed_updates:
        from update_catalog import signed_release
        files.append(signed_release(root, output))
    current = json.loads((output / "core.json").read_text())
    same_major = [r for r in available if not r["draft"] and not r.get("prerelease", False)
                  and re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", r["tag_name"])
                  and r["tag_name"][1:].split(".")[0] == number.split(".")[0]]
    if same_major:
        previous = max(same_major, key=lambda r: tuple(map(int, r["tag_name"][1:].split("."))))
        descriptor = json.loads(run("gh", "release", "download", previous["tag_name"], "--repo", repository, "--pattern", "core.json", "--output", "-"))
        if descriptor.get("version") != previous["tag_name"][1:]:
            raise ValueError("Previous release descriptor version mismatch")
        validate_protocol_change(current, descriptor)
    if not existing:
        args = ["gh", "release", "create", tag, "--repo", repository, "--target", commit,
                "--title", "Rivet " + number, "--draft", "--notes-file", str(notes)]
        if "-" in number:
            args.append("--prerelease")
        change_release(repository, tag, commit, *args)
    change_release(repository, tag, commit, "gh", "release", "upload", tag, *map(str, files), "--repo", repository, "--clobber")
    # A retry can resume a draft, but published releases are never overwritten.
    import tempfile
    with tempfile.TemporaryDirectory() as temp:
        for path in files:
            run("gh", "release", "download", tag, "--repo", repository, "--pattern", path.name, "--dir", temp, "--clobber")
            if (Path(temp) / path.name).read_bytes() != path.read_bytes():
                raise ValueError("Uploaded asset differs: " + path.name)
    change_release(repository, tag, commit, "gh", "release", "edit", tag, "--repo", repository, "--draft=false")
    if signed_updates:
        from update_catalog import publish_static
        publish_static(root, output)
    print(f"Published {tag}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--artifact", type=Path, required=True)
    parser.add_argument("--output", type=Path, default=Path("dist"))
    parser.add_argument("--publish", action="store_true")
    parser.add_argument("--signed-updates", action="store_true")
    parser.add_argument("--require-provenance", action="store_true",
                        help="Verify the recorded build inputs, CI run and artifact bytes before publication")
    args = parser.parse_args()
    root = Path.cwd()
    provenance = None
    if args.require_provenance:
        from build_provenance import verify
        provenance = verify(root, args.artifact, os.environ.get("RIVET_TEST_RUN"),
                            f"rivet-{version(root)}-mc1.21.1-neoforge.jar")
    if args.publish:
        publish(root, args.artifact, args.output, args.signed_updates, provenance)
    else:
        package(root, args.artifact, args.output, provenance)


if __name__ == "__main__":
    main()
