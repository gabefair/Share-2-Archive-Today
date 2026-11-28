# Vendored yt-dlp

yt-dlp lives at [`https://github.com/yt-dlp/yt-dlp`](https://github.com/yt-dlp/yt-dlp) under `third_party/yt-dlp`. The submodule is never edited (the build does not even write `lazy_extractors.py` into it). Every Android change is declared in [`ytdlp/android_deltas.toml`](ytdlp/android_deltas.toml). Behavioural changes are runtime shims and plugins, so they apply equally to the bundled release and to one installed by the in-app updater.

## Pinned release

On every `:ytdlp` / app build, Gradle runs:

```bash
python3 tools/sync_ytdlp.py --ensure
python3 tools/trim_ytdlp.py --out ytdlp/build/generated/ytdlp
```

`--ensure` checks out the tag in [`ytdlp/YTDLP_PIN`](ytdlp/YTDLP_PIN) so FOSS/F-Droid builds are reproducible. Every download records the yt-dlp version it actually ran in its provenance manifest.

| Env / flag | Effect |
|------------|--------|
| *(none)* | Use `ytdlp/YTDLP_PIN` |
| `S2A_YTDLP_TAG=YYYY.MM.DD` | Force that tag |
| `S2A_YTDLP_LATEST=1` | Query GitHub for the newest release tag |
| `sync_ytdlp.py --tag` / `--latest` | Deliberate bump: rewrite the pin, sync EJS, write the delta report |
| `sync_ytdlp.py --report` | Rewrite [`ytdlp/UPSTREAM_DELTA.md`](ytdlp/UPSTREAM_DELTA.md) for the current pin |
| `-Ps2a.ytdlpRuntimeUpdates=false` | Build without the in-app yt-dlp updater |

A bump also vendors the matching `yt-dlp-ejs` wheel under `third_party/yt-dlp-ejs/`. The report lists upstream commits touching declared paths, AST signature diffs of the internal APIs we call, any change to the release signing key, packaged-size delta, and the EJS version.

[`.github/workflows/ytdlp-bump.yml`](../.github/workflows/ytdlp-bump.yml) runs `sync_ytdlp.py --latest` weekly, runs the trimmed-package and JVM tests, and opens a PR whose body is `UPSTREAM_DELTA.md`.

## Keeping the deltas small

[`ytdlp/android_deltas.toml`](ytdlp/android_deltas.toml) is the only list. Preference for a new Android swap:

1. **plugin**: a public yt-dlp extension point. `android_jsc.py` (JS challenge provider), `android_pot.py` (PO token provider), `android_net.py` (networking RequestHandler).
2. **shim**: a runtime patch in `android_shims.py` that raises `ShimTargetMissing` if what it replaces is gone. `subprocess`/`pty` stubs, every `ExternalFD` reports unavailable, `PhantomJSwrapper` becomes `android_webview.WebViewPhantomJSwrapper`.
3. **drop**: build-time removal of unused files (`__main__.py`, `__pyinstaller`). Build-time stubs are no longer allowed; `trim_ytdlp.py` fails on a `[[stub]]` entry.

Never rewrite files inside the submodule. Extractors are not trimmed: with lazy extractors they cost APK bytes, not memory, and removing them would make upstream diffs harder to read. `:ytdlp:check` imports every module of the shipped tree under the shims (`ImportEverythingTest`), so a drop that breaks an import fails the build rather than a device.

**No site / adult filtering.** The FOSS download build keeps the full extractor set. `ytdlp_bridge` sets `age_limit: None`. The Play flavor has no download feature and does not ship yt-dlp.

## Runtime yt-dlp updates

YouTube breaks extraction every few weeks; F-Droid builds lag upstream fixes. History → More → *Update yt-dlp* (`YtDlpUpdater.kt` + `ytdlp_updater.py`):

1. Fetch the latest GitHub release; skip unless newer than what is running.
2. Verify `SHA2-256SUMS.sig` (OpenPGP v4 RSA, `OpenPgpVerifier.kt`) against yt-dlp's signing key, copied into the APK from the pinned submodule's `public.key` at build time.
3. Check the `yt-dlp` zipapp against its signed SHA-256 line.
4. Read the EJS version the release pins (from the zip, without running it), download that `yt-dlp-ejs` wheel from PyPI, check PyPI's digest, then check the solver scripts against the release's own SHA3-512 pins.
5. Stage under `files/yt-dlp/updates/<version>/`, put it first on `sys.path`, purge and re-import, re-apply the shims and plugins. If anything fails to import, the release is rejected and the bundled one is restored.

*Use the yt-dlp bundled with the app* deletes the staged release. Stores whose policy forbids downloading code build with `-Ps2a.ytdlpRuntimeUpdates=false`.

## YouTube: JS challenges and PO tokens

`AndroidSandboxJCP` (`android_jsc.py`) subclasses yt-dlp's EJS provider and runs the vendored solver on the device's V8 through `JavaScriptSandbox` (`JsSandboxBridge`). Scripts are wrapped in a function scope so one isolate is reused across solves. Without a usable sandbox (some de-Googled WebView providers), scripts run in a hidden WebView (`HeadlessBrowser`).

`AndroidWebViewPTP` (`android_pot.py`) mints PO tokens: `PoTokenMinter.kt` loads BotGuard in a hidden WebView (`assets/po_token.html`, ported from bgutils-js), exchanges its snapshot for an integrity token, and mints per content binding. yt-dlp's built-in WebPO cache spec caches tokens.

## Bot checks, captchas and sign-in

yt-dlp does not solve captchas and neither does this app. When a site asks for a human ("Sign in to confirm you're not a bot", a Cloudflare interstitial), the failure is classified `BOT_CHECK` and the user can open it in `ChallengeActivity`, a real WebView on a dedicated profile. On Done, the site's cookies go into `files/yt-dlp/cookies.txt` (yt-dlp's `cookiefile`); for challenges, the WebView's User-Agent is bound to that site, since clearance cookies are only honoured for the browser that earned them. History → More also offers sign-in (YouTube or any site) and forgetting all sessions. yt-dlp warns that YouTube may flag accounts used this way; the UI says to use a throwaway account.

## Networking

`AndroidHttpEngineRH` (`android_net.py`) sends yt-dlp's own requests through the platform `HttpEngine` (`HttpEngineBridge.kt`): Chrome's TLS fingerprint, HTTP/2 and HTTP/3, one connection pool shared with media transfers. It is registered as the `chrome:android` impersonation target. Redirects and cookies are handled in Python so yt-dlp's semantics hold. Proxies, a source address, disabled TLS verification, client certificates, legacy SSL and cleartext hosts the platform refuses fall back to yt-dlp's urllib handler.

## Architecture

Python extracts, selects, and plans. Kotlin transfers, remuxes, and publishes. The interpreter is held only for extraction.

```text
probe  -> ytdlp_bridge.probe (presets via format_sort; info dict cached in memory)
job    -> ytdlp_bridge.resolve (probe reused if every stream is progressive with a signed
                                expiry >45 min away, else a fresh extract)
       -> NativeTransfer (HttpEngine): SHA-256 + response headers per stream as received
       -> ytdlp_bridge.download (comma selector) when the plan is not native
       -> StreamRemuxer (MediaExtractor -> Mp4Muxer / OggMuxer, padding reserved)
       -> VideoTranscoder (optional: H.264 -> AV1/HEVC hardware, Share/1080p only)
       -> ArchiveMediaEmbedder + Mp4MoovEditor (tags, chapters, HDR boxes, audio groups, in place)
       -> DownloadsPublisher (+ subtitles/thumbnail, original streams, manifest, proofs)
```

Background work is a user-initiated data-transfer `JobService`. A retryable network failure reschedules (3 attempts, 30 s exponential backoff). A 403 re-resolves once without rewriting metadata or refetching comments.

`NativeTransfer` streams four parallel Range chunks straight to their offset in the `.part` file. A retry asks only for the missing bytes of a chunk, and resume across attempts uses a chunk-state file. It also handles HLS media playlists (AES-128, `EXT-X-MAP`, byte ranges) and DASH fragment lists. A missing segment fails the download. Anything else (live, DRM, SAMPLE-AES, master playlists, DASH without fragments) goes to yt-dlp's downloader.

All video output is MP4. `StreamRemuxer` rebases timestamps on the earliest presentation time, so leading B-frames in open-GOP streams keep their own timestamps. It tags tracks with the language yt-dlp reported, keeps every audio track for Archive, and reserves `free` space after `ftyp` sized to the metadata coming next. `Mp4MoovEditor` then rewrites only the `moov` region: overwriting a trailing `moov`, or growing a leading one into the padding. `mdat` never moves and multi-GB files are never copied. Mp4Muxer writes `colr` but has no HDR10 static-metadata box, so the editor adds `SmDm`/`CoLL` (VP9) or `mdcv`/`clli` (others) from the source's static info.

## Download behaviour

### Presets

Three cards computed by yt-dlp's `format_sort`, plus Audio only. User fields are prepended to yt-dlp's defaults (which include `hdr:12`).

| Preset | Sort | Notes |
|--------|------|-------|
| Share | `hdr:sdr`, `res:480`, `vcodec:av01`, `acodec:opus`, `abr:96`, `+size` | ~70 kbps Opus on long speech videos |
| Share (compatibility) | `hdr:sdr`, `res:480`, `vcodec:h264`, `acodec:aac`, `+size` | checkbox on the Share card |
| 1080p | `hdr:sdr`, `res:1080`, `fps`, `vcodec:av01`, `acodec:opus` | |
| Archive | yt-dlp default (max res/fps/HDR) | + best audio per additional language (same codec family, no DRC), as alternate MP4 tracks |
| Audio only | `acodec:opus` | |

Share and 1080p offer *Shrink by re-encoding* only when the chosen video is H.264-class and the device has a hardware AV1 (preferred) or HEVC encoder. The re-encode is kept only if at least 15% smaller. Archive is never re-encoded.

### Extraction fallback

The Generic extractor gets a second chance only when a site extractor's scraping broke ("unable to extract", "no video formats", extractor bug). Login walls, bot checks, geo blocks, removals and 4xx are reported as such. The picker warns when Generic found the media, and provenance records `extraction.generic_fallback` and the site error.

### Archive integrity

- `skip_unavailable_fragments` is **off**; fragment and chunk parallelism is 4.
- Every stream is hashed as received (`source.streams[].sha256_as_received`) together with the origin's response facts (final URL, `Date`, `Last-Modified`, `ETag`, length, type, server).
- Optional *Also keep the original streams* publishes them unmodified under `<item>/Original streams/`.
- Subtitles and the thumbnail are published beside the video with matching names; info.json, description, comments and the log stay in app-private `archive_bundles/` (they can carry personal data) and are exported from History.
- Optional *Timestamp proof* sends only the manifest's SHA-256 to a Time-Stamp Authority (freetsa.org, then DigiCert) and to two OpenTimestamps calendars. It saves `<manifest>.tsr` (RFC 3161; the CMS signature is checked on device against the embedded TSA certificate) and `<manifest>.ots` (pending until Bitcoin confirms; run `ots upgrade`). Each calendar gets its own nonce, so calendars never see the manifest hash.
- Downloads land in `Download/Share2Archive/Downloaded Videos/<Title [id]>/`. Forgetting a download removes that folder including `Original streams/`.

## Rejected approaches

- **Reusing the probe for HLS/DASH.** Their URLs are often session-bound; only progressive URLs with a signed expiry are reused.
- **`+` as a download selector.** yt-dlp's merge guard aborts `+` without ffmpeg. `+` is safe for selection only. The yt-dlp downloader fallback uses the comma selector (`"137,140"`).
- **Copying the whole file to tag it.** Replaced by in-place moov editing with reserved padding.
- **A bundled QuickJS/Deno/PhantomJS binary.** APK size, and process spawning under Chaquopy. The WebView already has V8 and a DOM.
- **Automatic captcha solving services.** Against site terms; the user passes checks in the challenge WebView.
- **Re-encoding YouTube or Archive captures.** YouTube already serves AV1/VP9 from offline encoders; a phone's real-time encoder loses quality for little saving.

## Tests

```bash
./gradlew :ytdlp:check                       # JVM tests, host pytest, upstream TestFormatSelection + test_jsc + test_pot
./gradlew :ytdlp:connectedDebugAndroidTest   # remux, native transfer, JS sandbox (device/emulator)
./gradlew :app:connectedDevDebugAndroidTest  # UIDT schedule/cancel
./gradlew :app:checkFossApkSize              # foss release APK vs ytdlp/APK_SIZE_BUDGET (+3%)
```

`test_ytdlp_bridge.py` runs the trimmed yt-dlp against a local HTTP server: presets, multi-language audio, Generic-fallback policy, probe reuse, refresh without sidecars, site sessions, runtime shims, the HttpEngine handler (redirect cookies, errors, impersonation, urllib fallback), the PO token provider, the PhantomJS shim, the updater (staging, EJS hash pinning, rejection), and an import of every shipped module. The real V8 solve runs when `S2A_NODE` or `node` is on `PATH`.

JVM tests use real-world fixtures: a yt-dlp release's `SHA2-256SUMS` and signature (OpenPGP), a freetsa.org RFC 3161 token (imprint, nonce and CMS signature), OpenTimestamps calendar replies with the reference library's `.ots` output byte for byte, plus synthetic MP4s for the moov editor (trailing moov, padding, HDR boxes, alternate groups, chapters).

## NixOS builds

AGP's bundled `aapt2` is a generic Linux binary. On NixOS run Gradle under `steam-run` (or enable `nix-ld`):

```bash
./gradlew --stop
export S2A_BUILD_PYTHON="$PWD/.venv/bin/python3"   # Python 3.13, matching Chaquopy
steam-run ./gradlew :app:assembleFossDebug :app:assemblePlayDebug
```

The build Python must be 3.13 (`S2A_BUILD_PYTHON`, else `.venv`, else `python3.13` on `PATH`).

## Flavors

| Flavor | Contents |
|--------|----------|
| `play` | Archive + clipboard only (no Chaquopy), minSdk 23 |
| `foss` | Full download feature (default, arm64 only), minSdk 34 |
| `dev` | Full download + `x86_64` for emulators, minSdk 34 |
