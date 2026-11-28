#!/usr/bin/env python3
"""Trim vendored yt-dlp into a Chaquopy-friendly package tree.

Copies yt_dlp/ and yt_dlp_ejs/, generates lazy_extractors.py into the copy, and applies the
[drop] entries declared in ytdlp/android_deltas.toml. The submodule itself is never
modified; everything happens in the output directory.

Behavioural Android deltas are runtime shims (ytdlp/src/main/python/android_shims.py), not
build-time rewrites, so they also apply to a yt-dlp release installed by the in-app updater.
"""
from __future__ import annotations

import argparse
import hashlib
import os
import shutil
import subprocess
import sys
import tomllib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DELTAS = ROOT / "ytdlp" / "android_deltas.toml"


def load_deltas(path: Path = DELTAS) -> dict:
    with path.open("rb") as handle:
        return tomllib.load(handle)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--src", type=Path, default=ROOT / "third_party" / "yt-dlp")
    parser.add_argument(
        "--ejs",
        type=Path,
        default=ROOT / "third_party" / "yt-dlp-ejs",
        help="Vendored yt-dlp-ejs tree (contains yt_dlp_ejs/)",
    )
    parser.add_argument(
        "--out",
        type=Path,
        required=True,
        help="Output directory that will contain yt_dlp/ (e.g. build/generated/ytdlp)",
    )
    args = parser.parse_args()

    src: Path = args.src
    out: Path = args.out
    if not (src / "yt_dlp").is_dir():
        print(f"error: yt-dlp package not found at {src / 'yt_dlp'}", file=sys.stderr)
        return 1

    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)

    dest_pkg = out / "yt_dlp"
    shutil.copytree(
        src / "yt_dlp",
        dest_pkg,
        # A lazy_extractors.py left in the submodule by an older build must not ship.
        ignore=shutil.ignore_patterns("__pycache__", "*.pyc", ".mypy_cache", "lazy_extractors.py"),
    )
    generate_lazy_extractors(src, dest_pkg / "extractor" / "lazy_extractors.py")

    deltas = load_deltas()
    drop = deltas.get("drop", {})
    for rel in drop.get("files", []):
        path = out / rel
        if path.exists():
            path.unlink()
    for rel in drop.get("dirs", []):
        path = out / rel
        if path.is_dir():
            shutil.rmtree(path)

    if deltas.get("stub"):
        raise SystemExit(
            "error: [[stub]] entries are no longer supported; express the delta as a runtime "
            "shim in android_shims.py so it also applies to runtime-updated yt-dlp"
        )

    copy_ejs(src, args.ejs, out)

    print(f"Wrote trimmed yt-dlp to {out}")
    return 0


def copy_ejs(ytdlp_src: Path, ejs_src: Path, out: Path) -> None:
    """Ship the EJS challenge-solver package next to yt_dlp.

    yt-dlp pins the EJS version it accepts (major.minor) and the SHA3-512 of each script;
    a mismatch here would only surface on device as "no usable challenge solver", so the
    build fails instead.
    """
    pkg = ejs_src / "yt_dlp_ejs"
    if not pkg.is_dir():
        raise SystemExit(f"error: EJS package not found at {pkg}; run tools/sync_ytdlp.py")
    info: dict = {}
    exec((ytdlp_src / "yt_dlp/extractor/youtube/jsc/_builtin/vendor/_info.py").read_text(), info)
    ns: dict = {}
    exec((pkg / "_version.py").read_text(), ns)
    have = str(ns.get("version", ""))
    want = str(info["VERSION"])
    if have.split(".")[:2] != want.split(".")[:2]:
        raise SystemExit(
            f"error: vendored yt-dlp-ejs {have} does not match the {want} yt-dlp expects; "
            "run tools/sync_ytdlp.py"
        )
    for script, key in (("lib.min.js", "yt.solver.lib.min.js"), ("core.min.js", "yt.solver.core.min.js")):
        digest = hashlib.sha3_512((pkg / "yt" / "solver" / script).read_bytes()).hexdigest()
        if digest != info["HASHES"][key]:
            raise SystemExit(f"error: {script} hash does not match yt-dlp's pinned EJS hash")
    shutil.copytree(
        pkg,
        out / "yt_dlp_ejs",
        ignore=shutil.ignore_patterns("__pycache__", "*.pyc"),
    )


def generate_lazy_extractors(src: Path, target: Path) -> None:
    """Run upstream's generator with its output pointed at the trimmed copy.

    The generator imports yt_dlp from [src] (with lazy loading disabled), so it describes
    exactly the extractors being shipped without writing anything into the submodule.
    """
    script = src / "devscripts" / "make_lazy_extractors.py"
    if not script.is_file():
        raise SystemExit(f"error: {script} not found; the lazy extractor generator moved upstream")
    target = target.resolve()
    env = {**os.environ, "PYTHONDONTWRITEBYTECODE": "1"}
    subprocess.check_call([sys.executable, str(script), str(target)], cwd=src, env=env)
    if not target.is_file():
        raise SystemExit(f"error: {script.name} did not write {target}")


if __name__ == "__main__":
    raise SystemExit(main())
