"""YouTube JS-challenge provider backed by Android's JavaScriptSandbox (V8).

yt-dlp solves YouTube's n/sig challenges by running the EJS solver scripts on an external
JS runtime (Deno, Node, Bun, QuickJS). Shipping one of those would cost megabytes; every
Android 14+ device already has V8 in the WebView's isolated process, exposed through
androidx.javascriptengine. Kotlin hands this module a bridge object; EJS does everything
else (script loading, hash verification, request batching, response parsing). When the
WebView provider lacks JavaScriptSandbox (some de-Googled ROMs), Kotlin falls back to a
hidden WebView; the script contract is the same.

Internal-API touchpoints (listed in ytdlp/android_deltas.toml): EJSBaseJCP.is_available
and EJSBaseJCP._run_js_runtime.
"""
from __future__ import annotations

from typing import Any, Optional

from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP
from yt_dlp.extractor.youtube.jsc.provider import (
    JsChallengeProvider,
    JsChallengeProviderError,
    JsChallengeRequest,
    register_preference,
    register_provider,
)

# Kotlin JsSandboxBridge: isAvailable() -> bool, evaluate(code: str) -> str.
_runtime: Optional[Any] = None

# EJS ends its script with console.log(JSON.stringify(...)) because CLI runtimes return
# output on stdout. The sandbox has no console and returns the script's completion value
# instead, so capture the last log call and return it.
#
# The script runs inside a function so its top-level declarations are local: one isolate
# can then be reused across solves (no "Identifier has already been declared"), which keeps
# V8 warm instead of paying isolate startup for every challenge batch.
_PRELUDE = (
    "(function(){\n"
    "var __s2aOut = '';\n"
    "var console = {\n"
    "  log: function () { __s2aOut = Array.prototype.map.call(arguments, String).join(' '); },\n"
    "  info: function () {}, warn: function () {}, error: function () {}, debug: function () {},\n"
    "};\n"
)
_EPILOGUE = "\n;return __s2aOut;\n})()"


def set_runtime(runtime: Any) -> None:
    """Called once from Kotlin after the interpreter starts."""
    global _runtime
    _runtime = runtime


def runtime_available() -> bool:
    if _runtime is None:
        return False
    try:
        return bool(_runtime.isAvailable())
    except Exception:
        return False


def wrap_script(stdin: str) -> str:
    return _PRELUDE + stdin + _EPILOGUE


@register_provider
class AndroidSandboxJCP(EJSBaseJCP):
    PROVIDER_NAME = "android-jssandbox"
    PROVIDER_VERSION = "1.0.0"
    BUG_REPORT_LOCATION = "https://github.com/gabefair/Share-2-Archive-Today/issues"
    JS_RUNTIME_NAME = "android-jssandbox"

    def is_available(self) -> bool:
        # EJSBaseJCP checks for a CLI runtime on PATH; the sandbox is not one.
        return self._available and runtime_available()

    def _run_js_runtime(self, stdin: str, /) -> str:
        runtime = _runtime
        if runtime is None:
            raise JsChallengeProviderError("JavaScriptSandbox is not available", expected=True)
        try:
            out = runtime.evaluate(wrap_script(stdin))
        except Exception as e:
            raise JsChallengeProviderError(f"JavaScriptSandbox evaluation failed: {e}") from e
        text = str(out) if out is not None else ""
        if not text:
            raise JsChallengeProviderError("JavaScriptSandbox returned no output")
        return text


@register_preference(AndroidSandboxJCP)
def _preference(provider: JsChallengeProvider, requests: list[JsChallengeRequest]) -> int:
    # Above every CLI runtime: none of them can run inside the app sandbox.
    return 2000
