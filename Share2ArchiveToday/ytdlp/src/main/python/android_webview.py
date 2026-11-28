"""PhantomJS replacement backed by a headless Android WebView.

A few extractors (iqiyi, pornhub, douyu) hand JavaScript to yt-dlp's PhantomJSwrapper, which
spawns a phantomjs binary. There is no process spawning under Chaquopy, but the device has a
full browser engine: Kotlin's HeadlessBrowser runs the script in a WebView page instead.

The wrapper keeps PhantomJSwrapper's public surface (get / execute) and emulates the parts of
the PhantomJS page API those extractors use: page.evaluate, page.content, saveAndExit(),
phantom.exit() and console.log capture.
"""
from __future__ import annotations

import json
import urllib.parse
from typing import Any, Optional

from yt_dlp.utils import ExtractorError, format_field

# Kotlin HeadlessBrowser: isAvailable() -> bool, evaluate(code, timeout_ms) -> str,
# renderPage(url, html, user_agent, cookies_json, jscode, timeout_ms) -> str (JSON).
_bridge: Optional[Any] = None

# execute(): PhantomJS prints with console.log and ends with phantom.exit(). The script runs
# in a function scope so its top-level declarations do not leak between calls.
_EXECUTE_PRELUDE = (
    "(function(){\n"
    "var __s2aLog = [];\n"
    "var console = {\n"
    "  log: function () { __s2aLog.push(Array.prototype.map.call(arguments, String).join(' ')); },\n"
    "  info: function () {}, warn: function () {}, error: function () {}, debug: function () {},\n"
    "};\n"
    "var phantom = { exit: function () {}, addCookie: function () {}, cookies: [] };\n"
)
_EXECUTE_EPILOGUE = "\n;return __s2aLog.join('\\n');\n})()"


def set_bridge(bridge: Any) -> None:
    global _bridge
    _bridge = bridge


def available() -> bool:
    if _bridge is None:
        return False
    try:
        return bool(_bridge.isAvailable())
    except Exception:
        return False


def wrap_execute(jscode: str) -> str:
    return _EXECUTE_PRELUDE + jscode + _EXECUTE_EPILOGUE


def _cookies_for(cookiejar, url: str) -> list:
    host = (urllib.parse.urlparse(url).hostname or "").lower()
    out = []
    for cookie in cookiejar:
        domain = (cookie.domain or "").lstrip(".").lower()
        if domain and (host == domain or host.endswith("." + domain)):
            out.append({
                "name": cookie.name,
                "value": cookie.value or "",
                "domain": cookie.domain,
                "path": cookie.path or "/",
                "secure": bool(cookie.secure),
            })
    return out


class WebViewPhantomJSwrapper:
    """Drop-in for yt_dlp.extractor.openload.PhantomJSwrapper."""

    INSTALL_HINT = "Update Android System WebView"

    def __init__(self, extractor, required_version=None, timeout=10000):
        if not available():
            raise ExtractorError(
                f"This site needs a JavaScript browser engine, but the WebView could not be "
                f"started. {self.INSTALL_HINT}", expected=True)
        self.extractor = extractor
        self.options = {"timeout": timeout}

    def execute(self, jscode, video_id=None, *, note="Executing JS"):
        """Execute JS and return what it printed with console.log."""
        self.extractor.to_screen(f'{format_field(video_id, None, "%s: ")}{note}')
        try:
            out = _bridge.evaluate(wrap_execute(jscode), int(self.options["timeout"]))
        except Exception as e:
            raise ExtractorError(f"{note} failed: {e}", cause=e)
        return "" if out is None else str(out)

    def get(self, url, html=None, video_id=None, note=None, note2="Executing JS on webpage",
            headers={}, jscode="saveAndExit();"):
        """Load [html] (or download [url]) in a WebView, run [jscode] when loaded.

        Returns (page HTML after scripts ran, console output), and copies the page's cookies
        back into yt-dlp's cookie jar, as PhantomJS does.
        """
        if "saveAndExit();" not in jscode:
            raise ExtractorError("`saveAndExit();` not found in `jscode`")
        if not html:
            html = self.extractor._download_webpage(url, video_id, note=note, headers=headers)
        user_agent = headers.get("User-Agent") or self.extractor.get_param("http_headers")["User-Agent"]
        cookies = _cookies_for(self.extractor.cookiejar, url)

        self.extractor.to_screen(f'{format_field(video_id, None, "%s: ")}{note2}')
        try:
            raw = _bridge.renderPage(
                url, html, user_agent, json.dumps(cookies), jscode, int(self.options["timeout"]))
        except Exception as e:
            raise ExtractorError(f"{note2} failed: {e}", cause=e)
        result = json.loads(str(raw))

        host = urllib.parse.urlparse(url).hostname or ""
        for cookie in result.get("cookies") or []:
            name = cookie.get("name")
            if name:
                self.extractor._set_cookie(
                    cookie.get("domain") or host, name, cookie.get("value") or "",
                    path=cookie.get("path") or "/")
        return result.get("html") or "", result.get("stdout") or ""
