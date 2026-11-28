#!/usr/bin/env python3
"""Keep third_party/yt-dlp (and the matching yt-dlp-ejs) on the pinned release.

Two modes:

  sync_ytdlp.py --ensure
      Build-time (Gradle). Check out the tag in ytdlp/YTDLP_PIN, or S2A_YTDLP_TAG, or the
      newest release with S2A_YTDLP_LATEST=1. No network when already on that tag.

  sync_ytdlp.py [--tag YYYY.MM.DD | --latest]
      A deliberate bump. Checks out the tag, rewrites the pin, syncs third_party/yt-dlp-ejs
      to the EJS version that release expects, verifies the trim still applies, and writes
      ytdlp/UPSTREAM_DELTA.md: every upstream change to the parts declared in
      ytdlp/android_deltas.toml, so a reviewer sees what moved where the app depends on it.

  sync_ytdlp.py --report
      Rewrite the report for the current pin (e.g. after editing android_deltas.toml).

The submodule is never edited; all Android changes are applied by tools/trim_ytdlp.py into
the build directory.
"""
from __future__ import annotations

import argparse
import ast
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import tomllib
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPO = ROOT / "third_party" / "yt-dlp"
DELTAS = ROOT / "ytdlp" / "android_deltas.toml"
REPORT = ROOT / "ytdlp" / "UPSTREAM_DELTA.md"
API_LATEST = "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
HEADER_RE = re.compile(r"<!-- delta: (?P<fields>.*?) -->")


# region git


def git(*args: str, cwd: Path = REPO, check: bool = True) -> str:
    result = subprocess.run(["git", *args], cwd=cwd, text=True, capture_output=True)
    if check and result.returncode != 0:
        raise SystemExit(f"error: git {' '.join(args)} failed:\n{result.stderr.strip()}")
    return result.stdout.strip() if result.returncode == 0 else ""


def current_tag() -> str | None:
    if not (REPO / ".git").exists():
        return None
    return git("describe", "--tags", "--exact-match", check=False) or None


def ensure_clone(url: str) -> None:
    if (REPO / ".git").exists():
        return
    if REPO.exists() and any(REPO.iterdir()):
        raise SystemExit(f"error: {REPO} exists but is not a git checkout")
    REPO.parent.mkdir(parents=True, exist_ok=True)
    print(f"Cloning {url} -> {REPO}")
    subprocess.run(["git", "clone", "--filter=blob:none", url, str(REPO)], check=True)


def checkout(tag: str) -> None:
    if git("rev-parse", "-q", "--verify", f"refs/tags/{tag}", check=False) == "":
        git("fetch", "--tags", "--force", "origin", f"refs/tags/{tag}:refs/tags/{tag}", check=False)
    if git("rev-parse", "-q", "--verify", f"refs/tags/{tag}", check=False) == "":
        git("fetch", "--tags", "--force", "origin")
    git("checkout", "--force", f"tags/{tag}")
    print(f"yt-dlp checked out at {tag}")


# endregion

# region pin


def deltas() -> dict:
    with DELTAS.open("rb") as handle:
        return tomllib.load(handle)


def pin_file(cfg: dict) -> Path:
    return ROOT / cfg["upstream"]["pin_file"]


def read_pin(cfg: dict) -> str | None:
    path = pin_file(cfg)
    if not path.is_file():
        return None
    for line in path.read_text(encoding="utf-8").splitlines():
        tag = line.split("#", 1)[0].strip().lstrip("v")
        if tag:
            return tag
    return None


def latest_tag() -> str:
    req = urllib.request.Request(
        API_LATEST,
        headers={"Accept": "application/vnd.github+json", "User-Agent": "share2archive-sync-ytdlp"},
    )
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return str(json.load(resp)["tag_name"]).lstrip("v")
    except (urllib.error.URLError, KeyError) as e:
        raise SystemExit(f"error: could not look up the latest yt-dlp release ({e})") from e


# endregion

# region EJS


def ejs_expected(cfg: dict) -> tuple[str, dict]:
    ns: dict = {}
    exec((REPO / cfg["ejs"]["vendor_info"]).read_text(), ns)
    return str(ns["VERSION"]), dict(ns["HASHES"])


def verify_ejs_tree(pkg: Path, hashes: dict) -> None:
    for script, key in (("lib.min.js", "yt.solver.lib.min.js"), ("core.min.js", "yt.solver.core.min.js")):
        digest = hashlib.sha3_512((pkg / "yt" / "solver" / script).read_bytes()).hexdigest()
        if digest != hashes[key]:
            raise SystemExit(f"error: EJS {script} does not match the hash yt-dlp pins")


def sync_ejs(cfg: dict) -> tuple[str | None, str]:
    """Make third_party/yt-dlp-ejs match the EJS version the checked-out yt-dlp expects."""
    version, hashes = ejs_expected(cfg)
    ejs_dir = ROOT / cfg["ejs"]["dir"]
    lock_path = ROOT / cfg["ejs"]["lock_file"]
    old = json.loads(lock_path.read_text())["version"] if lock_path.is_file() else None
    if old == version and (ejs_dir / "yt_dlp_ejs").is_dir():
        verify_ejs_tree(ejs_dir / "yt_dlp_ejs", hashes)
        return old, version

    with urllib.request.urlopen(cfg["ejs"]["pypi"].format(version=version), timeout=60) as resp:
        release = json.load(resp)
    wheel = next(u for u in release["urls"] if u["filename"].endswith("-py3-none-any.whl"))
    with urllib.request.urlopen(wheel["url"], timeout=120) as resp:
        blob = resp.read()
    if hashlib.sha256(blob).hexdigest() != wheel["digests"]["sha256"]:
        raise SystemExit("error: yt-dlp-ejs wheel does not match PyPI's sha256")

    staging = Path(tempfile.mkdtemp(prefix="ejs-"))
    try:
        with zipfile.ZipFile(io.BytesIO(blob)) as zf:
            zf.extractall(staging)
        verify_ejs_tree(staging / "yt_dlp_ejs", hashes)
        if (ejs_dir / "yt_dlp_ejs").exists():
            shutil.rmtree(ejs_dir / "yt_dlp_ejs")
        ejs_dir.mkdir(parents=True, exist_ok=True)
        shutil.copytree(staging / "yt_dlp_ejs", ejs_dir / "yt_dlp_ejs",
                        ignore=shutil.ignore_patterns("__pycache__"))
        for lic in staging.glob("*.dist-info/licenses/LICENSE*"):
            shutil.copy(lic, ejs_dir / "LICENSE")
    finally:
        shutil.rmtree(staging, ignore_errors=True)
    lock_path.write_text(json.dumps({
        "version": version,
        "wheel": wheel["filename"],
        "url": wheel["url"],
        "sha256": wheel["digests"]["sha256"],
    }, indent=2) + "\n")
    print(f"yt-dlp-ejs {old} -> {version}")
    return old, version


# endregion

# region report


def generated_size() -> int:
    """Bytes of the package that would ship, built with the real trim."""
    out = Path(tempfile.mkdtemp(prefix="ytdlp-trim-"))
    try:
        subprocess.run([sys.executable, str(ROOT / "tools" / "trim_ytdlp.py"), "--out", str(out)],
                       check=True, capture_output=True, text=True)
        return sum(p.stat().st_size for p in out.rglob("*") if p.is_file())
    finally:
        shutil.rmtree(out, ignore_errors=True)


def signature(rev: str, path: str, symbol: str) -> str | None:
    """`(self, stdin, /)`-style signature of Class.method or function at [rev], or None."""
    source = git("show", f"{rev}:{path}", check=False)
    if not source:
        return None
    node: ast.AST = ast.parse(source)
    for part in symbol.split("."):
        node = next(
            (n for n in getattr(node, "body", [])
             if isinstance(n, (ast.ClassDef, ast.FunctionDef, ast.AsyncFunctionDef)) and n.name == part),
            None,
        )
        if node is None:
            return None
    if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
        return f"({ast.unparse(node.args)})"
    return "class"


def changelog_excerpt(cfg: dict, old: str, new: str) -> str:
    text = (REPO / cfg["upstream"]["changelog"]).read_text(encoding="utf-8")
    start = text.find(f"### {new}")
    if start < 0:
        return "_No changelog section found._"
    end = text.find(f"### {old}", start + 1) if old != new else text.find("\n### ", start + 1)
    section = text[start:end if end > 0 else len(text)].strip()
    return section if len(section) < 20_000 else section[:20_000] + "\n\n…(truncated)"


def previous_header() -> dict:
    if not REPORT.is_file():
        return {}
    match = HEADER_RE.search(REPORT.read_text(encoding="utf-8"))
    if not match:
        return {}
    return dict(kv.split("=", 1) for kv in match.group("fields").split() if "=" in kv)


def shim_paths(cfg: dict) -> list[str]:
    """Source files behind dotted [[shim]] targets such as yt_dlp.extractor.openload.X."""
    paths = []
    for shim in cfg.get("shim", []):
        for target in shim.get("targets", []):
            parts = target.split(".")
            if parts[0] != "yt_dlp":
                continue
            for end in range(len(parts), 0, -1):
                candidate = "/".join(parts[:end]) + ".py"
                if (REPO / candidate).is_file():
                    paths.append(candidate)
                    break
    return sorted(set(paths))


def write_report(cfg: dict, old: str, new: str, ejs_old: str | None, ejs_new: str) -> None:
    prev = previous_header()
    size = generated_size()
    old_size = int(prev["generated_bytes"]) if prev.get("generated_bytes", "").isdigit() else None
    baseline = old == new

    def commits(paths: list[str]) -> list[str]:
        if baseline:
            return []
        out = git("log", "--oneline", "--no-merges", f"{old}..{new}", "--", *paths, check=False)
        return [line for line in out.splitlines() if line]

    lines = [
        f"<!-- delta: from={old} to={new} generated_bytes={size} ejs={ejs_new} -->",
        "# yt-dlp upstream delta",
        "",
        "Generated by `tools/sync_ytdlp.py` from `ytdlp/android_deltas.toml`. Review every",
        "section that is not empty before merging a bump.",
        "",
        f"- **Release:** {old} → {new}" + (" (baseline, no bump)" if baseline else ""),
        f"- **yt-dlp-ejs:** {ejs_old or 'none'} → {ejs_new}",
        f"- **Packaged size:** {size:,} bytes"
        + (f" ({size - old_size:+,} vs previous report)" if old_size is not None else ""),
        "",
    ]

    lines += ["## Internal APIs the app depends on", ""]
    for api in cfg.get("internal_api", []):
        before = signature(old, api["path"], api["symbol"])
        after = signature(new, api["path"], api["symbol"])
        if after is None:
            status = "**MISSING in new release**"
        elif before != after and not baseline:
            status = f"**CHANGED** `{before}` → `{after}`"
        else:
            status = f"unchanged `{after}`"
        lines.append(f"- `{api['path']}` `{api['symbol']}` ({api['used_by']}): {status}")
    lines.append("")

    key_path = cfg["upstream"].get("signing_key")
    if key_path:
        before = git("show", f"{old}:{key_path}", check=False)
        after = git("show", f"{new}:{key_path}", check=False)
        if not after:
            status = "**MISSING in new release** (the in-app updater cannot verify releases)"
        elif before != after and not baseline:
            status = ("**CHANGED**: the bundled key the in-app updater trusts changes with this "
                      "bump. Confirm the new key on yt-dlp's release page before merging.")
        else:
            status = "unchanged"
        lines += ["## Release signing key", "", f"- `{key_path}`: {status}", ""]

    sections = [
        ("Shimmed modules", shim_paths(cfg)),
        ("Plugin APIs", [p["api"] for p in cfg.get("plugin", [])]),
        ("Internal API files", sorted({a["path"] for a in cfg.get("internal_api", [])})),
        ("Dropped paths", cfg.get("drop", {}).get("files", []) + cfg.get("drop", {}).get("dirs", [])),
        ("Watched areas", cfg.get("watch", {}).get("paths", [])),
    ]
    lines += ["## Upstream commits touching declared paths", ""]
    if baseline:
        lines += ["_Baseline report: no range to compare._", ""]
    for title, paths in sections:
        if not paths:
            continue
        found = commits(paths)
        lines.append(f"### {title}")
        lines.append("")
        lines += [f"- `{p}`" for p in paths]
        lines.append("")
        if not baseline:
            lines += [f"    {c}" for c in found] or ["    (no commits)"]
            lines.append("")

    lines += ["## Upstream changelog", "", changelog_excerpt(cfg, old, new), ""]
    REPORT.write_text("\n".join(lines), encoding="utf-8")
    print(f"Wrote {REPORT.relative_to(ROOT)}")


# endregion


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--ensure", action="store_true", help="build-time: check out the pinned tag only")
    mode.add_argument("--tag", help="bump to this release tag")
    mode.add_argument("--latest", action="store_true", help="bump to the newest release")
    mode.add_argument("--report", action="store_true", help="rewrite the report for the current pin")
    args = parser.parse_args()

    cfg = deltas()
    ensure_clone(cfg["upstream"]["repo"])
    pinned = read_pin(cfg)

    if args.ensure:
        want = (
            os.environ.get("S2A_YTDLP_TAG", "").strip().lstrip("v")
            or (latest_tag() if os.environ.get("S2A_YTDLP_LATEST", "").strip() in ("1", "true", "yes") else "")
            or pinned
            or latest_tag()
        )
        if current_tag() != want:
            checkout(want)
        else:
            print(f"yt-dlp already at {want}")
        return 0

    if args.report:
        if not pinned:
            raise SystemExit("error: no pin to report on")
        prev = previous_header()
        # Re-describe the same bump if the last report was for this pin; else a baseline.
        old = prev.get("from", pinned) if prev.get("to") == pinned else pinned
        write_report(cfg, old, pinned, prev.get("ejs"), ejs_expected(cfg)[0])
        return 0

    new = (args.tag or "").lstrip("v") or (latest_tag() if args.latest else pinned)
    if not new:
        raise SystemExit("error: no pin and no --tag/--latest given")
    old = pinned or new
    checkout(new)
    pin_file(cfg).write_text(new + "\n", encoding="utf-8")
    ejs_old, ejs_new = sync_ejs(cfg)
    write_report(cfg, old, new, ejs_old, ejs_new)
    print(f"Pinned yt-dlp {new}. Run ./gradlew :ytdlp:check before committing.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
