"""yt-dlp RequestHandler backed by Android's HttpEngine (the platform's Cronet stack).

Cronet is Chrome's network stack, so extraction requests present a Chrome TLS/HTTP2
fingerprint rather than Python's OpenSSL one, share the connection pool and DNS cache with
the native media transfer, and get HTTP/2 and HTTP/3. The handler is registered as an
impersonation target ("chrome:android"), which is what yt-dlp asks for when an extractor
needs a browser-like client.

Redirects and cookies are handled here, not by Cronet, so yt-dlp's redirect semantics and
its cookie jar stay authoritative (Set-Cookie on an intermediate redirect is not lost).

Anything Cronet cannot honour is reported as UnsupportedRequest, and yt-dlp's director then
falls back to its bundled urllib handler: proxies, a source address, disabled TLS
verification, client certificates, legacy SSL renegotiation, non-HTTP schemes.
"""
from __future__ import annotations

import email.message
import io
import json
import urllib.parse
import urllib.request
from typing import Any, Optional

from yt_dlp.networking._helper import get_redirect_method
from yt_dlp.networking.common import Features, Response, register_preference, register_rh
from yt_dlp.networking.exceptions import (
    CertificateVerifyError,
    HTTPError,
    SSLError,
    TransportError,
    UnsupportedRequest,
)
from yt_dlp.networking.impersonate import ImpersonateRequestHandler, ImpersonateTarget

# Kotlin HttpEngineBridge: isAvailable() -> bool,
# open(method, url, headers_json, body: bytes|None, timeout_ms) -> call with
# getStatus(), getReason(), getUrl(), getHeadersJson(), read(n) -> bytes (empty at EOF), close().
_bridge: Optional[Any] = None

MAX_REDIRECTS = 20
READ_CHUNK = 256 * 1024
# Cronet negotiates and decodes content encoding itself.
_DROP_REQUEST_HEADERS = {"accept-encoding", "connection", "host", "content-length"}


def _asks_for_identity(name: str, value: str) -> bool:
    """yt-dlp's downloader sends Accept-Encoding: identity and checks Content-Length."""
    return name.lower() == "accept-encoding" and str(value).strip().lower() == "identity"


def _length_may_be_compressed(pairs: list) -> bool:
    """Whether Content-Length may count the compressed body rather than the bytes read.

    HttpEngine advertises gzip/br even when the request asks for identity, decodes the
    body, and strips Content-Encoding from the headers it returns. YouTube's timedtext
    subtitles then arrive as 35 KB of VTT under "Content-Length: 7829", which yt-dlp
    reports as "Downloaded N bytes, expected M". Servers compress text, not media.
    """
    ctype = next((str(v) for k, v in pairs if k.lower() == "content-type"), "").lower()
    return not ctype.startswith(("video/", "audio/", "image/"))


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


class _HeaderItems:
    """Header pairs that keep duplicates (several Set-Cookie lines) for Response()."""

    def __init__(self, pairs: list):
        self._pairs = pairs

    def items(self):
        return list(self._pairs)


class _CallReader(io.RawIOBase):
    def __init__(self, call: Any):
        self._call = call
        self._eof = False

    def readable(self) -> bool:
        return True

    def readinto(self, buffer) -> int:
        if self._eof:
            return 0
        chunk = bytes(self._call.read(min(len(buffer), READ_CHUNK)))
        if not chunk:
            self._eof = True
            return 0
        n = len(chunk)
        buffer[:n] = chunk
        return n

    def close(self) -> None:
        if not self.closed:
            try:
                self._call.close()
            except Exception:
                pass
        super().close()


class _CookieResponse:
    """The minimal urllib response surface http.cookiejar.extract_cookies() reads."""

    def __init__(self, pairs: list):
        self._msg = email.message.Message()
        for name, value in pairs:
            self._msg[name] = value

    def info(self):
        return self._msg


def cleartext_allowed(url: str) -> bool:
    """False for plain-HTTP URLs the platform network stack would refuse."""
    parts = urllib.parse.urlparse(url or "")
    return parts.scheme.lower() != "http" or _cleartext_permitted(parts.hostname or "")


def _cleartext_permitted(host: str) -> bool:
    check = getattr(_bridge, "cleartextPermitted", None)
    if check is None:
        return True
    try:
        return bool(check(host))
    except Exception:
        return False


def _body_bytes(data) -> Optional[bytes]:
    if data is None:
        return None
    if isinstance(data, (bytes, bytearray)):
        return bytes(data)
    if hasattr(data, "read"):
        return data.read()
    return b"".join(data)


def _map_error(e: Exception) -> Exception:
    text = str(e)
    if "ERR_CERT" in text:
        return CertificateVerifyError(cause=e)
    if "ERR_SSL" in text:
        return SSLError(cause=e)
    return TransportError(cause=e)


@register_rh
class AndroidHttpEngineRH(ImpersonateRequestHandler):
    RH_NAME = "android-httpengine"
    _SUPPORTED_URL_SCHEMES = ("http", "https")
    # No proxy support: a configured proxy routes the request to urllib.
    _SUPPORTED_PROXY_SCHEMES = ()
    _SUPPORTED_FEATURES = (Features.NO_PROXY,)
    _SUPPORTED_IMPERSONATE_TARGET_MAP = {
        ImpersonateTarget("chrome", None, "android", None): "chrome",
    }

    def _check_extensions(self, extensions):
        super()._check_extensions(extensions)
        extensions.pop("impersonate", None)
        extensions.pop("cookiejar", None)
        extensions.pop("timeout", None)
        extensions.pop("keep_header_casing", None)
        if not extensions.get("legacy_ssl"):
            extensions.pop("legacy_ssl", None)

    def _validate(self, request):
        if not available():
            raise UnsupportedRequest("HttpEngine bridge is not available")
        if self.source_address:
            raise UnsupportedRequest("HttpEngine cannot bind a source address")
        if not self.verify:
            raise UnsupportedRequest("HttpEngine cannot disable TLS verification")
        if self._client_cert:
            raise UnsupportedRequest("HttpEngine does not support client certificates")
        if self.legacy_ssl_support:
            raise UnsupportedRequest("HttpEngine does not support legacy SSL renegotiation")
        super()._validate(request)
        parts = urllib.parse.urlparse(request.url)
        if parts.scheme.lower() == "http" and not _cleartext_permitted(parts.hostname or ""):
            raise UnsupportedRequest("cleartext HTTP is not permitted for HttpEngine on this host")

    def _request_headers(self, request) -> dict:
        if self._get_request_target(request) is not None:
            headers = self._get_impersonate_headers(request)
        else:
            headers = self._get_headers(request)
        return {k: v for k, v in headers.items()
                if k.lower() not in _DROP_REQUEST_HEADERS or _asks_for_identity(k, v)}

    def _send(self, request):
        cookiejar = self._get_cookiejar(request)
        timeout_ms = int(self._calculate_timeout(request) * 1000)
        method = request.method
        url = request.url
        body = _body_bytes(request.data)
        headers = self._request_headers(request)
        wants_identity = any(_asks_for_identity(k, v) for k, v in headers.items())
        explicit_cookie = next((v for k, v in headers.items() if k.lower() == "cookie"), None)

        for hop in range(MAX_REDIRECTS + 1):
            send_headers = {k: v for k, v in headers.items() if k.lower() != "cookie"}
            jar_cookie = cookiejar.get_cookie_header(url)
            cookie = "; ".join(c for c in (explicit_cookie, jar_cookie) if c)
            if cookie:
                send_headers["Cookie"] = cookie
            try:
                call = _bridge.open(method, url, json.dumps(send_headers), body, timeout_ms)
                status = int(call.getStatus())
                pairs = [tuple(p) for p in json.loads(str(call.getHeadersJson()))]
                reason = call.getReason()
            except Exception as e:
                raise _map_error(e) from e

            cookiejar.extract_cookies(_CookieResponse(pairs), urllib.request.Request(url))

            location = next((v for k, v in pairs if k.lower() == "location"), None)
            if status in (301, 302, 303, 307, 308) and location:
                try:
                    call.close()
                except Exception:
                    pass
                if hop == MAX_REDIRECTS:
                    response = Response(io.BytesIO(b""), url, _HeaderItems(pairs), status, reason)
                    raise HTTPError(response, redirect_loop=True)
                new_method = get_redirect_method(method, status)
                if new_method != method:
                    body = None
                    headers = {k: v for k, v in headers.items()
                               if k.lower() not in ("content-type", "content-length")}
                method = new_method
                url = urllib.parse.urljoin(url, location)
                continue

            if any(k.lower() == "content-encoding" for k, _ in pairs):
                # Cronet already decoded the body; the declared length no longer applies.
                pairs = [(k, v) for k, v in pairs if k.lower() not in ("content-encoding", "content-length")]
            elif wants_identity and _length_may_be_compressed(pairs):
                # Truncation is still caught: Chromium checks the length on the wire.
                pairs = [(k, v) for k, v in pairs if k.lower() != "content-length"]
            response = Response(
                io.BufferedReader(_CallReader(call), READ_CHUNK),
                str(call.getUrl() or url),
                _HeaderItems(pairs),
                status,
                str(reason) if reason else None,
            )
            if not 200 <= status < 300:
                raise HTTPError(response, redirect_loop=False)
            return response

        raise TransportError("redirect handling fell through")


@register_preference(AndroidHttpEngineRH)
def _httpengine_preference(rh, request):
    # Above requests (100) and urllib (0); impersonation adds a further 1000.
    return 500
