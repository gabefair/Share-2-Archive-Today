"""Kotlin-facing bridge around vendored yt-dlp (no ffmpeg postprocessors).

yt-dlp does what only it can do on this device: extraction, format selection, and
archivist sidecars. The byte transfer, AES decryption and remuxing happen in Kotlin
(HttpEngine, javax.crypto, Media3 Mp4Muxer) using the plan returned by resolve().
download() remains as the fallback for protocols the native engine does not handle.
"""
from __future__ import annotations

import copy
import datetime
import json
import os
import time
import urllib.parse
from collections import deque
from typing import Any, Callable, Optional

import android_shims

android_shims.install()

from yt_dlp.YoutubeDL import YoutubeDL
from yt_dlp.utils import GeoRestrictedError
from yt_dlp.version import __version__ as YTDLP_VERSION

android_shims.patch_ytdlp()

# Each registers itself with yt-dlp on import: the JS challenge provider (JavaScriptSandbox),
# the HttpEngine request handler, and the BotGuard PO Token provider.
import android_jsc
import android_net
import android_pot
import android_webview
import extra_extractors

try:
    from yt_dlp.version import RELEASE_GIT_HEAD as YTDLP_GIT_HEAD
except ImportError:  # upstream has moved this around before
    YTDLP_GIT_HEAD = None

MEDIA_EXTS = (
    ".mp4", ".m4a", ".m4v", ".webm", ".mkv", ".mp3", ".opus", ".ogg",
    ".aac", ".flv", ".mov", ".3gp", ".wav", ".ts",
)
SUBTITLE_EXTS = (".vtt", ".srt", ".ass", ".ssa", ".lrc", ".ttml", ".srv1", ".srv2", ".srv3")
THUMBNAIL_EXTS = (".jpg", ".jpeg", ".png", ".webp")

# Set by configure(); yt-dlp otherwise probes $HOME, which is not reliably writable.
_CACHE_DIR: Optional[str] = None
# Netscape cookies.txt written by the in-app challenge / sign-in WebView.
_COOKIE_FILE: Optional[str] = None
# host -> User-Agent of the WebView that passed a site's challenge. Clearance cookies
# (e.g. Cloudflare's cf_clearance) are bound to the browser that earned them.
_SITE_USER_AGENTS: dict = {}

# The user-facing choices, expressed in yt-dlp's own selection language so upstream
# improvements to sorting (codec order, HDR, protocol quality) apply automatically.
# yt-dlp already ranks av01 > vp9.2 > vp9 > hevc > avc at equal quality, which is the
# space-saving order every Android 14+ device can decode.
#
# "+" is safe here: these selections only ever run with download=False or
# skip_download=True, neither of which reaches the ffmpeg merge guard.
#
# User fields are prepended to yt-dlp's defaults, which include "hdr:12". Share and 1080p
# ask for SDR: HDR looks washed out on SDR screens and in messaging apps.
PRESETS: dict = {
    # Long videos to share: the best stream at or under 480p, smallest among equals. The
    # abr cap picks ~70 kbps Opus over 160 kbps, a large saving on long speech videos.
    "share": {"format": "bv*+ba/b",
              "format_sort": ["hdr:sdr", "res:480", "vcodec:av01", "acodec:opus", "abr:96", "+size"]},
    # Share for recipients whose devices lack AV1/Opus (older iPhones, some messengers).
    "share_compat": {"format": "bv*+ba/b",
                     "format_sort": ["hdr:sdr", "res:480", "vcodec:h264", "acodec:aac", "+size"]},
    "hd": {"format": "bv*+ba/b",
           "format_sort": ["hdr:sdr", "res:1080", "fps", "vcodec:av01", "acodec:opus"]},
    # Max fidelity: yt-dlp's default quality-first ordering, plus every audio language.
    "archive": {"format": "bv*+ba/b", "format_sort": []},
    "audio": {"format": "ba/b", "format_sort": ["acodec:opus"]},
}

# Protocols the Kotlin transfer engine implements; anything else falls back to download().
NATIVE_PROTOCOLS = ("https", "http", "m3u8_native", "http_dash_segments")

# Archive captures keep dubbed / alternate-language audio tracks as extra MP4 tracks.
MAX_EXTRA_AUDIO_TRACKS = 8

# A probe's info dict is reused for the transfer when the user picks a preset soon after,
# and every chosen stream is a progressive URL with a signed expiry comfortably in the
# future. Everything else is re-extracted (HLS/DASH URLs are often session-bound).
PROBE_REUSE_SECONDS = 15 * 60
MIN_URL_LIFETIME_SECONDS = 45 * 60
_PROBE_CACHE: dict = {}
_PROBE_CACHE_MAX = 8

# A site extractor failing this way usually means its scraping broke, and the Generic
# extractor may still find the media in the page.
_GENERIC_FALLBACK_HINTS = (
    "unable to extract", "no video formats found", "please report this issue",
    "unable to parse", "could not find",
)
# Failures where Generic would at best repeat the request and at worst archive the wrong
# video (a trailer, an og:video promo) while the real one is behind a wall.
_GENERIC_FALLBACK_BLOCKERS = (
    "sign in", "log in", "login", "logged-in", "private", "age-restricted", "age restricted",
    "confirm your age", "not a bot", "captcha", "geo", "country", "members-only",
    "members only", "premium", "copyright", "removed", "terminated", "unavailable", "drm",
    "http error 401", "http error 403", "http error 429", "cookies",
)


class DownloadCancelled(Exception):
    """Raised from the progress hook when Kotlin signals cancellation."""


def configure(
    cache_dir: Optional[str] = None,
    cookie_file: Optional[str] = None,
    js_runtime: Optional[Any] = None,
    http_engine: Optional[Any] = None,
    po_minter: Optional[Any] = None,
    browser: Optional[Any] = None,
) -> str:
    """Wire storage and the Kotlin bridges. Called from Kotlin after every (re)import."""
    global _CACHE_DIR, _COOKIE_FILE
    if cache_dir:
        os.makedirs(cache_dir, exist_ok=True)
        _CACHE_DIR = cache_dir
    _COOKIE_FILE = cookie_file or None
    android_jsc.set_runtime(js_runtime)
    android_net.set_bridge(http_engine)
    android_pot.set_minter(po_minter)
    android_webview.set_bridge(browser)
    return YTDLP_VERSION


def set_site_user_agents(raw_json: str) -> None:
    global _SITE_USER_AGENTS
    try:
        value = json.loads(raw_json or "{}")
    except ValueError:
        value = {}
    _SITE_USER_AGENTS = {str(k).lower(): str(v) for k, v in value.items() if v}


def _user_agent_for(url: Optional[str]) -> Optional[str]:
    if not url or not _SITE_USER_AGENTS:
        return None
    host = (urllib.parse.urlparse(url).hostname or "").lower()
    for domain, agent in _SITE_USER_AGENTS.items():
        domain = domain.lstrip(".")
        if host == domain or host.endswith("." + domain):
            return agent
    return None


class _BridgeLogger:
    """Captures yt-dlp diagnostics for the log sidecar and forwards them to Kotlin.

    yt-dlp drops warnings entirely when no_warnings is set, and those warnings are
    usually the only clue for "probe worked, download failed" reports.
    """

    # Repeated once-per-request when no impersonation handler matches. Keep the first.
    _SUPPRESS_AFTER_FIRST = (
        "no impersonate target is available",
        "but no impersonate target is available",
    )

    def __init__(self, sink: Optional[Callable[[str, str], None]] = None, keep: int = 4000):
        self.lines: deque = deque(maxlen=keep)
        self._sink = sink
        self._suppressed: set = set()

    def _record(self, level: str, message: Any) -> None:
        text = str(message)
        for needle in self._SUPPRESS_AFTER_FIRST:
            if needle in text:
                if needle in self._suppressed:
                    return
                self._suppressed.add(needle)
                text = f"{text} (further identical warnings suppressed)"
                break
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%H:%M:%S")
        self.lines.append(f"{stamp} {level.upper():7} {text}")
        # Only warnings and errors cross the JNI boundary; yt-dlp routes all of its
        # console chatter through debug(), which would be thousands of calls.
        if self._sink is None or level not in ("warning", "error"):
            return
        try:
            self._sink(level, text)
        except Exception:
            pass

    def debug(self, message: Any) -> None:
        self._record("debug", message)

    def info(self, message: Any) -> None:
        self._record("info", message)

    def warning(self, message: Any, *args: Any, **kwargs: Any) -> None:
        self._record("warning", message)

    def error(self, message: Any, *args: Any, **kwargs: Any) -> None:
        self._record("error", message)


def _filesize(fmt: dict) -> Optional[int]:
    for key in ("filesize", "filesize_approx"):
        value = fmt.get(key)
        if isinstance(value, (int, float)) and value > 0:
            return int(value)
    return None


def _base_opts(url: Optional[str] = None, **extra: Any) -> dict:
    """Shared YoutubeDL options. FOSS: no site/age filtering - every extractor yt-dlp ships."""
    opts: dict = {
        "quiet": True,
        # Keep warnings flowing to the logger; only the console is silenced.
        "no_warnings": False,
        "noplaylist": True,
        # A shared playlist/channel/article resolves to its first video only; without this
        # yt-dlp extracts (or downloads) every entry before _resolve_single picks one.
        "playlist_items": "1",
        "hls_prefer_native": True,
        "socket_timeout": 30,
        # None = do not skip age-restricted / adult extractors or videos.
        "age_limit": None,
        # Archive integrity: a download with holes must fail loudly rather than be
        # published as though it were complete.
        "skip_unavailable_fragments": False,
        # Parallel fragment fetches for native HLS/DASH. Progress hooks may arrive from
        # worker threads; Kotlin notification updates are posted to the main handler.
        "concurrent_fragment_downloads": 4,
    }
    if _CACHE_DIR:
        opts["cachedir"] = _CACHE_DIR
    if _COOKIE_FILE and os.path.isfile(_COOKIE_FILE):
        # yt-dlp reads the jar on start and writes rotated cookies back on close.
        opts["cookiefile"] = _COOKIE_FILE
    agent = _user_agent_for(url)
    if agent:
        opts["http_headers"] = {"User-Agent": agent}
    opts.update(extra)
    return opts


def _generic_fallback_allowed(err: BaseException) -> bool:
    exc_info = getattr(err, "exc_info", None)
    inner = exc_info[1] if exc_info and len(exc_info) > 1 and exc_info[1] is not None else err
    if isinstance(inner, GeoRestrictedError):
        return False
    msg = str(err).lower()
    if str(getattr(inner, "ie", "") or "").lower() == "generic" or "[generic]" in msg:
        return False
    if any(blocker in msg for blocker in _GENERIC_FALLBACK_BLOCKERS):
        return False
    return any(hint in msg for hint in _GENERIC_FALLBACK_HINTS)


def _extract_info(ydl: YoutubeDL, url: str, *, download: bool) -> tuple:
    """Run extract_info; returns (info, fallback) where fallback describes a Generic retry.

    Generic gets a second chance only when the site extractor's scraping broke. A login
    wall, bot check, geo block or removal is reported as such: retrying Generic there adds
    bot pressure and can archive a different video from the same page.
    """
    extra = extra_extractors.match(url)
    if extra is not None:
        # Appended after Generic (which claims every URL), so it is only reached by key.
        ydl.add_info_extractor(extra())
        return ydl.extract_info(url, download=download, ie_key=extra.ie_key()), None
    try:
        info = ydl.extract_info(url, download=download)
    except Exception as site_err:
        if not _generic_fallback_allowed(site_err):
            raise
        try:
            # ie_key, not the force_generic_extractor param: that param is ignored for
            # a top-level URL, and would also force Generic onto embeds Generic finds.
            info = ydl.extract_info(url, download=download, ie_key="Generic")
        except Exception:
            # Prefer the site-specific error (usually more informative).
            raise site_err from None
        return info, {"generic_fallback": True, "site_error": str(site_err)[:500]}
    if _found_nothing(info) and str(info.get("extractor_key") or "").lower() != "generic":
        # Some site extractors (e.g. NPR) only read an API and return an empty playlist
        # when the page's video is an embed they don't handle.
        try:
            generic = ydl.extract_info(url, download=download, ie_key="Generic")
        except Exception:
            return info, None
        if not _found_nothing(generic):
            site = info.get("extractor_key") or info.get("extractor") or "site"
            return generic, {"generic_fallback": True, "site_error": f"{site} extractor found no media"}
    return info, None


def _audio_only(info: dict) -> bool:
    """True when every format is declared audio-only (an unknown vcodec may be video)."""
    formats = info.get("formats") or ([info] if info.get("url") else [])
    return bool(formats) and all(f.get("vcodec") == "none" for f in formats)


def _found_nothing(info: dict) -> bool:
    return info.get("_type") in ("playlist", "multi_video") and not info.get("entries")


def _resolve_single(ydl: YoutubeDL, url: str, *, download: bool) -> tuple:
    """Extract info, descending into the first entry when handed a playlist/channel URL.

    noplaylist does not stop a playlist URL from yielding a playlist result, and a
    playlist result carries no "formats" - which used to surface as "no formats found".
    """
    info, fallback = _extract_info(ydl, url, download=download)
    for _ in range(3):
        is_playlist = info.get("_type") in ("playlist", "multi_video")
        if not is_playlist and info.get("formats"):
            break
        entries = info.get("entries")
        if entries is None:
            break
        if not isinstance(entries, list):
            entries = list(entries)
        first = next((e for e in entries if e), None)
        if first is None:
            break
        if first.get("formats"):
            info = first
            break
        nested = first.get("webpage_url") or first.get("url")
        if not nested:
            info = first
            break
        info, nested_fallback = _extract_info(ydl, nested, download=download)
        fallback = fallback or nested_fallback
    if info.get("_type") in ("playlist", "multi_video"):
        # Matched by YtDlpFailureClassifier; an empty preset list would read as a codec problem.
        raise RuntimeError(f"No playable video found on this page ({info.get('extractor_key') or 'unknown'})")
    return info, fallback


def _url_expiry(url: Optional[str]) -> Optional[int]:
    if not url:
        return None
    query = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
    for key in ("expire", "expires"):
        values = query.get(key)
        if values:
            try:
                return int(values[0])
            except ValueError:
                return None
    return None


def _remember_probe(urls: list, info: dict) -> None:
    entry = (time.monotonic(), copy.deepcopy(info))
    for url in urls:
        if url:
            _PROBE_CACHE[url] = entry
    while len(_PROBE_CACHE) > _PROBE_CACHE_MAX:
        oldest = min(_PROBE_CACHE, key=lambda k: _PROBE_CACHE[k][0])
        del _PROBE_CACHE[oldest]


def _reusable_probe(url: str, format_ids: list, now: Optional[float] = None) -> Optional[dict]:
    entry = _PROBE_CACHE.get(url)
    if entry is None:
        return None
    probed_at, info = entry
    if time.monotonic() - probed_at > PROBE_REUSE_SECONDS:
        return None
    by_id = {str(f.get("format_id")): f for f in info.get("formats") or []}
    wall = time.time() if now is None else now
    for fid in format_ids:
        fmt = by_id.get(fid)
        if fmt is None or str(fmt.get("protocol") or "") not in ("https", "http"):
            return None
        expiry = _url_expiry(fmt.get("url"))
        if expiry is None or expiry - wall < MIN_URL_LIFETIME_SECONDS:
            return None
    return copy.deepcopy(info)


def probe(url: str) -> str:
    """Return JSON: video identity plus the selection yt-dlp makes for each preset."""
    logger = _BridgeLogger()
    opts = _base_opts(url, skip_download=True, logger=logger)
    with YoutubeDL(opts) as ydl:
        info, fallback = _resolve_single(ydl, url, download=False)

    presets = {}
    # Every video preset would pick the same audio file; Archive still adds the sidecars.
    names = ("archive", "audio") if _audio_only(info) else PRESETS
    for name in names:
        choice = select_preset(info, name)
        if choice:
            presets[name] = choice

    webpage_url = info.get("webpage_url") or url
    if not fallback:
        _remember_probe([url, webpage_url], info)

    payload = {
        "id": info.get("id"),
        "title": info.get("title") or "video",
        "duration": info.get("duration"),
        "uploader": info.get("uploader"),
        # Canonical single-video URL. Downloads use this rather than the shared URL so a
        # playlist/channel share is resolved once instead of on every subsequent call.
        "webpage_url": webpage_url,
        "extractor": info.get("extractor_key") or info.get("extractor"),
        "js_challenges": js_challenge_status(),
        "po_tokens": "available" if android_pot.available() else "unavailable",
        "generic_fallback": bool(fallback),
        "presets": presets,
    }
    return json.dumps(payload)


def _audio_family(acodec: Optional[str]) -> str:
    codec = (acodec or "").lower()
    if codec.startswith("opus"):
        return "opus"
    if codec.startswith(("mp4a", "aac")):
        return "aac"
    return codec.split(".")[0]


def _extra_audio_tracks(formats: list, audio: Optional[dict]) -> list:
    """Best audio-only format per additional language, matching the main track's codec.

    [formats] is yt-dlp's sorted list (worst first), so the last match is the best.
    Dynamic-range-compressed variants and DRM streams are skipped.
    """
    if not audio:
        return []
    main_lang = str(audio.get("language") or "").lower()
    if not main_lang:
        # Untagged main track: a tagged copy of the same audio would be duplicated.
        return []
    family = _audio_family(audio.get("acodec"))
    best_same: dict = {}
    best_any: dict = {}
    order: list = []
    for fmt in formats:
        if (fmt.get("vcodec") or "none") != "none" or (fmt.get("acodec") or "none") == "none":
            continue
        lang = str(fmt.get("language") or "").lower()
        if not lang or lang == main_lang or fmt.get("has_drm"):
            continue
        if "drc" in str(fmt.get("format_id") or "").lower():
            continue
        if lang not in best_any:
            order.append(lang)
        best_any[lang] = fmt
        if _audio_family(fmt.get("acodec")) == family:
            best_same[lang] = fmt
    picked = [best_same.get(lang) or best_any[lang] for lang in order]
    return picked[:MAX_EXTRA_AUDIO_TRACKS]


def select_preset(info: dict, preset: str) -> Optional[dict]:
    """What yt-dlp would pick for [preset] from an already-extracted info dict.

    Only the format ids leave this function. The download re-extracts (resolve()) unless
    the probe can be safely reused, since session-bound HLS URLs expire.
    """
    spec = PRESETS[preset]
    params = _base_opts(
        info.get("webpage_url"),
        quiet=True,
        format=spec["format"],
        format_sort=list(spec["format_sort"]),
        logger=_BridgeLogger(),
    )
    fresh = copy.deepcopy(info)
    # The probe already ran yt-dlp's default selection; its result keys survive a re-run
    # whose new pick is a single format, so they must not leak into this preset.
    for key in ("requested_formats", "requested_downloads", "format_id", "format"):
        fresh.pop(key, None)
    try:
        with YoutubeDL(params) as ydl:
            processed = ydl.process_ie_result(fresh, download=False)
    except Exception:
        return None
    formats = processed.get("formats") or []
    by_id = {str(f.get("format_id")): f for f in formats}
    picked = str(processed.get("format_id") or "")
    streams = [by_id[fid] for fid in picked.split("+") if fid in by_id]
    if not streams:
        return None
    video = next((s for s in streams if (s.get("vcodec") or "none") != "none"), None)
    audio = next((s for s in streams if (s.get("acodec") or "none") != "none"), None)
    if preset == "archive" and video is not None and audio is not None and video is not audio:
        streams += _extra_audio_tracks(formats, audio)

    duration = info.get("duration")
    estimated = 0
    for s in streams:
        size = _filesize(s)
        if size is None and s.get("tbr") and duration:
            size = int(float(s["tbr"]) * 1000 / 8 * float(duration))
        if size is None:
            estimated = None
            break
        estimated += size
    audio_streams = [s for s in streams if (s.get("vcodec") or "none") == "none"
                     and (s.get("acodec") or "none") != "none"]
    return {
        "format_ids": [str(s["format_id"]) for s in streams],
        "height": (video or {}).get("height"),
        "fps": (video or {}).get("fps"),
        "vcodec": (video or {}).get("vcodec"),
        "acodec": (audio or {}).get("acodec"),
        "estimated_bytes": estimated,
        "protocols": sorted({str(s.get("protocol") or "") for s in streams}),
        "audio_languages": [s.get("language") for s in audio_streams if s.get("language")],
    }


def resolve(
    url: str,
    format_ids_json: str,
    out_dir: str,
    options_json: str = "{}",
    log_cb: Optional[Any] = None,
) -> str:
    """Produce a TransferPlan immediately before transfer.

    With archive metadata on, yt-dlp writes info.json / description / thumbnail /
    subtitles into [out_dir] here (skip_download=True runs that part of process_info
    without fetching the media). Kotlin then downloads each stream itself.

    options_json keys (besides the sidecar options): sidecars (false on a link refresh,
    so metadata and comments are not fetched again), reuse_probe (false forces a fresh
    extraction, e.g. after a 403).
    """
    os.makedirs(out_dir, exist_ok=True)
    format_ids = [str(x) for x in json.loads(format_ids_json)]
    options = json.loads(options_json or "{}")
    started_at = datetime.datetime.now(datetime.timezone.utc)
    logger = _BridgeLogger(
        sink=(lambda level, text: _call(log_cb, "onLog", level, text)) if log_cb else None
    )
    opts = _base_opts(
        url,
        format="+".join(format_ids),
        outtmpl=os.path.join(out_dir, "media.%(ext)s"),
        skip_download=True,
        logger=logger,
    )
    want_sidecars = bool(options.get("sidecars", True))
    if want_sidecars:
        _apply_sidecar_options(opts, options)

    reuse = (bool(options.get("reuse_probe", True))
             and not (want_sidecars and options.get("include_comments")))
    extraction: dict = {"probe_reused": False, "generic_fallback": False}

    with YoutubeDL(opts) as ydl:
        cached = _reusable_probe(url, format_ids) if reuse else None
        if cached is not None:
            for key in ("requested_formats", "requested_downloads", "requested_subtitles",
                        "format_id", "format"):
                cached.pop(key, None)
            info = ydl.process_ie_result(cached, download=True)
            extraction["probe_reused"] = True
        else:
            info, fallback = _resolve_single(ydl, url, download=True)
            if fallback:
                extraction.update(fallback)
        downloads = info.get("requested_downloads") or [info]
        chosen = downloads[0].get("requested_formats") or [downloads[0]]
        by_id = {str(f.get("format_id")): f for f in info.get("formats") or []}
        streams = []
        for fid in format_ids:
            fmt = next((c for c in chosen if str(c.get("format_id")) == fid), None) or by_id.get(fid)
            if fmt is None:
                raise RuntimeError(f"Requested format {fid} is no longer offered")
            streams.append(_stream_plan(ydl, fmt, info))

    sidecars = _collect_sidecars(out_dir, []) if want_sidecars else []
    if want_sidecars and options.get("archive_metadata") and logger.lines:
        log_path = _write_log(os.path.join(out_dir, "media"), logger.lines)
        if log_path:
            sidecars.append({"path": log_path, "kind": "log"})

    provenance = _provenance(url, info, None, ",".join(format_ids), started_at, [
        {
            "format_id": s["format_id"],
            "ext": s["ext"],
            "vcodec": s["vcodec"],
            "acodec": s["acodec"],
            "language": s["language"],
            "bytes": s["filesize"],
        }
        for s in streams
    ])
    provenance["extraction"] = extraction
    provenance["chapters"] = [
        {"start_time": c.get("start_time"), "end_time": c.get("end_time"), "title": c.get("title")}
        for c in info.get("chapters") or []
    ]
    return json.dumps(
        {
            "title": info.get("title"),
            "streams": streams,
            "native": all(s["native"] for s in streams),
            "sidecars": sidecars,
            "provenance": provenance,
        }
    )


def _stream_plan(ydl: YoutubeDL, fmt: dict, info: dict) -> dict:
    """Everything Kotlin needs to fetch one stream without yt-dlp in the loop."""
    protocol = str(fmt.get("protocol") or "")
    url = fmt.get("url") or ""
    headers = {
        k: v for k, v in dict(fmt.get("http_headers") or {}).items()
        # The native stack negotiates encoding itself; compressed media breaks byte ranges.
        if k.lower() not in ("accept-encoding", "cookie")
    }
    cookie = None
    try:
        cookie = ydl.cookiejar.get_cookie_header(url) if url else None
    except Exception:
        cookie = None
    fragments = []
    for frag in fmt.get("fragments") or []:
        entry = {"url": frag.get("url"), "path": frag.get("path")}
        if frag.get("range"):
            entry["range"] = frag.get("range")
        fragments.append(entry)
    # Features the native engine does not implement are routed to yt-dlp's downloader.
    unsupported = (
        protocol not in NATIVE_PROTOCOLS
        or bool(info.get("is_live") or fmt.get("is_live"))
        or bool(fmt.get("has_drm"))
        or bool(fmt.get("hls_aes"))
        or bool(fmt.get("extra_param_to_segment_url") or fmt.get("extra_param_to_key_url"))
        or (protocol == "http_dash_segments" and not fragments)
        or not url and not fragments
        # The platform stack refuses cleartext to this host; yt-dlp's urllib does not.
        or not android_net.cleartext_allowed(url)
    )
    downloader_options = fmt.get("downloader_options") or {}
    return {
        "format_id": str(fmt.get("format_id")),
        "protocol": protocol,
        "url": url,
        "manifest_url": fmt.get("manifest_url"),
        "fragment_base_url": fmt.get("fragment_base_url"),
        "fragments": fragments,
        "headers": headers,
        "cookie": cookie,
        "filesize": _filesize(fmt),
        "http_chunk_size": downloader_options.get("http_chunk_size"),
        "ext": fmt.get("ext") or "bin",
        "vcodec": None if (fmt.get("vcodec") or "none") == "none" else fmt.get("vcodec"),
        "acodec": None if (fmt.get("acodec") or "none") == "none" else fmt.get("acodec"),
        "height": fmt.get("height"),
        "language": fmt.get("language"),
        "format_note": fmt.get("format_note"),
        "tbr": fmt.get("tbr"),
        "native": not unsupported,
    }


def _call(cb: Any, name: str, *args: Any) -> Any:
    if cb is None:
        return None
    method = getattr(cb, name, None)
    if method is not None:
        return method(*args)
    return cb(*args)


def _subtitle_langs(options: dict) -> list:
    # Never default to "all": YouTube rate-limits (HTTP 429) when every language is
    # requested. Prefer caller-supplied locale tags; fall back to English.
    raw = options.get("subtitle_langs")
    if isinstance(raw, list) and raw:
        return [str(x) for x in raw if str(x).strip()]
    return ["en"]


def _apply_sidecar_options(opts: dict, options: dict) -> None:
    archive_metadata = bool(options.get("archive_metadata"))
    if archive_metadata:
        # Archivist sidecars; opt-in only - info.json can contain personal data.
        opts["writeinfojson"] = True
        opts["writedescription"] = True
        opts["writethumbnail"] = True
        # Comments are a separate opt-in: they can add many minutes and hundreds of
        # megabytes on a popular video.
        opts["getcomments"] = bool(options.get("include_comments"))
    if bool(options.get("write_subtitles", archive_metadata)):
        # Standalone .vtt/.srt need no ffmpeg.
        opts["writesubtitles"] = True
        opts["writeautomaticsub"] = True
        opts["subtitleslangs"] = _subtitle_langs(options)
        # Caption/thumbnail side failures must not discard a finished media download.
        opts["ignoreerrors"] = "only_download"


def js_challenge_status() -> str:
    """"solved" when YouTube's n/sig challenges can run on the device's V8."""
    return "solved" if android_jsc.runtime_available() else "unavailable"


def download(
    url: str,
    format_spec: str,
    out_dir: str,
    options_json: str = "{}",
    progress_cb: Optional[Any] = None,
    cancel_cb: Optional[Any] = None,
    log_cb: Optional[Any] = None,
) -> str:
    """Download into out_dir. Returns JSON with the files written + provenance.

    [format_spec] is a yt-dlp format selector. A comma ("137,140") fetches several
    streams in a single extraction without invoking the (unavailable) merger, which is
    how the merge path avoids extracting the page once per stream. The out_template
    must then contain %(format_id)s or the streams overwrite each other.

    options_json keys: out_template, continuedl, archive_metadata, include_comments,
    write_subtitles, subtitle_langs.
    """
    os.makedirs(out_dir, exist_ok=True)
    options = json.loads(options_json or "{}")
    out_template = options.get("out_template") or "%(title).80B [%(id)s].%(ext)s"
    archive_metadata = bool(options.get("archive_metadata"))

    started_at = datetime.datetime.now(datetime.timezone.utc)

    logger = _BridgeLogger(
        sink=(lambda level, text: _call(log_cb, "onLog", level, text)) if log_cb else None
    )

    def _cancelled() -> bool:
        if cancel_cb is None:
            return False
        try:
            return bool(_call(cancel_cb, "isCancelled"))
        except Exception:
            return False

    def _emit(payload: dict) -> None:
        if progress_cb is None:
            return
        _call(progress_cb, "onProgress", json.dumps(payload))

    # Paths the downloader itself reports as complete.
    finished_files: list = []

    def hook(d: dict) -> None:
        if _cancelled():
            raise DownloadCancelled("Download cancelled")
        status = d.get("status")
        if status == "downloading":
            total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            done = d.get("downloaded_bytes") or 0
            _emit(
                {
                    "status": "downloading",
                    "downloaded": done,
                    "total": total,
                    "speed": d.get("speed"),
                    "eta": d.get("eta"),
                }
            )
        elif status == "finished":
            name = d.get("filename")
            if name:
                finished_files.append(name)
            _emit({"status": "finished", "filename": name})

    opts = _base_opts(
        url,
        format=format_spec,
        outtmpl=os.path.join(out_dir, out_template),
        continuedl=bool(options.get("continuedl", True)),
        noprogress=True,
        progress_hooks=[hook],
        postprocessors=[],
        keepvideo=False,
        retries=5,
        fragment_retries=5,
        logger=logger,
    )
    _apply_sidecar_options(opts, options)

    with YoutubeDL(opts) as ydl:
        info, fallback = _resolve_single(ydl, url, download=True)
        files = _downloaded_files(ydl, info, finished_files, out_dir)

    if not files:
        raise RuntimeError("yt-dlp reported no downloaded file")

    primary = files[0]["path"]
    sidecars = _collect_sidecars(out_dir, [f["path"] for f in files])
    if archive_metadata and logger.lines:
        log_path = _write_log(primary, logger.lines)
        if log_path:
            sidecars.append({"path": log_path, "kind": "log"})

    provenance = _provenance(url, info, primary, format_spec, started_at, files)
    provenance["extraction"] = {"probe_reused": False, "generic_fallback": False, **(fallback or {})}
    return json.dumps(
        {
            "filepath": primary,
            "files": files,
            "title": info.get("title"),
            "ext": os.path.splitext(primary)[1].lstrip(".") or info.get("ext"),
            "sidecars": sidecars,
            "provenance": provenance,
        }
    )


def _downloaded_files(
    ydl: YoutubeDL,
    info: dict,
    finished_files: list,
    out_dir: str,
) -> list:
    """Every file yt-dlp actually wrote, in requested order.

    prepare_filename() recomputes a name and can diverge from what was written (ext
    resolution, sanitization, pre-existing files), so prefer what yt-dlp reports for
    the downloads it actually performed.
    """
    files: list = []
    seen: set = set()

    def add(path, entry=None):
        if not path or path in seen or not os.path.isfile(path):
            return
        seen.add(path)
        entry = entry or {}
        files.append(
            {
                "path": path,
                "format_id": str(entry.get("format_id") or ""),
                "ext": os.path.splitext(path)[1].lstrip("."),
                "bytes": os.path.getsize(path),
                "vcodec": entry.get("vcodec") or "",
                "acodec": entry.get("acodec") or "",
                "language": entry.get("language"),
            }
        )

    for entry in info.get("requested_downloads") or []:
        add(entry.get("filepath") or entry.get("_filename"), entry)

    if files:
        return files

    for path in finished_files:
        add(path)
    if files:
        return files

    add(ydl.prepare_filename(info), info)
    if files:
        return files

    # Last resort: newest media file in the (per-download, private) work directory.
    candidates = [
        os.path.join(out_dir, name)
        for name in os.listdir(out_dir)
        if name.lower().endswith(MEDIA_EXTS)
    ]
    if candidates:
        add(max(candidates, key=os.path.getmtime))
    return files


def _collect_sidecars(out_dir: str, media_paths: list) -> list:
    """Everything in the work directory that is not one of the media files.

    The work directory is private to a single download, so a sweep is both simpler and
    more reliable than stem matching - it picks up subtitles whatever language tag they
    carry, and it still works when the media files are named per format id.
    """
    found: list = []
    media = {os.path.basename(p) for p in media_paths}

    try:
        names = sorted(os.listdir(out_dir))
    except OSError:
        return found

    for name in names:
        if name in media:
            continue
        full = os.path.join(out_dir, name)
        if not os.path.isfile(full):
            continue
        lower = name.lower()
        if lower.endswith((".part", ".ytdl", ".tmp")):
            continue
        if lower.endswith(".info.json"):
            kind = "infojson"
        elif lower.endswith(".description"):
            kind = "description"
        elif lower.endswith(SUBTITLE_EXTS):
            kind = "subtitle"
        elif lower.endswith(THUMBNAIL_EXTS):
            kind = "thumbnail"
        elif lower.endswith(MEDIA_EXTS):
            # Another media file (e.g. a stream from an earlier attempt).
            continue
        else:
            kind = "other"
        found.append({"path": full, "kind": kind})
    return found


def _write_log(media_path: str, lines) -> Optional[str]:
    path = os.path.splitext(media_path)[0] + ".ytdlp.log"
    try:
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("\n".join(lines))
            handle.write("\n")
        return path
    except OSError:
        return None


def _provenance(
    original_url: str,
    info: dict,
    filepath: Optional[str],
    requested_format: str,
    started_at: datetime.datetime,
    files: Optional[list] = None,
) -> dict:
    """Facts an archivist needs in order to establish where this file came from.

    [filepath] is None when the plan is produced before Kotlin transfers the bytes;
    the container and size are then filled in from the final file by the app.
    """
    downloads = info.get("requested_downloads") or []
    picked = downloads[0] if downloads else {}
    try:
        size = os.path.getsize(filepath) if filepath else None
    except OSError:
        size = None
    streams = [
        {
            "format_id": f.get("format_id"),
            "ext": f.get("ext"),
            "vcodec": f.get("vcodec") or None,
            "acodec": f.get("acodec") or None,
            "language": f.get("language"),
            "bytes": f.get("bytes"),
        }
        for f in (files or [])
    ]
    return {
        # Every stream fetched, so a merge path records both halves and not just the
        # one that happens to be primary.
        "streams": streams,
        "original_url": original_url,
        "webpage_url": info.get("webpage_url"),
        "extractor": info.get("extractor_key") or info.get("extractor"),
        "id": info.get("id"),
        "title": info.get("title"),
        "uploader": info.get("uploader"),
        "uploader_id": info.get("uploader_id"),
        "upload_date": info.get("upload_date"),
        "duration": info.get("duration"),
        "requested_format": requested_format,
        "format_id": picked.get("format_id") or info.get("format_id"),
        "format_note": picked.get("format_note") or info.get("format_note"),
        "vcodec": picked.get("vcodec") or info.get("vcodec"),
        "acodec": picked.get("acodec") or info.get("acodec"),
        "width": picked.get("width") or info.get("width"),
        "height": picked.get("height") or info.get("height"),
        "fps": picked.get("fps") or info.get("fps"),
        "tbr": picked.get("tbr") or info.get("tbr"),
        "protocol": picked.get("protocol") or info.get("protocol"),
        "container": os.path.splitext(filepath)[1].lstrip(".") if filepath else None,
        "bytes": size,
        "ytdlp_version": YTDLP_VERSION,
        "ytdlp_git_head": YTDLP_GIT_HEAD,
        "download_started_utc": started_at.isoformat(timespec="seconds"),
        "download_finished_utc": datetime.datetime.now(datetime.timezone.utc).isoformat(
            timespec="seconds"
        ),
    }


def ytdlp_version() -> str:
    return YTDLP_VERSION


def ping() -> str:
    import sys

    sub = sys.modules.get("subprocess")
    stub = getattr(sub, "_android_stub", False) if sub else False
    return (
        f"yt-dlp {YTDLP_VERSION}; subprocess_stub={stub}; "
        f"cachedir={_CACHE_DIR or 'default'}; js_challenges={js_challenge_status()}; "
        f"httpengine={android_net.available()}; po_tokens={android_pot.available()}; "
        f"webview={android_webview.available()}"
    )
