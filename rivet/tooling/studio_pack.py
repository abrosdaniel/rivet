"""Build a portable Rivet Studio archive from pack.json, media/ and materials/."""
import argparse
import json
import shutil
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED


def build(root, output):
    if output.suffix != ".rivetpack" or root.resolve() in output.resolve().parents:
        raise ValueError("Choose a .rivetpack outside the source directory")
    entries = []
    total = 0
    for path in sorted(root.rglob("*")):
        if path.is_symlink():
            raise ValueError("Links are not supported")
        if path.is_dir() or path.name == ".DS_Store":
            continue
        name = path.relative_to(root).as_posix()
        if name != "pack.json" and not name.startswith(("media/", "materials/")):
            raise ValueError(f"Unexpected file {name}")
        total += path.stat().st_size
        if total > 16 * 1024**3 + 64 * 1024**2 or len(entries) >= 65:
            raise ValueError("Pack too large")
        entries.append((name, path))
    meta = json.loads((root / "pack.json").read_text(encoding="utf-8"))
    if meta.get("format") != 1 or not meta.get("name") or len(entries) < 2:
        raise ValueError("Missing name, format or content")
    with ZipFile(output, "x") as archive:
        for name, path in entries:
            info = ZipInfo(name)
            info.file_size = path.stat().st_size
            info.compress_type = ZIP_DEFLATED
            with path.open("rb") as source, archive.open(info, "w") as dest:
                shutil.copyfileobj(source, dest, length=512 * 1024)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    build(args.source, args.output)
