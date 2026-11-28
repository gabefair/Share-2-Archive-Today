"""Runtime yt-dlp updates: stage, activate, and roll back an upstream release.

YouTube changes break extraction every few weeks; yt-dlp ships fixes within days, but an
F-Droid build can lag for weeks. Kotlin's YtDlpUpdater downloads the official release zipapp,
checks its SHA-256 against SHA2-256SUMS and the OpenPGP signature on that file against the
yt-dlp signing key bundled from the pinned submodule, then hands the files to this module.

Layout under the updates root (app-private storage):

    <root>/active.json          {"version": ..., "dir": ..., "ejs_version": ...}
    <root>/rejected.json        versions that failed to import on this device
    <root>/<version>/yt_dlp/    extracted from the zipapp
    <root>/<version>/yt_dlp_ejs/  the EJS solver that release pins (hash-checked)

activate() must run before anything imports yt_dlp. Android deltas are runtime shims
(android_shims), so they apply to an updated release exactly as to the bundled one.
"""
from __future__ import annotations

import ast
import hashlib
import importlib
import json
import os
import shutil
import sys
import zipfile
from typing import Optional

_ACTIVE = "active.json"
_REJECTED = "rejected.json"
_EJS_INFO = "yt_dlp/extractor/youtube/jsc/_builtin/vendor/_info.py"

# Modules that hold references into yt_dlp and must be re-imported after a swap.
_DEPENDENT_MODULES = (
    "ytdlp_bridge", "android_jsc", "android_net", "android_pot", "android_webview",
)

_active_dir: Optional[str] = None


class UpdateError(Exception):
    pass


def version_tuple(version: str) -> tuple:
    out = []
    for part in str(version).split("."):
        try:
            out.append(int(part))
        except ValueError:
            out.append(0)
    return tuple(out)


def _read_json(path: str, default):
    try:
        with open(path, encoding="utf-8") as handle:
            return json.load(handle)
    except (OSError, ValueError):
        return default


def _write_json(path: str, value) -> None:
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as handle:
        json.dump(value, handle)
    os.replace(tmp, path)


def _rejected(root: str) -> list:
    return list(_read_json(os.path.join(root, _REJECTED), []))


def active_version(root: str) -> Optional[str]:
    state = _read_json(os.path.join(root, _ACTIVE), None)
    return state.get("version") if isinstance(state, dict) else None


def activate(root: str) -> Optional[str]:
    """Put the staged release first on sys.path. Returns its version, or None for bundled."""
    global _active_dir
    state = _read_json(os.path.join(root, _ACTIVE), None)
    if not isinstance(state, dict):
        return None
    version = state.get("version")
    path = state.get("dir")
    if not version or not path or version in _rejected(root):
        return None
    if not os.path.isfile(os.path.join(path, "yt_dlp", "version.py")):
        return None
    if path not in sys.path:
        sys.path.insert(0, path)
    # The directory may have been written after finders cached their listings.
    importlib.invalidate_caches()
    _active_dir = path
    return version


def purge_modules() -> None:
    """Forget every imported yt-dlp module so the next import loads from the new path."""
    for name in list(sys.modules):
        if (name == "yt_dlp" or name.startswith("yt_dlp.")
                or name == "yt_dlp_ejs" or name.startswith("yt_dlp_ejs.")
                or name in _DEPENDENT_MODULES):
            del sys.modules[name]


def reject_active(root: str) -> Optional[str]:
    """Mark the active release unusable on this device and fall back to the bundled one."""
    global _active_dir
    version = active_version(root)
    if version:
        rejected = _rejected(root)
        if version not in rejected:
            rejected.append(version)
            _write_json(os.path.join(root, _REJECTED), rejected)
    try:
        os.remove(os.path.join(root, _ACTIVE))
    except OSError:
        pass
    if _active_dir and _active_dir in sys.path:
        sys.path.remove(_active_dir)
    _active_dir = None
    purge_modules()
    return version


def reset(root: str) -> None:
    """Delete every staged release and return to the bundled yt-dlp."""
    global _active_dir
    if _active_dir and _active_dir in sys.path:
        sys.path.remove(_active_dir)
    _active_dir = None
    shutil.rmtree(root, ignore_errors=True)
    os.makedirs(root, exist_ok=True)
    purge_modules()


def _ejs_info(source: str) -> dict:
    """VERSION and HASHES from yt-dlp's EJS _info.py, without executing release code."""
    tree = ast.parse(source)
    found: dict = {}
    for node in tree.body:
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
            name = node.targets[0].id
            if name in ("VERSION", "HASHES"):
                found[name] = ast.literal_eval(node.value)
    if "VERSION" not in found or "HASHES" not in found:
        raise UpdateError("Release has no EJS version/hash pin")
    return found


def inspect_zipapp(zipapp_path: str) -> str:
    """JSON {version, ejs_version} read from a downloaded release zipapp."""
    with zipfile.ZipFile(zipapp_path) as archive:
        names = set(archive.namelist())
        if "yt_dlp/version.py" not in names or _EJS_INFO not in names:
            raise UpdateError("Not a yt-dlp zipapp")
        version_src = archive.read("yt_dlp/version.py").decode("utf-8")
        info = _ejs_info(archive.read(_EJS_INFO).decode("utf-8"))
    version = None
    for node in ast.parse(version_src).body:
        if isinstance(node, ast.Assign) and any(
                isinstance(t, ast.Name) and t.id == "__version__" for t in node.targets):
            version = ast.literal_eval(node.value)
    if not version:
        raise UpdateError("Release zipapp has no __version__")
    return json.dumps({"version": version, "ejs_version": info["VERSION"]})


def _extract_package(archive: zipfile.ZipFile, prefix: str, dest: str) -> int:
    count = 0
    root = os.path.realpath(dest)
    for member in archive.infolist():
        if not member.filename.startswith(prefix) or member.is_dir():
            continue
        target = os.path.realpath(os.path.join(dest, member.filename))
        if not target.startswith(root + os.sep):
            raise UpdateError(f"Unsafe path in archive: {member.filename}")
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with archive.open(member) as src, open(target, "wb") as out:
            shutil.copyfileobj(src, out)
        count += 1
    return count


def install(root: str, zipapp_path: str, ejs_wheel_path: str) -> str:
    """Stage a verified release and make it the active one for the next activate().

    The zipapp's integrity is checked by Kotlin (signed SHA2-256SUMS). The EJS wheel comes
    from PyPI; its solver scripts must match the SHA3-512 hashes pinned by the new yt-dlp
    release itself, exactly as yt-dlp checks them before running them.
    """
    os.makedirs(root, exist_ok=True)
    meta = json.loads(inspect_zipapp(zipapp_path))
    version = meta["version"]
    with zipfile.ZipFile(zipapp_path) as archive:
        info = _ejs_info(archive.read(_EJS_INFO).decode("utf-8"))

    final_dir = os.path.join(root, version)
    staging = final_dir + ".staging"
    shutil.rmtree(staging, ignore_errors=True)
    os.makedirs(staging)
    try:
        with zipfile.ZipFile(zipapp_path) as archive:
            if _extract_package(archive, "yt_dlp/", staging) == 0:
                raise UpdateError("Release zipapp contains no yt_dlp package")
        with zipfile.ZipFile(ejs_wheel_path) as wheel:
            for script, key in (("lib.min.js", "yt.solver.lib.min.js"),
                                ("core.min.js", "yt.solver.core.min.js")):
                data = wheel.read(f"yt_dlp_ejs/yt/solver/{script}")
                if hashlib.sha3_512(data).hexdigest() != info["HASHES"].get(key):
                    raise UpdateError(f"EJS {script} does not match the hash yt-dlp {version} pins")
            if _extract_package(wheel, "yt_dlp_ejs/", staging) == 0:
                raise UpdateError("EJS wheel contains no yt_dlp_ejs package")
        shutil.rmtree(final_dir, ignore_errors=True)
        os.replace(staging, final_dir)
    except Exception:
        shutil.rmtree(staging, ignore_errors=True)
        raise

    rejected = [v for v in _rejected(root) if v != version]
    _write_json(os.path.join(root, _REJECTED), rejected)
    _write_json(os.path.join(root, _ACTIVE), {
        "version": version, "dir": final_dir, "ejs_version": info["VERSION"],
    })
    # Older staged releases are no longer reachable.
    for name in os.listdir(root):
        path = os.path.join(root, name)
        if os.path.isdir(path) and path != final_dir:
            shutil.rmtree(path, ignore_errors=True)
    return version
