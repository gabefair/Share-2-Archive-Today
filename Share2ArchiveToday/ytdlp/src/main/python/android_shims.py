"""Android runtime deltas for yt-dlp.

install() runs before yt-dlp is imported (subprocess/pty stubs). patch_ytdlp() runs right
after, against whichever yt-dlp is on sys.path: the bundled build or one installed by the
in-app updater. Every patch asserts that the thing it replaces still exists, so an upstream
rename fails loudly (and the updater rejects that release) instead of silently changing
behaviour on device.
"""
from __future__ import annotations

import os
import sys
import types


class ShimTargetMissing(RuntimeError):
    """An upstream symbol a shim replaces is gone; the shim must be updated."""


def install() -> None:
    """Block real subprocess (Chaquopy SIGSEGV via _posixsubprocess on some devices)."""
    if getattr(sys.modules.get("subprocess"), "_android_stub", False):
        return

    class _StubPopen:
        def __init__(self, *args, **kwargs):
            self.args = args
            self.returncode = 1

        def __enter__(self):
            return self

        def __exit__(self, *args, **kwargs):
            return False

        def communicate(self, *args, **kwargs):
            text = kwargs.get("text") or kwargs.get("encoding")
            empty = "" if text else b""
            return empty, empty

        def kill(self, *args, **kwargs):
            pass

        def wait(self, *args, **kwargs):
            return self.returncode

        @classmethod
        def run(cls, *args, timeout=None, **kwargs):
            text = kwargs.get("text") or kwargs.get("encoding")
            empty = "" if text else b""
            return empty, empty, 1

    # platform._syscmd_file (used by pycryptodome when probing its native .so) calls
    # check_output(["file", …]); there is no `file` binary on Android.
    _FILE_LIE = b"ELF 64-bit LSB executable\n"

    def _check_output(cmd, *args, input=None, timeout=None, **kwargs):
        text = kwargs.get("text") or kwargs.get("encoding")
        if text:
            enc = kwargs.get("encoding") or "utf-8"
            return _FILE_LIE.decode(enc)
        return _FILE_LIE

    def _call(*args, timeout=None, **kwargs):
        return 1

    sub = types.ModuleType("subprocess")
    sub.Popen = _StubPopen
    sub.run = _StubPopen.run
    sub.check_output = _check_output
    sub.call = _call
    sub.PIPE = -1
    sub.STDOUT = -2
    sub.DEVNULL = -3
    sub.CalledProcessError = OSError
    sub.TimeoutExpired = TimeoutError
    sub.STARTUPINFO = type("STARTUPINFO", (), {"dwFlags": 0})
    sub.STARTF_USESHOWWINDOW = 1
    sub._android_stub = True
    sys.modules["subprocess"] = sub

    posix = types.ModuleType("_posixsubprocess")
    posix._android_stub = True
    sys.modules["_posixsubprocess"] = posix

    pty = types.ModuleType("pty")

    def _no_pty(*args, **kwargs):
        raise OSError("pty unavailable on Android")

    pty.openpty = _no_pty
    pty._android_stub = True
    sys.modules["pty"] = pty


def _require(module: types.ModuleType, name: str):
    if not hasattr(module, name):
        raise ShimTargetMissing(f"{module.__name__}.{name} no longer exists upstream")
    return getattr(module, name)


def patch_external_downloaders() -> None:
    """External downloaders (aria2c, curl, wget, ffmpeg) cannot run in the app sandbox.

    The subprocess stub already makes their executable probes fail; this makes the answer
    explicit for every class upstream defines, including ones added after this shim was
    written, so yt-dlp never selects one or plans an ffmpeg merge.
    """
    from yt_dlp.downloader import external

    base = _require(external, "ExternalFD")
    _require(external, "FFmpegFD")
    _require(external, "get_external_downloader")
    _require(external, "list_external_downloaders")

    def _unavailable(cls, path=None):
        return False

    def _cannot_download(cls, info_dict, path=None):
        return False

    def _cannot_merge(cls, info_dict, params):
        return False

    for value in list(vars(external).values()):
        if isinstance(value, type) and issubclass(value, base):
            value.available = classmethod(_unavailable)
            value.can_download = classmethod(_cannot_download)
            if hasattr(value, "can_merge_formats"):
                value.can_merge_formats = classmethod(_cannot_merge)
            value._android_stub = True

    external.get_external_downloader = lambda *args, **kwargs: None
    external.list_external_downloaders = lambda *args, **kwargs: []
    external._android_stub = True


def patch_phantomjs() -> None:
    """Route yt-dlp's PhantomJS wrapper (a handful of extractors) to a headless WebView."""
    from yt_dlp.extractor import openload

    original = _require(openload, "PhantomJSwrapper")
    import android_webview

    replacement = android_webview.WebViewPhantomJSwrapper
    openload.PhantomJSwrapper = replacement
    openload._android_stub = True
    # Extractor modules imported before this point bound the original name at import time.
    for name, module in list(sys.modules.items()):
        if name.startswith("yt_dlp.extractor.") and getattr(module, "PhantomJSwrapper", None) is original:
            module.PhantomJSwrapper = replacement


def patch_ytdlp() -> None:
    """Apply every post-import delta. Raises ShimTargetMissing if upstream moved something."""
    patch_external_downloaders()
    patch_phantomjs()


# Chaquopy loads sitecustomize.py at interpreter startup; also safe to import directly.
if os.name == "posix":
    install()
