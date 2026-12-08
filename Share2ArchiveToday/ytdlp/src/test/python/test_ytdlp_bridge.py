"""Host-side tests for ytdlp_bridge against a local HTTP server.

Runs without network access and without a device: a throwaway HTTP server stands in
for a media host, so the Generic extractor, the native HLS downloader, the progress
hooks, sidecar collection and provenance all get exercised in CI.

    python3 ytdlp/src/test/python/test_ytdlp_bridge.py
"""
from __future__ import annotations

import http.server
import json
import os
import shutil
import socketserver
import sys
import tempfile
import threading
import unittest
from pathlib import Path

import subprocess

# Captured before ytdlp_bridge installs android_shims, which replaces subprocess as it
# does on device. Only the Node stand-in for the JS sandbox needs the real one.
real_run = subprocess.run

REPO = Path(__file__).resolve().parents[4]
sys.path.insert(0, str(REPO / "ytdlp" / "src" / "main" / "python"))
sys.path.insert(0, str(REPO / "ytdlp" / "build" / "generated" / "ytdlp"))

import ytdlp_bridge  # noqa: E402  (installs android_shims first, like sitecustomize on device)
import android_jsc  # noqa: E402

MPD_FIXTURE = REPO / "third_party" / "yt-dlp" / "test" / "testdata" / "mpd" / "urls_only.mpd"

# A tiny but structurally valid MP4 (ftyp + moov stubs + mdat). yt-dlp only needs to
# fetch bytes; nothing here has to decode.
MP4_BYTES = (
    b"\x00\x00\x00\x18ftypisom\x00\x00\x02\x00isomiso2"
    + b"\x00\x00\x00\x08free"
    + b"\x00\x00\x04\x00mdat"
    + bytes(1024)
)
SEGMENT = b"\x47" + bytes(187)  # one MPEG-TS-looking packet


class _Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):  # silence per-request logging
        pass

    def _send(self, body: bytes, content_type: str):
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Accept-Ranges", "bytes")
        self.end_headers()
        self.wfile.write(body)

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/dash/manifest.mpd":
            # yt-dlp's own DASH fixture (SegmentList with an Initialization segment).
            self._send(MPD_FIXTURE.read_bytes(), "application/dash+xml")
        elif path == "/video.mp4":
            self._send(MP4_BYTES, "video/mp4")
        elif path == "/audio.mp3":
            self._send(b"ID3\x04\x00\x00\x00\x00\x00\x00" + bytes(512), "audio/mpeg")
        elif path == "/subs.vtt":
            self._send(b"WEBVTT\n\n00:00.000 --> 00:01.000\nhello\n", "text/vtt; charset=utf-8")
        elif path == "/stream.m3u8":
            playlist = (
                "#EXTM3U\n"
                "#EXT-X-VERSION:3\n"
                "#EXT-X-TARGETDURATION:1\n"
                "#EXT-X-MEDIA-SEQUENCE:0\n"
                "#EXTINF:1.0,\nseg0.ts\n"
                "#EXTINF:1.0,\nseg1.ts\n"
                "#EXTINF:1.0,\nseg2.ts\n"
                "#EXT-X-ENDLIST\n"
            ).encode()
            self._send(playlist, "application/vnd.apple.mpegurl")
        elif path.startswith("/seg") and path.endswith(".ts"):
            self._send(SEGMENT * 8, "video/mp2t")
        elif path == "/master.m3u8":
            # Separate video renditions + a separate audio group, so yt-dlp reports
            # video-only and audio-only formats that have to be merged.
            playlist = (
                "#EXTM3U\n"
                '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",'
                'DEFAULT=YES,LANGUAGE="en",URI="audio.m3u8"\n'
                '#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,'
                'CODECS="avc1.42c01e,mp4a.40.2",AUDIO="aud"\n'
                "video360.m3u8\n"
                '#EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720,'
                'CODECS="avc1.4d401f,mp4a.40.2",AUDIO="aud"\n'
                "video720.m3u8\n"
            ).encode()
            self._send(playlist, "application/vnd.apple.mpegurl")
        elif path in ("/video360.m3u8", "/video720.m3u8", "/audio.m3u8"):
            stem = path.strip("/").removesuffix(".m3u8")
            playlist = (
                "#EXTM3U\n"
                "#EXT-X-VERSION:3\n"
                "#EXT-X-TARGETDURATION:1\n"
                "#EXT-X-MEDIA-SEQUENCE:0\n"
                f"#EXTINF:1.0,\n{stem}-0.ts\n"
                f"#EXTINF:1.0,\n{stem}-1.ts\n"
                "#EXT-X-ENDLIST\n"
            ).encode()
            self._send(playlist, "application/vnd.apple.mpegurl")
        elif path == "/redirect":
            # Sets a cookie on the redirect itself, which a stack that follows redirects
            # internally would drop.
            self.send_response(302)
            self.send_header("Location", "/echo-cookie")
            self.send_header("Set-Cookie", "hop=1; Path=/")
            self.send_header("Content-Length", "0")
            self.end_headers()
        elif path == "/echo-cookie":
            self._send((self.headers.get("Cookie") or "").encode(), "text/plain")
        elif path == "/gone.ts":
            # Deliberately absent, to prove a lost fragment is not silently tolerated.
            self.send_error(404)
        elif path.endswith(".ts"):
            self._send(SEGMENT * 8, "video/mp2t")
        elif path == "/missing-segment.m3u8":
            playlist = (
                "#EXTM3U\n"
                "#EXT-X-VERSION:3\n"
                "#EXT-X-TARGETDURATION:1\n"
                "#EXTINF:1.0,\nseg0.ts\n"
                "#EXTINF:1.0,\ngone.ts\n"
                "#EXT-X-ENDLIST\n"
            ).encode()
            self._send(playlist, "application/vnd.apple.mpegurl")
        else:
            self.send_error(404)


class _FakeYdl:
    class cookiejar:  # noqa: N801 - mirrors YoutubeDL.cookiejar
        @staticmethod
        def get_cookie_header(url):
            return None


class _Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


class _ServerCase(unittest.TestCase):
    server: _Server
    base: str

    @classmethod
    def setUpClass(cls):
        cls.server = _Server(("127.0.0.1", 0), _Handler)
        cls.base = f"http://127.0.0.1:{cls.server.server_address[1]}"
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.cache = tempfile.mkdtemp(prefix="ytdlp-cache-")
        ytdlp_bridge.configure(cls.cache)

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        shutil.rmtree(cls.cache, ignore_errors=True)

    def setUp(self):
        self.work = tempfile.mkdtemp(prefix="ytdlp-work-")
        self.addCleanup(shutil.rmtree, self.work, ignore_errors=True)


class BridgeTest(_ServerCase):
    def test_probe_direct_media_offers_presets(self):
        payload = json.loads(ytdlp_bridge.probe(f"{self.base}/video.mp4"))
        self.assertIn("hd", payload["presets"])
        self.assertTrue(payload["presets"]["hd"]["format_ids"])
        self.assertTrue(payload["webpage_url"].endswith("/video.mp4"))
        self.assertIn(payload["js_challenges"], ("solved", "unavailable"))

    def test_audio_only_source_offers_archive_and_audio(self):
        payload = json.loads(ytdlp_bridge.probe(f"{self.base}/audio.mp3"))
        self.assertEqual({"archive", "audio"}, set(payload["presets"]))

    # --- presets: selection is yt-dlp's own sorter ---

    def test_presets_follow_resolution_caps(self):
        presets = json.loads(ytdlp_bridge.probe(f"{self.base}/master.m3u8"))["presets"]
        self.assertEqual(360, presets["share"]["height"], "share caps at 480p")
        self.assertEqual(720, presets["hd"]["height"], "hd takes the best at or under 1080p")
        self.assertEqual(720, presets["archive"]["height"])
        # Separate video and audio renditions: video first, then audio.
        self.assertEqual(2, len(presets["archive"]["format_ids"]))
        self.assertEqual(1, len(presets["audio"]["format_ids"]))
        self.assertIsNone(presets["audio"]["height"])

    def test_preset_estimates_size_from_bitrate_when_unknown(self):
        info = {
            "id": "x", "title": "t", "duration": 100, "extractor": "test", "extractor_key": "Test",
            "webpage_url": "https://example.test/x",
            "formats": [
                {"format_id": "v", "url": "https://example.test/v", "ext": "mp4", "protocol": "https",
                 "vcodec": "av01.0.08M.08", "acodec": "none", "height": 1080, "tbr": 800},
                {"format_id": "a", "url": "https://example.test/a", "ext": "webm", "protocol": "https",
                 "vcodec": "none", "acodec": "opus", "tbr": 160},
            ],
        }
        choice = ytdlp_bridge.select_preset(info, "hd")
        self.assertEqual(["v", "a"], choice["format_ids"])
        self.assertEqual(int((800 + 160) * 1000 / 8 * 100), choice["estimated_bytes"])

    def test_av1_wins_over_avc_at_equal_quality(self):
        def fmt(fid, vcodec, tbr):
            return {"format_id": fid, "url": f"https://example.test/{fid}", "ext": "mp4",
                    "protocol": "https", "vcodec": vcodec, "acodec": "none", "height": 1080, "tbr": tbr}
        info = {
            "id": "x", "title": "t", "duration": 10, "extractor": "test", "extractor_key": "Test",
            "webpage_url": "https://example.test/x",
            "formats": [
                fmt("avc", "avc1.640028", 4000),
                fmt("av1", "av01.0.08M.08", 2500),
                {"format_id": "a", "url": "https://example.test/a", "ext": "m4a", "protocol": "https",
                 "vcodec": "none", "acodec": "mp4a.40.2", "tbr": 128},
            ],
        }
        self.assertEqual("av1", ytdlp_bridge.select_preset(info, "hd")["format_ids"][0])

    # --- resolve(): the plan Kotlin's native engine executes ---

    def test_resolve_returns_native_hls_plan(self):
        ids = json.loads(ytdlp_bridge.probe(f"{self.base}/master.m3u8"))["presets"]["archive"]["format_ids"]
        plan = json.loads(ytdlp_bridge.resolve(f"{self.base}/master.m3u8", json.dumps(ids), self.work))
        self.assertEqual(ids, [s["format_id"] for s in plan["streams"]])
        for s in plan["streams"]:
            self.assertEqual("m3u8_native", s["protocol"])
            self.assertTrue(s["native"])
            self.assertTrue(s["url"].endswith(".m3u8"))
            self.assertIn("User-Agent", s["headers"])
            self.assertNotIn("Accept-Encoding", s["headers"])
        self.assertTrue(plan["native"])
        # No media is fetched by Python.
        media = [n for n in os.listdir(self.work) if n.endswith((".mp4", ".ts", ".m4a"))]
        self.assertEqual([], media)

    def test_resolve_progressive_plan(self):
        plan = json.loads(ytdlp_bridge.resolve(f"{self.base}/video.mp4", json.dumps(["mp4"]), self.work))
        stream = plan["streams"][0]
        self.assertIn(stream["protocol"], ("http", "https"))
        self.assertTrue(stream["native"])
        self.assertTrue(stream["url"].endswith("/video.mp4"))

    def test_resolve_writes_archive_sidecars_without_downloading_media(self):
        ids = json.loads(ytdlp_bridge.probe(f"{self.base}/master.m3u8"))["presets"]["archive"]["format_ids"]
        plan = json.loads(
            ytdlp_bridge.resolve(
                f"{self.base}/master.m3u8",
                json.dumps(ids),
                self.work,
                json.dumps({"archive_metadata": True, "write_subtitles": False}),
            )
        )
        kinds = {s["kind"] for s in plan["sidecars"]}
        self.assertIn("infojson", kinds)
        info = json.loads(Path(self.work, "media.info.json").read_text())
        # A "+" selection under skip_download describes both streams, like the yt-dlp CLI.
        self.assertEqual("+".join(ids), info["format_id"])
        self.assertFalse(any(n.endswith((".mp4", ".ts", ".m4a")) for n in os.listdir(self.work)))

    def test_resolve_rejects_a_format_that_disappeared(self):
        with self.assertRaises(Exception):
            ytdlp_bridge.resolve(f"{self.base}/video.mp4", json.dumps(["no-such-format"]), self.work)

    def test_dash_manifest_resolves_to_a_fragment_plan(self):
        url = f"{self.base}/dash/manifest.mpd"
        ids = json.loads(ytdlp_bridge.probe(url))["presets"]["hd"]["format_ids"]
        plan = json.loads(ytdlp_bridge.resolve(url, json.dumps(ids), self.work))
        stream = plan["streams"][0]
        self.assertEqual("http_dash_segments", stream["protocol"])
        self.assertTrue(stream["native"])
        # The initialization segment comes first, then every media segment in order.
        targets = [f["url"] or f["path"] for f in stream["fragments"]]
        self.assertTrue(targets[0].endswith("/init/432f65a0.mp4"), targets[0])
        self.assertTrue(targets[1].endswith("/0/432f65a0.m4s"), targets[1])
        self.assertEqual(26, len(targets))

    def test_vp9_opus_beat_avc_aac_at_equal_resolution(self):
        def fmt(fid, vcodec, acodec, tbr, height=720):
            return {"format_id": fid, "url": f"https://example.test/{fid}", "ext": "webm", "protocol": "https",
                    "vcodec": vcodec, "acodec": acodec, "height": height if vcodec != "none" else None, "tbr": tbr}
        info = {
            "id": "x", "title": "t", "duration": 10, "extractor": "test", "extractor_key": "Test",
            "webpage_url": "https://example.test/x",
            # Bare codec names ("opus") are reserved in yt-dlp's selector syntax and get
            # renamed, so the ids carry a prefix.
            "formats": [
                fmt("v-avc", "avc1.4d401f", "none", 2500),
                fmt("v-vp9", "vp09.00.31.08", "none", 1800),
                fmt("a-aac", "none", "mp4a.40.2", 128),
                fmt("a-opus", "none", "opus", 128),
            ],
        }
        self.assertEqual(["v-vp9", "a-opus"], ytdlp_bridge.select_preset(info, "hd")["format_ids"])
        self.assertEqual(["a-opus"], ytdlp_bridge.select_preset(info, "audio")["format_ids"])

    def test_share_preset_never_exceeds_480p(self):
        def fmt(fid, height, tbr):
            return {"format_id": fid, "url": f"https://example.test/{fid}", "ext": "mp4", "protocol": "https",
                    "vcodec": "avc1.4d401f", "acodec": "mp4a.40.2", "height": height, "tbr": tbr}
        info = {
            "id": "x", "title": "t", "duration": 3600, "extractor": "test", "extractor_key": "Test",
            "webpage_url": "https://example.test/x",
            "formats": [fmt("1080", 1080, 4000), fmt("720", 720, 2500), fmt("480", 480, 1000), fmt("240", 240, 300)],
        }
        self.assertEqual(480, ytdlp_bridge.select_preset(info, "share")["height"])
        self.assertEqual(1080, ytdlp_bridge.select_preset(info, "archive")["height"])

    def test_unsupported_protocol_is_routed_to_ytdlp(self):
        info = {"is_live": False}
        plan = ytdlp_bridge._stream_plan(_FakeYdl(), {"format_id": "r", "protocol": "rtmp", "url": "rtmp://x"}, info)
        self.assertFalse(plan["native"])
        live = ytdlp_bridge._stream_plan(_FakeYdl(), {"format_id": "h", "protocol": "m3u8_native", "url": "https://x/a.m3u8"}, {"is_live": True})
        self.assertFalse(live["native"])

    def test_download_returns_the_path_actually_written(self):
        raw = ytdlp_bridge.download(
            f"{self.base}/video.mp4",
            "mp4",
            self.work,
            json.dumps({"out_template": "video.%(ext)s"}),
        )
        result = json.loads(raw)
        self.assertTrue(
            os.path.isfile(result["filepath"]),
            f"reported path does not exist: {result['filepath']}",
        )
        self.assertEqual(os.path.getsize(result["filepath"]), len(MP4_BYTES))
        self.assertEqual(result["ext"], "mp4")

    def test_provenance_records_source_and_ytdlp_version(self):
        raw = ytdlp_bridge.download(
            f"{self.base}/video.mp4",
            "mp4",
            self.work,
            json.dumps({"out_template": "video.%(ext)s"}),
        )
        prov = json.loads(raw)["provenance"]
        self.assertEqual(prov["original_url"], f"{self.base}/video.mp4")
        self.assertEqual(prov["bytes"], len(MP4_BYTES))
        self.assertEqual(prov["container"], "mp4")
        self.assertTrue(prov["ytdlp_version"])
        self.assertTrue(prov["download_started_utc"].endswith("+00:00"))

    def test_progress_hook_reports_bytes(self):
        seen = []

        class Cb:
            def onProgress(self, text):
                seen.append(json.loads(text))

        ytdlp_bridge.download(
            f"{self.base}/video.mp4",
            "mp4",
            self.work,
            json.dumps({"out_template": "video.%(ext)s"}),
            Cb(),
        )
        self.assertTrue(any(p["status"] == "finished" for p in seen))

    def test_cancellation_aborts_the_download(self):
        class Cancel:
            def isCancelled(self):
                return True

        with self.assertRaises(Exception):
            ytdlp_bridge.download(
                f"{self.base}/stream.m3u8",
                "0",
                self.work,
                json.dumps({"out_template": "video.%(ext)s"}),
                None,
                Cancel(),
            )

    def test_native_hls_download_produces_all_segments(self):
        raw = ytdlp_bridge.download(
            f"{self.base}/stream.m3u8",
            "0",
            self.work,
            json.dumps({"out_template": "video.%(ext)s"}),
        )
        result = json.loads(raw)
        self.assertTrue(os.path.isfile(result["filepath"]))
        # Three segments of 8 fake TS packets each.
        self.assertEqual(os.path.getsize(result["filepath"]), 3 * len(SEGMENT) * 8)

    def test_missing_fragment_fails_instead_of_publishing_a_hole(self):
        with self.assertRaises(Exception):
            ytdlp_bridge.download(
                f"{self.base}/missing-segment.m3u8",
                "0",
                self.work,
                json.dumps({"out_template": "video.%(ext)s"}),
            )

    def test_sidecars_pick_up_subtitles_and_thumbnails_by_stem(self):
        media = os.path.join(self.work, "video.mp4")
        Path(media).write_bytes(MP4_BYTES)
        for name in (
            "video.info.json",
            "video.en.vtt",
            "video.es-419.srt",
            "video.jpg",
            "video.description",
            "video.mp4.part",
        ):
            Path(self.work, name).write_text("x")

        kinds = {}
        for side in ytdlp_bridge._collect_sidecars(self.work, [media]):
            kinds.setdefault(side["kind"], []).append(os.path.basename(side["path"]))

        self.assertEqual(kinds["infojson"], ["video.info.json"])
        self.assertEqual(sorted(kinds["subtitle"]), ["video.en.vtt", "video.es-419.srt"])
        self.assertEqual(kinds["thumbnail"], ["video.jpg"])
        self.assertEqual(kinds["description"], ["video.description"])
        flat = [n for names in kinds.values() for n in names]
        self.assertNotIn("video.mp4.part", flat)

    # --- multi-stream selection (the merge path) ---

    def _master_formats(self):
        ids = json.loads(ytdlp_bridge.probe(f"{self.base}/master.m3u8"))["presets"]["archive"]["format_ids"]
        return {"format_id": ids[0]}, {"format_id": ids[1]}

    def test_master_playlist_exposes_separate_video_and_audio(self):
        video, audio = self._master_formats()
        plan = json.loads(
            ytdlp_bridge.resolve(
                f"{self.base}/master.m3u8",
                json.dumps([video["format_id"], audio["format_id"]]),
                self.work,
            )
        )
        v, a = plan["streams"]
        self.assertEqual(720, v["height"])
        self.assertIsNone(v["acodec"])
        self.assertIsNone(a["vcodec"])

    def test_comma_selector_returns_both_streams_from_one_extraction(self):
        video, audio = self._master_formats()
        raw = ytdlp_bridge.download(
            f"{self.base}/master.m3u8",
            f"{video['format_id']},{audio['format_id']}",
            self.work,
            json.dumps({"out_template": "stream_%(format_id)s.%(ext)s"}),
        )
        result = json.loads(raw)
        self.assertEqual(2, len(result["files"]))
        ids = [f["format_id"] for f in result["files"]]
        self.assertEqual([video["format_id"], audio["format_id"]], ids)
        # Distinct paths: a template without %(format_id)s makes them overwrite.
        paths = {f["path"] for f in result["files"]}
        self.assertEqual(2, len(paths))
        for f in result["files"]:
            self.assertTrue(os.path.isfile(f["path"]))
            self.assertGreater(f["bytes"], 0)

    def test_provenance_lists_every_stream_for_a_merge(self):
        video, audio = self._master_formats()
        raw = ytdlp_bridge.download(
            f"{self.base}/master.m3u8",
            f"{video['format_id']},{audio['format_id']}",
            self.work,
            json.dumps({"out_template": "stream_%(format_id)s.%(ext)s"}),
        )
        streams = json.loads(raw)["provenance"]["streams"]
        self.assertEqual(2, len(streams))
        self.assertEqual(
            {video["format_id"], audio["format_id"]},
            {s["format_id"] for s in streams},
        )

    def test_plus_selector_still_fails_without_ffmpeg(self):
        # Documents why the yt-dlp fallback downloader uses the comma selector: "+" asks
        # yt-dlp to merge, and there is no merger on device. (Selection with "+" is fine:
        # probe() and resolve() never reach the merge guard; see the resolve tests.)
        video, audio = self._master_formats()
        with self.assertRaises(Exception):
            ytdlp_bridge.download(
                f"{self.base}/master.m3u8",
                f"{video['format_id']}+{audio['format_id']}",
                self.work,
                json.dumps({"out_template": "stream_%(format_id)s.%(ext)s"}),
            )

    def test_sidecars_are_found_when_streams_are_named_per_format(self):
        for name in ("stream_800.mp4", "stream_aud.mp4"):
            Path(self.work, name).write_bytes(MP4_BYTES)
        for name in ("master.info.json", "master.en.vtt", "master.jpg", "stream_800.mp4.part"):
            Path(self.work, name).write_text("x")

        media = [os.path.join(self.work, "stream_800.mp4"), os.path.join(self.work, "stream_aud.mp4")]
        kinds = {}
        for side in ytdlp_bridge._collect_sidecars(self.work, media):
            kinds.setdefault(side["kind"], []).append(os.path.basename(side["path"]))

        self.assertEqual(["master.info.json"], kinds["infojson"])
        self.assertEqual(["master.en.vtt"], kinds["subtitle"])
        self.assertEqual(["master.jpg"], kinds["thumbnail"])
        flat = [n for names in kinds.values() for n in names]
        self.assertNotIn("stream_800.mp4", flat)
        self.assertNotIn("stream_aud.mp4", flat)
        self.assertNotIn("stream_800.mp4.part", flat)

    def test_strict_fragments_is_on_by_default(self):
        self.assertIs(ytdlp_bridge._base_opts()["skip_unavailable_fragments"], False)

    def test_concurrent_fragment_downloads_is_bounded(self):
        # Parallel HLS/DASH fragment fetch without thrashing Chaquopy/IO.
        self.assertEqual(ytdlp_bridge._base_opts()["concurrent_fragment_downloads"], 4)

    def test_cachedir_is_redirected_to_app_storage(self):
        self.assertEqual(ytdlp_bridge._base_opts()["cachedir"], self.cache)


class AndroidJscTest(unittest.TestCase):
    """The JavaScriptSandbox challenge provider, with the Kotlin bridge replaced."""

    PLAYER_URL = "https://www.youtube.com/s/player/74edf1a3/player_ias.vflset/en_US/base.js"

    def tearDown(self):
        android_jsc.set_runtime(None)

    def _provider(self, ie=None):
        from yt_dlp import YoutubeDL

        ydl = YoutubeDL({"quiet": True})
        ie = ie or ydl.get_info_extractor("Youtube")

        class Log:
            def __getattr__(self, name):
                return lambda *a, **k: None

        return android_jsc.AndroidSandboxJCP(ie, Log(), {})

    def test_provider_is_registered_with_ytdlp(self):
        from yt_dlp.extractor.youtube.jsc._registry import _jsc_providers

        self.assertIn("AndroidSandbox", _jsc_providers.value)

    def test_unavailable_without_a_runtime(self):
        self.assertFalse(self._provider().is_available())

    def test_script_is_wrapped_so_the_last_log_becomes_the_result(self):
        seen = []

        class Runtime:
            def isAvailable(self):
                return True

            def evaluate(self, code):
                seen.append(code)
                return '{"type":"result"}'

        android_jsc.set_runtime(Runtime())
        provider = self._provider()
        self.assertTrue(provider.is_available())
        self.assertEqual('{"type":"result"}', provider._run_js_runtime("console.log('x');"))
        self.assertTrue(seen[0].startswith(android_jsc._PRELUDE))
        self.assertTrue(seen[0].rstrip().endswith("})()"))

    def test_wrapped_script_keeps_declarations_local_so_an_isolate_can_be_reused(self):
        script = android_jsc.wrap_script("const lib = 1; let x = 2; console.log(lib + x);")
        self.assertTrue(script.startswith("(function(){"))
        self.assertIn("return __s2aOut;", script)

    def test_empty_output_is_an_error(self):
        class Runtime:
            def isAvailable(self):
                return True

            def evaluate(self, code):
                return ""

        android_jsc.set_runtime(Runtime())
        with self.assertRaises(Exception):
            self._provider()._run_js_runtime("1")

    @unittest.skipUnless(os.environ.get("S2A_NODE") or shutil.which("node"), "needs Node as a stand-in V8")
    def test_solves_real_youtube_challenges_on_v8(self):
        """Same completion-value semantics as JavaScriptSandbox; values from yt-dlp's fixtures."""
        import subprocess as _subprocess  # real subprocess: android_shims only stubs sys.modules
        import urllib.request

        node = os.environ.get("S2A_NODE") or shutil.which("node")
        cache = REPO / "ytdlp" / "build" / "jsc-players" / "74edf1a3.js"
        if not cache.is_file():
            try:
                body = urllib.request.urlopen(self.PLAYER_URL, timeout=60).read()
            except OSError as e:
                self.skipTest(f"player download failed: {e}")
            cache.parent.mkdir(parents=True, exist_ok=True)
            cache.write_bytes(body)

        class NodeRuntime:
            def isAvailable(self):
                return True

            def evaluate(self, code):
                script = cache.parent / "eval.js"
                script.write_text(code)
                js = f"process.stdout.write(String(require('vm').runInThisContext(require('fs').readFileSync({str(script)!r},'utf8'))))"
                return real_run([node, "-e", js], capture_output=True, text=True, timeout=120, check=True).stdout

        from yt_dlp import YoutubeDL
        from yt_dlp.extractor.youtube.jsc.provider import (
            JsChallengeRequest,
            JsChallengeType,
            NChallengeInput,
            SigChallengeInput,
        )

        ie = YoutubeDL({"quiet": True}).get_info_extractor("Youtube")
        ie._load_player = lambda video_id, player_url, fatal=True: cache.read_text()
        android_jsc.set_runtime(NodeRuntime())
        sig_in = ("NJAJEij0EwRgIhAI0KExTgjfPk-MPM9MAdzyyPRt=BM8-XO5tm5hlMCSVpAiEAv7eP3CURqZNSPow8BXXAoazVo"
                  "XgeMP7gH9BdylHCwgw=gwzz")
        sig_out = ("NJAJEij0EwRgIhAI0KExTgjfPk-MPM9MAdzyyPRt=BM8-XO5tm5hzMCSVpAiEAv7eP3CURqZNSPow8BXXAoazVo"
                   "XgeMP7gH9BdylHCwgw=gwzl")
        responses = list(self._provider(ie).bulk_solve([
            JsChallengeRequest(JsChallengeType.N, NChallengeInput(self.PLAYER_URL, ["IlLiA21ny7gqA2m4p37"]), "v"),
            JsChallengeRequest(JsChallengeType.SIG, SigChallengeInput(self.PLAYER_URL, [sig_in]), "v"),
        ]))
        self.assertEqual({"IlLiA21ny7gqA2m4p37": "9nRTxrbM1f0yHg"}, responses[0].response.output.results)
        self.assertEqual({sig_in: sig_out}, responses[1].response.output.results)


def _info(formats, duration=600):
    return {
        "id": "x", "title": "t", "duration": duration, "extractor": "test", "extractor_key": "Test",
        "webpage_url": "https://example.test/x", "formats": formats,
    }


def _video(fid, vcodec="av01.0.08M.08", height=1080, tbr=2000, **extra):
    return {"format_id": fid, "url": f"https://example.test/{fid}", "ext": "mp4", "protocol": "https",
            "vcodec": vcodec, "acodec": "none", "height": height, "tbr": tbr, **extra}


def _audio(fid, acodec="opus", abr=160, language=None, **extra):
    return {"format_id": fid, "url": f"https://example.test/{fid}", "ext": "webm", "protocol": "https",
            "vcodec": "none", "acodec": acodec, "abr": abr, "tbr": abr, "language": language, **extra}


class PresetPolicyTest(unittest.TestCase):
    """The three user types: share (small), 1080p, archive (everything)."""

    def test_share_and_hd_prefer_sdr_archive_keeps_hdr(self):
        info = _info([
            _video("sdr", vcodec="vp09.00.40.08", tbr=2500),
            _video("hdr", vcodec="vp09.02.40.10", tbr=4000, dynamic_range="HDR10"),
            _audio("a-opus"),
        ])
        self.assertEqual("sdr", ytdlp_bridge.select_preset(info, "hd")["format_ids"][0])
        self.assertEqual("hdr", ytdlp_bridge.select_preset(info, "archive")["format_ids"][0])

    def test_share_caps_audio_bitrate_for_long_videos(self):
        info = _info([_video("v480", height=480, tbr=500), _audio("a-160", abr=160), _audio("a-70", abr=70)])
        self.assertEqual(["v480", "a-70"], ytdlp_bridge.select_preset(info, "share")["format_ids"])
        self.assertEqual("a-160", ytdlp_bridge.select_preset(info, "archive")["format_ids"][1])

    def test_share_compat_picks_h264_and_aac(self):
        info = _info([
            _video("av1", height=480, tbr=400),
            _video("avc", vcodec="avc1.4d401e", height=480, tbr=900),
            _audio("a-opus"),
            _audio("a-aac", acodec="mp4a.40.2", abr=128),
        ])
        self.assertEqual(["avc", "a-aac"], ytdlp_bridge.select_preset(info, "share_compat")["format_ids"])
        self.assertEqual("av1", ytdlp_bridge.select_preset(info, "share")["format_ids"][0])

    def test_archive_adds_one_best_track_per_extra_language(self):
        info = _info([
            _video("v"),
            _audio("en-70", abr=70, language="en"),
            _audio("en-160", abr=160, language="en"),
            _audio("es-aac", acodec="mp4a.40.2", abr=128, language="es"),
            _audio("es-160", abr=160, language="es"),
            _audio("es-160-drc", abr=160, language="es"),
            _audio("fr-aac", acodec="mp4a.40.2", abr=128, language="fr"),
        ])
        choice = ytdlp_bridge.select_preset(info, "archive")
        self.assertEqual("v", choice["format_ids"][0])
        main = choice["format_ids"][1]
        extras = choice["format_ids"][2:]
        main_lang = main.split("-")[0]
        self.assertNotIn(main_lang, [e.split("-")[0] for e in extras])
        self.assertEqual(len(extras), len({e.split("-")[0] for e in extras}), "one per language")
        self.assertFalse(any("drc" in e for e in extras))
        # Same codec as the main track where offered; otherwise the best available.
        if main_lang != "es":
            self.assertIn("es-160", extras)
        if main_lang != "fr":
            self.assertIn("fr-aac", extras)
        self.assertEqual(len(choice["format_ids"]) - 1, len(choice["audio_languages"]))

    def test_other_presets_keep_a_single_audio_track(self):
        info = _info([_video("v"), _audio("en", language="en"), _audio("es", language="es")])
        self.assertEqual(2, len(ytdlp_bridge.select_preset(info, "hd")["format_ids"]))

    def test_untagged_main_audio_gets_no_extras(self):
        info = _info([_video("v"), _audio("a"), _audio("es", abr=50, language="es")])
        self.assertEqual(["v", "a"], ytdlp_bridge.select_preset(info, "archive")["format_ids"])


class GenericFallbackTest(unittest.TestCase):
    def _err(self, msg, ie="youtube"):
        from yt_dlp.utils import ExtractorError
        return ExtractorError(msg, ie=ie, expected=True)

    def test_broken_scraping_may_fall_back(self):
        self.assertTrue(ytdlp_bridge._generic_fallback_allowed(self._err("Unable to extract video data")))
        self.assertTrue(ytdlp_bridge._generic_fallback_allowed(self._err("No video formats found!")))

    def test_walls_and_removals_never_fall_back(self):
        for msg in (
            "Sign in to confirm you're not a bot. Use --cookies-from-browser",
            "Private video. Sign in if you've been granted access",
            "This video is age-restricted",
            "Video unavailable. This video has been removed by the uploader",
            "Unable to extract: HTTP Error 403: Forbidden",
            "Unable to extract data; this content is members-only",
        ):
            self.assertFalse(ytdlp_bridge._generic_fallback_allowed(self._err(msg)), msg)

    def test_geo_restriction_never_falls_back(self):
        from yt_dlp.utils import GeoRestrictedError
        self.assertFalse(ytdlp_bridge._generic_fallback_allowed(GeoRestrictedError("Unable to extract")))

    def test_generic_failures_are_not_retried_with_generic(self):
        self.assertFalse(ytdlp_bridge._generic_fallback_allowed(self._err("Unable to extract title", ie="generic")))

    class _StubYdl:
        """Answers extract_info per extractor, recording which ones were asked."""

        def __init__(self, site, generic):
            self.site, self.generic, self.calls = site, generic, []

        def extract_info(self, url, download=False, ie_key=None):
            self.calls.append(ie_key)
            answer = self.generic if ie_key == "Generic" else self.site
            if isinstance(answer, Exception):
                raise answer
            return answer

    _VIDEO = {"id": "v", "formats": [{"format_id": "mp4", "url": "https://x/v.mp4"}]}
    _EMPTY = {"_type": "playlist", "entries": [], "extractor_key": "Npr"}

    def test_broken_site_extractor_retries_with_generic_ie_key(self):
        ydl = self._StubYdl(self._err("Unable to extract video data"), self._VIDEO)
        info, fallback = ytdlp_bridge._extract_info(ydl, "https://x/page", download=False)
        self.assertEqual([None, "Generic"], ydl.calls)
        self.assertIs(self._VIDEO, info)
        self.assertTrue(fallback["generic_fallback"])

    def test_empty_site_playlist_retries_with_generic(self):
        ydl = self._StubYdl(self._EMPTY, self._VIDEO)
        info, fallback = ytdlp_bridge._extract_info(ydl, "https://x/article", download=False)
        self.assertIs(self._VIDEO, info)
        self.assertIn("Npr", fallback["site_error"])

    def test_page_without_any_video_says_so(self):
        ydl = self._StubYdl(self._EMPTY, self._err("Unsupported URL", ie="generic"))
        with self.assertRaisesRegex(RuntimeError, "No playable video found on this page"):
            ytdlp_bridge._resolve_single(ydl, "https://x/article", download=False)


class ExtraExtractorsTest(unittest.TestCase):
    STORY = "https://www.npr.org/2026/12/06/nx-s1-6066552/new-treatment-virus"
    PAGE = (
        '<html><head><meta property="og:title" content="A potential antiviral, found in iguanas">'
        '</head><body><script>{"audioUrl":"https:\\/\\/ondemand.npr.org\\/anon.npr-mp3\\/a.mp3'
        '?t=progseg&e=nx-s1-6002396&d=174&size=2784906&sc=siteplayer"}</script></body></html>'
    )

    def test_only_new_style_npr_story_ids_are_claimed(self):
        import extra_extractors
        self.assertIs(extra_extractors.S2aNprStoryIE, extra_extractors.match(self.STORY))
        self.assertIsNone(extra_extractors.match("https://www.npr.org/2020/01/01/123456789/old-story"))
        self.assertIsNone(extra_extractors.match("https://example.com/2026/12/06/nx-s1-1/x"))

    def _ie(self, page):
        import extra_extractors
        from yt_dlp import YoutubeDL
        ie = extra_extractors.S2aNprStoryIE(YoutubeDL({"quiet": True}))
        ie._download_webpage = lambda url, video_id, *a, **k: page
        return ie

    def test_npr_story_audio_comes_from_the_player_json(self):
        ie = self._ie(self.PAGE)
        info = ie._real_extract(self.STORY)
        self.assertEqual("nx-s1-6066552", info["id"])
        self.assertEqual("A potential antiviral, found in iguanas", info["title"])
        self.assertEqual(174, info["duration"])
        (fmt,) = info["formats"]
        self.assertTrue(fmt["url"].startswith("https://ondemand.npr.org/anon.npr-mp3/a.mp3?"))
        self.assertEqual(("none", 2784906), (fmt["vcodec"], fmt["filesize"]))
        self.assertTrue(ytdlp_bridge._audio_only(info))

    def test_npr_story_without_audio_says_no_video(self):
        from yt_dlp.utils import ExtractorError
        with self.assertRaisesRegex(ExtractorError, "No playable video found"):
            self._ie("<html></html>")._real_extract(self.STORY)

    def test_unknown_video_codec_is_not_treated_as_audio(self):
        self.assertFalse(ytdlp_bridge._audio_only({"formats": [{"url": "https://x/v.mp4"}]}))


class ProbeReuseTest(_ServerCase):
    def tearDown(self):
        ytdlp_bridge._PROBE_CACHE.clear()

    def test_unsigned_urls_are_never_reused(self):
        url = f"{self.base}/video.mp4"
        ytdlp_bridge.probe(url)
        self.assertIsNone(ytdlp_bridge._reusable_probe(url, ["mp4"]))

    def test_expiring_progressive_url_is_reused_and_recorded(self):
        import time as _time
        url = f"{self.base}/video.mp4"
        payload = json.loads(ytdlp_bridge.probe(url))
        ids = payload["presets"]["hd"]["format_ids"]
        _, info = ytdlp_bridge._PROBE_CACHE[url]
        for f in info["formats"]:
            f["url"] = f"{self.base}/video.mp4?expire={int(_time.time()) + 6 * 3600}"
        plan = json.loads(ytdlp_bridge.resolve(url, json.dumps(ids), self.work))
        self.assertTrue(plan["provenance"]["extraction"]["probe_reused"])
        self.assertIn("expire=", plan["streams"][0]["url"])

    def test_nearly_expired_url_is_not_reused(self):
        import time as _time
        url = f"{self.base}/video.mp4"
        ids = json.loads(ytdlp_bridge.probe(url))["presets"]["hd"]["format_ids"]
        _, info = ytdlp_bridge._PROBE_CACHE[url]
        for f in info["formats"]:
            f["url"] = f"{self.base}/video.mp4?expire={int(_time.time()) + 60}"
        self.assertIsNone(ytdlp_bridge._reusable_probe(url, ids))

    def test_reuse_can_be_disabled_for_a_refresh(self):
        import time as _time
        url = f"{self.base}/video.mp4"
        ids = json.loads(ytdlp_bridge.probe(url))["presets"]["hd"]["format_ids"]
        _, info = ytdlp_bridge._PROBE_CACHE[url]
        for f in info["formats"]:
            f["url"] = f"{self.base}/video.mp4?expire={int(_time.time()) + 6 * 3600}"
        plan = json.loads(ytdlp_bridge.resolve(
            url, json.dumps(ids), self.work, json.dumps({"reuse_probe": False})))
        self.assertFalse(plan["provenance"]["extraction"]["probe_reused"])

    def test_refresh_does_not_rewrite_sidecars(self):
        ids = json.loads(ytdlp_bridge.probe(f"{self.base}/master.m3u8"))["presets"]["archive"]["format_ids"]
        plan = json.loads(ytdlp_bridge.resolve(
            f"{self.base}/master.m3u8", json.dumps(ids), self.work,
            json.dumps({"archive_metadata": True, "sidecars": False})))
        self.assertEqual([], plan["sidecars"])
        self.assertFalse(any(n.endswith(".info.json") for n in os.listdir(self.work)))

    def test_resolve_reports_stream_language(self):
        ids = json.loads(ytdlp_bridge.probe(f"{self.base}/master.m3u8"))["presets"]["archive"]["format_ids"]
        plan = json.loads(ytdlp_bridge.resolve(f"{self.base}/master.m3u8", json.dumps(ids), self.work))
        self.assertEqual("en", plan["streams"][1]["language"])


class SiteSessionTest(unittest.TestCase):
    def tearDown(self):
        ytdlp_bridge._COOKIE_FILE = None
        ytdlp_bridge.set_site_user_agents("{}")

    def test_cookie_file_is_used_once_it_exists(self):
        path = os.path.join(tempfile.mkdtemp(), "cookies.txt")
        ytdlp_bridge._COOKIE_FILE = path
        self.assertNotIn("cookiefile", ytdlp_bridge._base_opts())
        Path(path).write_text("# Netscape HTTP Cookie File\n")
        self.assertEqual(path, ytdlp_bridge._base_opts()["cookiefile"])

    def test_challenge_user_agent_applies_to_that_site_only(self):
        ytdlp_bridge.set_site_user_agents(json.dumps({"example.com": "WebViewUA/1"}))
        self.assertEqual("WebViewUA/1", ytdlp_bridge._base_opts("https://www.example.com/v")["http_headers"]["User-Agent"])
        self.assertNotIn("http_headers", ytdlp_bridge._base_opts("https://other.test/v"))
        self.assertNotIn("http_headers", ytdlp_bridge._base_opts("https://notexample.com/v"))


class RuntimeShimTest(unittest.TestCase):
    def test_every_external_downloader_is_unavailable(self):
        from yt_dlp.downloader import external

        self.assertTrue(external._android_stub)
        classes = [v for v in vars(external).values()
                   if isinstance(v, type) and issubclass(v, external.ExternalFD)]
        self.assertGreater(len(classes), 3)
        for cls in classes:
            self.assertFalse(cls.available(), cls.__name__)
        self.assertFalse(external.FFmpegFD.can_merge_formats({}, {}))
        self.assertIsNone(external.get_external_downloader("aria2c"))
        self.assertEqual([], external.list_external_downloaders())

    def test_phantomjs_is_routed_to_the_webview(self):
        from yt_dlp.extractor import openload

        self.assertIs(openload.PhantomJSwrapper, android_webview.WebViewPhantomJSwrapper)

    def test_missing_shim_target_fails_loudly(self):
        import types
        with self.assertRaises(android_shims.ShimTargetMissing):
            android_shims._require(types.ModuleType("yt_dlp.fake"), "Gone")


class WebViewPhantomJSTest(unittest.TestCase):
    def tearDown(self):
        android_webview.set_bridge(None)

    def _extractor(self):
        from yt_dlp import YoutubeDL
        return YoutubeDL({"quiet": True}).get_info_extractor("Generic")

    def test_unavailable_without_a_webview(self):
        from yt_dlp.utils import ExtractorError
        with self.assertRaises(ExtractorError):
            android_webview.WebViewPhantomJSwrapper(self._extractor())

    def test_execute_returns_console_output(self):
        scripts = []

        class Bridge:
            def isAvailable(self):
                return True

            def evaluate(self, code, timeout):
                scripts.append(code)
                return "a=1&b=2"

        android_webview.set_bridge(Bridge())
        out = android_webview.WebViewPhantomJSwrapper(self._extractor()).execute("console.log('a=1&b=2')")
        self.assertEqual("a=1&b=2", out)
        self.assertIn("var phantom", scripts[0])
        self.assertTrue(scripts[0].endswith("})()"))

    def test_get_copies_page_cookies_back_into_the_jar(self):
        seen = {}

        class Bridge:
            def isAvailable(self):
                return True

            def renderPage(self, url, html, ua, cookies_json, jscode, timeout):
                seen.update(url=url, html=html, cookies=json.loads(cookies_json))
                return json.dumps({"html": "<html>done</html>", "stdout": "",
                                   "cookies": [{"name": "RNKEY", "value": "42"}]})

        android_webview.set_bridge(Bridge())
        ie = self._extractor()
        ie._set_cookie("example.com", "pre", "1")
        html, _ = android_webview.WebViewPhantomJSwrapper(ie).get(
            "https://example.com/v", html="<html></html>")
        self.assertEqual("<html>done</html>", html)
        self.assertEqual(["pre"], [c["name"] for c in seen["cookies"]])
        self.assertIn("RNKEY", {c.name for c in ie.cookiejar})


class _LocalHttpEngine:
    """Stands in for Kotlin's HttpEngineBridge: real HTTP, no redirect following."""

    def __init__(self):
        self.requests = []

    def isAvailable(self):
        return True

    def open(self, method, url, headers_json, body, timeout_ms):
        import http.client
        import urllib.parse as up

        headers = json.loads(headers_json)
        self.requests.append((method, url, headers))
        parts = up.urlparse(url)
        conn = http.client.HTTPConnection(parts.hostname, parts.port, timeout=timeout_ms / 1000)
        path = parts.path + (f"?{parts.query}" if parts.query else "")
        conn.request(method, path, body=body, headers=headers)
        resp = conn.getresponse()

        class Call:
            def getStatus(self):
                return resp.status

            def getReason(self):
                return resp.reason

            def getUrl(self):
                return url

            def getHeadersJson(self):
                return json.dumps([[k, v] for k, v in resp.getheaders()])

            def read(self, n):
                return resp.read(n)

            def close(self):
                conn.close()

        return Call()


class HttpEngineHandlerTest(_ServerCase):
    def setUp(self):
        super().setUp()
        self.engine = _LocalHttpEngine()
        android_net.set_bridge(self.engine)

    def tearDown(self):
        android_net.set_bridge(None)

    def _ydl(self, **params):
        from yt_dlp import YoutubeDL
        return YoutubeDL({"quiet": True, **params})

    def test_requests_go_through_httpengine_and_keep_redirect_cookies(self):
        with self._ydl() as ydl:
            body = ydl.urlopen(f"{self.base}/redirect").read()
        self.assertEqual(b"hop=1", body)
        self.assertEqual(2, len(self.engine.requests), "the redirect is followed in Python")
        self.assertNotIn("Accept-Encoding", self.engine.requests[0][2])

    def test_downloader_identity_encoding_reaches_the_engine(self):
        from yt_dlp.networking.common import Request
        with self._ydl() as ydl:
            ydl.urlopen(Request(f"{self.base}/video.mp4", headers={"Accept-Encoding": "identity"})).read()
            ydl.urlopen(Request(f"{self.base}/video.mp4", headers={"Accept-Encoding": "gzip, br"})).read()
        self.assertEqual("identity", self.engine.requests[0][2].get("Accept-Encoding"))
        self.assertNotIn("Accept-Encoding", self.engine.requests[1][2], "Cronet negotiates compression itself")

    def test_identity_download_of_text_drops_a_length_cronet_may_have_decoded(self):
        from yt_dlp.networking.common import Request
        identity = {"Accept-Encoding": "identity"}
        with self._ydl() as ydl:
            subs = ydl.urlopen(Request(f"{self.base}/subs.vtt", headers=identity))
            media = ydl.urlopen(Request(f"{self.base}/video.mp4", headers=identity))
            page = ydl.urlopen(f"{self.base}/subs.vtt")
            self.assertIsNone(subs.headers.get("Content-Length"))
            self.assertTrue(subs.read().startswith(b"WEBVTT"))
            self.assertEqual(str(len(MP4_BYTES)), media.headers.get("Content-Length"))
            self.assertIsNotNone(page.headers.get("Content-Length"), "only the downloader checks lengths")
            media.read()
            page.read()

    def test_http_errors_are_raised_as_ytdlp_errors(self):
        from yt_dlp.networking.exceptions import HTTPError
        with self._ydl() as ydl, self.assertRaises(HTTPError) as ctx:
            ydl.urlopen(f"{self.base}/no-such-thing")
        self.assertEqual(404, ctx.exception.status)

    def test_chrome_impersonation_target_is_available(self):
        from yt_dlp.networking.impersonate import ImpersonateTarget
        with self._ydl() as ydl:
            self.assertTrue(ydl._impersonate_target_available(ImpersonateTarget("chrome")))
            self.assertTrue(ydl._impersonate_target_available(ImpersonateTarget()))

    def test_proxy_falls_back_to_urllib(self):
        with self._ydl(proxy="http://127.0.0.1:9") as ydl:
            rh = ydl._request_director.handlers["AndroidHttpEngine"]
            from yt_dlp.networking.common import Request
            from yt_dlp.networking.exceptions import UnsupportedRequest
            with self.assertRaises(UnsupportedRequest):
                rh.validate(Request(f"{self.base}/video.mp4", proxies={"all": "http://127.0.0.1:9"}))

    def test_without_the_bridge_urllib_handles_requests(self):
        android_net.set_bridge(None)
        with self._ydl() as ydl:
            self.assertEqual(b"hop=1", ydl.urlopen(f"{self.base}/redirect").read())
        self.assertEqual([], self.engine.requests)


class PoTokenProviderTest(unittest.TestCase):
    def tearDown(self):
        android_pot.set_minter(None)

    def _provider(self):
        from yt_dlp import YoutubeDL

        class Log:
            def __getattr__(self, name):
                return lambda *a, **k: None

        ie = YoutubeDL({"quiet": True}).get_info_extractor("Youtube")
        return android_pot.AndroidWebViewPTP(ie, Log(), {})

    def _request(self, client="WEB", **kw):
        from yt_dlp.extractor.youtube.pot.provider import PoTokenContext, PoTokenRequest
        return PoTokenRequest(
            context=kw.pop("context", PoTokenContext.GVS),
            innertube_context={"client": {"clientName": client}},
            **kw,
        )

    def test_registered_with_ytdlp(self):
        from yt_dlp.extractor.youtube.pot._registry import _pot_providers
        self.assertIn("AndroidWebView", _pot_providers.value)

    def test_mints_for_the_visitor_data_binding(self):
        minted = []

        class Minter:
            def isAvailable(self):
                return True

            def mint(self, binding):
                minted.append(binding)
                return "dG9rZW4"

            def expiresAt(self):
                return 2_000_000_000

        android_pot.set_minter(Minter())
        response = self._provider().request_pot(self._request(visitor_data="CgtWaXNpdG9y"))
        self.assertEqual("dG9rZW4", response.po_token)
        self.assertEqual(2_000_000_000, response.expires_at)
        self.assertEqual(["CgtWaXNpdG9y"], minted)

    def test_rejects_non_web_clients_and_unavailable_minter(self):
        from yt_dlp.extractor.youtube.pot.provider import PoTokenProviderRejectedRequest
        with self.assertRaises(PoTokenProviderRejectedRequest):
            self._provider().request_pot(self._request(visitor_data="v"))

        class Minter:
            def isAvailable(self):
                return True

        android_pot.set_minter(Minter())
        with self.assertRaises(PoTokenProviderRejectedRequest):
            self._provider().request_pot(self._request(client="ANDROID", visitor_data="v"))


class UpdaterTest(unittest.TestCase):
    LIB = b"var lib = {};"
    CORE = b"function jsc(x) { return x; }"

    def setUp(self):
        import hashlib
        import zipfile

        import ytdlp_updater

        self.updater = ytdlp_updater
        self._purge = ytdlp_updater.purge_modules
        ytdlp_updater.purge_modules = lambda: None  # keep this process's yt_dlp intact
        self.addCleanup(setattr, ytdlp_updater, "purge_modules", self._purge)
        self.tmp = tempfile.mkdtemp(prefix="updater-")
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.root = os.path.join(self.tmp, "updates")

        hashes = {
            "yt.solver.lib.min.js": hashlib.sha3_512(self.LIB).hexdigest(),
            "yt.solver.core.min.js": hashlib.sha3_512(self.CORE).hexdigest(),
        }
        self.zipapp = os.path.join(self.tmp, "yt-dlp")
        with open(self.zipapp, "wb") as raw:
            raw.write(b"#!/usr/bin/env python3\n")  # release zipapps carry a shebang prefix
            with zipfile.ZipFile(raw, "a") as z:
                z.writestr("__main__.py", "")
                z.writestr("yt_dlp/__init__.py", "")
                z.writestr("yt_dlp/version.py", "__version__ = '2099.01.01'\n")
                z.writestr("yt_dlp/extractor/youtube/jsc/_builtin/vendor/_info.py",
                           f"VERSION = '9.9.0'\nHASHES = {hashes!r}\n")
        self.wheel = self._wheel(self.LIB)

    def _wheel(self, lib):
        import zipfile
        path = os.path.join(self.tmp, f"ejs-{len(os.listdir(self.tmp))}.whl")
        with zipfile.ZipFile(path, "w") as z:
            z.writestr("yt_dlp_ejs/__init__.py", "")
            z.writestr("yt_dlp_ejs/yt/solver/lib.min.js", lib)
            z.writestr("yt_dlp_ejs/yt/solver/core.min.js", self.CORE)
        return path

    def test_inspect_reads_versions_without_running_release_code(self):
        meta = json.loads(self.updater.inspect_zipapp(self.zipapp))
        self.assertEqual({"version": "2099.01.01", "ejs_version": "9.9.0"}, meta)

    def test_install_activate_and_reject(self):
        self.assertEqual("2099.01.01", self.updater.install(self.root, self.zipapp, self.wheel))
        staged = os.path.join(self.root, "2099.01.01")
        self.assertTrue(os.path.isfile(os.path.join(staged, "yt_dlp", "version.py")))
        self.assertTrue(os.path.isfile(os.path.join(staged, "yt_dlp_ejs", "yt", "solver", "core.min.js")))
        self.assertFalse(os.path.exists(os.path.join(staged, "__main__.py")))
        try:
            self.assertEqual("2099.01.01", self.updater.activate(self.root))
            self.assertEqual(staged, sys.path[0])
        finally:
            self.assertEqual("2099.01.01", self.updater.reject_active(self.root))
        self.assertNotIn(staged, sys.path)
        self.assertIsNone(self.updater.activate(self.root), "a rejected release stays inactive")

    def test_ejs_scripts_must_match_the_release_pin(self):
        with self.assertRaises(self.updater.UpdateError):
            self.updater.install(self.root, self.zipapp, self._wheel(b"tampered"))
        self.assertIsNone(self.updater.active_version(self.root))

    def test_version_ordering(self):
        self.assertLess(self.updater.version_tuple("2026.08.19"), self.updater.version_tuple("2026.08.19.1"))
        self.assertLess(self.updater.version_tuple("2026.08.19"), self.updater.version_tuple("2026.10.02"))


class ImportEverythingTest(unittest.TestCase):
    """Every module in the shipped (trimmed) package imports under the Android shims.

    A [drop] that removes something still imported, or a shim that breaks a module, would
    otherwise only fail on a device when that code path runs.
    """

    OPTIONAL = {
        "curl_cffi", "websockets", "requests", "urllib3", "secretstorage", "brotli",
        "brotlicffi", "Cryptodome", "Crypto", "mutagen", "xattr", "certifi", "yt_dlp_ejs",
    }

    def test_every_module_imports(self):
        import importlib
        import pkgutil

        import yt_dlp

        failures = []
        for mod in pkgutil.walk_packages(yt_dlp.__path__, "yt_dlp."):
            name = mod.name
            if name.startswith("yt_dlp.__pyinstaller"):
                continue
            try:
                importlib.import_module(name)
            except ImportError as e:
                # Optional backends raise ImportError("<dep> is not installed") without e.name.
                missing = e.name.split(".")[0] if e.name else str(e).split(" ")[0]
                if missing not in self.OPTIONAL:
                    failures.append(f"{name}: {e!r}")
            except Exception as e:  # noqa: BLE001 - any other failure is a real break
                failures.append(f"{name}: {e!r}")
        self.assertEqual([], failures)


import android_net  # noqa: E402
import android_pot  # noqa: E402
import android_shims  # noqa: E402
import android_webview  # noqa: E402


if __name__ == "__main__":
    unittest.main(verbosity=2)
