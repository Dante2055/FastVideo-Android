# FastVideo for Android

<p align="center">
  <img src="docs/images/01-hero-banner-en.png" alt="FastVideo for Android" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/Dante2055/FastVideo-Android/releases/latest">
    <img src="https://img.shields.io/github/v/release/Dante2055/FastVideo-Android?color=18B368&label=Latest%20Release&logo=github" alt="Latest Release" />
  </a>
  <img src="https://img.shields.io/badge/APK%20Size-4.7%20MB-18B368" alt="APK Size 4.7 MB" />
  <img src="https://img.shields.io/badge/Platform-Android%2010%2B%20(API%2029--35)-3DDC84?logo=android&logoColor=white" alt="Android 10+" />
  <img src="https://img.shields.io/badge/Kotlin-1.9%2B-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Media3-ExoPlayer%201.5.1-0284C7" alt="Media3 ExoPlayer" />
  <img src="https://img.shields.io/badge/License-MIT-F59E0B" alt="MIT License" />
</p>

<p align="center">
  <b>English</b> &nbsp;|&nbsp; <a href="README_CN.md"><b>简体中文</b></a>
</p>

**FastVideo** is a **4.7 MB** open-source Android video app written in Kotlin. It puts three tools in one place: a **web video sniffer browser**, a **1–32 thread HLS (`.m3u8`) / `.mp4` downloader**, and a **1x–8x local video player**.

No ads, no accounts, no analytics SDKs, and full **English / 简体中文** UI support.

---

## Features

### 1. Built-In Video Sniffer Browser

<p align="center">
  <img src="docs/images/02-browser-sniffer-en.png" alt="Built-In Video Sniffer Browser" width="100%" />
</p>

- **Automatic HLS, MP4 & Subtitle Detection**: Detects `.m3u8` playlists, direct `.mp4`/`.webm` links, and WebVTT/SRT/ASS subtitle tracks as pages load, groups available resolutions (`1080P / 720P / 480P / 360P`) with estimated file sizes, and marks resolutions you have already downloaded.
- **Per-Domain Desktop Site Mode (`PC`) & Edge-to-Edge Fullscreen**: Toggle Desktop Site mode from the `⋮` menu for sites that block mobile browsers or serve higher bitrates on desktop (remembered per domain), and enjoy true edge-to-edge immersive HTML5 video fullscreen with automatic `16:9` / `9:16` orientation handling.
- **Short Ad-Clip Filtering**: Sorts detected streams by duration so the main video stays on top; once a full video (`≥ 60s` or `≥ 20 MB`) is found, short preview/ad clips (`≤ 15s`) are hidden automatically.
- **Ad & Popup Blocking**: Blocks common ad domains, tracking scripts, and floating overlay traps while keeping normal user-clicked links working.
- **Play Without Downloading**: Tap **Play** in the sniff panel to stream any detected resolution (with online subtitles) directly in the built-in player without saving to disk.
- **Tabs & Bookmarks**: One-tap star button in the top toolbar plus multi-tab switcher and drag-to-reorder bookmarks.

### 2. 1–10 Task Download Queue & 1–32 Thread Engine

<p align="center">
  <img src="docs/images/03-downloader-engine-en.png" alt="1-32 Thread Downloader & Settings" width="100%" />
</p>

- **Configurable Download Queue (Default `5`, `1–10` Active Tasks)**: Queue multiple episodes at once; excess tasks wait automatically in FIFO order, hand off network slots immediately when a finished download enters local MP4 muxing, and support **Batch Multi-Select** (`Select All / Invert / Delete`), **Jump Queue**, and **Resume All / Pause All** from the card long-press menu.
- **Two Write Modes (Toggle in Settings)**:
  - **Streaming Direct-Write (Default)**: Writes HLS segments straight into the target `.mp4` as they arrive—no merge wait at the end and minimal extra disk usage (does not keep pause checkpoints).
  - **Resumable `.pack` Mode**: Turn off Streaming Direct-Write to save 64-segment checkpoints on disk so paused or interrupted downloads resume across app restarts, then merge in-process at full flash I/O speed via Media3 `TsExtractor`.
- **Lossless MP4 Soft-Subtitle Embedding**: Detected WebVTT/SRT/ASS subtitles can be muxed directly into the downloaded `.mp4` as selectable `tx3g` soft-subtitle tracks without re-encoding video.
- **Rate-Limit Backoff**: Choose `1 / 4 / 8 / 16 / 24 / 32` download threads per task; if a server returns `HTTP 403 / 429 / 503`, FastVideo cools down and probes at `1–2` threads automatically without changing your saved setting.
- **Jump Back to Source Page (`Source ›`)**: Every download remembers the webpage it came from. Tap `Source ›` on a task card (or long-press the card) to reopen that page if a signed video link expires.
- **Language, Updates & Sharing**: Switch between **Auto / 中文 / English**, check and install new GitHub Releases in-app, or share the project link from **About FastVideo**.

### 3. 1x–8x Hardware Video Player & Local Library

<p align="center">
  <img src="docs/images/04-hardware-player-en.png" alt="1x-8x Hardware Video Player" width="100%" />
</p>

- **1x–8x Playback with Audible Speech**: Speed menu (`1x / 2x / 3x / 4x / 6x / 8x`) plus press-and-hold temporary fast-forward (default `3x`, configurable in Settings). Speech stays pitch-corrected and audible even at `6x` and `8x`.
- **Live HW / SW Decoder & `CC` Subtitle Switch**: Uses hardware decoding by default for battery efficiency with a one-tap **HW / SW** toggle, an on-screen `CC` subtitle track switcher (for embedded `tx3g` or companion `.srt`/`.vtt`/`.ass` files), and a subtle top-right system clock & battery indicator.
- **Touch Controls & Playlist Drawer**: Quick jump bar (`10s / 1m / 10m`), double-tap center to pause/resume, double-tap sides to seek `15s`, horizontal swipe to scrub, vertical swipe for brightness/volume, and a right-side folder playlist drawer (`List Loop / Shuffle / Single Loop`).
- **Internal Storage + USB OTG Library**: Scans device folders and plugged-in Type-C USB drives / SD cards, filters out `< 1 MB` cache clips, lets you show or hide specific folders, supports long-press **Multi-Select Bulk Deletion** (with companion subtitle cleanup), and switches to a 2-column grid on tablets.

---

## Download & Install

1. Download the latest `FastVideo-vX.Y.Z.apk` from [**GitHub Releases**](https://github.com/Dante2055/FastVideo-Android/releases) (requires **Android 10 / API 29+**).
2. For later updates, open **`⋮ → About FastVideo → Check for Updates`** inside the app (or leave auto-check on launch enabled).

> **About Android Unknown-Source Warnings**:
> Release APKs are signed with the developer's RSA release key (APK Signature Scheme v1/v2/v3). Because FastVideo is distributed directly on GitHub rather than through commercial app stores, Android / Play Protect / OEM ROMs (HyperOS, ColorOS, OriginOS, etc.) may show a standard sideload warning on first install. The app runs entirely offline/locally except for websites you visit and GitHub Release update checks; storage access is used only to read local videos and write downloads to `/sdcard/Download/FastVideo`.

---

## Under the Hood

For developers interested in how the internals work:

- **4.7 MB Binary Size**: Built with R8 full-mode code/resource shrinking, a Baseline Profile, and `useLegacyPackaging = false` so DEX bytecode is `mmap`-loaded directly from the APK without duplicate extraction on disk. All UI views and icons are drawn with lightweight Android `View` layouts and custom `Canvas` vector paths rather than heavy third-party UI kits.
- **Zero-Re-encode HLS Remuxing**: `HlsSniffer` and `HlsMuxDownloader` handle Master/Media playlists, demuxed `#EXT-X-MEDIA:TYPE=AUDIO` audio/video tracks, CMAF/fMP4 (`#EXT-X-MAP` + `.m4s`), AES-128 CBC decryption, and `MpegTsSanitizer` stripping for segments disguised with fake PNG/JPEG/GIF headers—remuxing elementary streams into `.mp4` without transcoding. Direct `.mp4` URLs probe duration via a 64 KB HTTP `Range` read of the `moov/mvhd` box.
- **64-Segment `.pack` Format & 3-Stage Recovery**: In resumable mode, every 64 segments are compacted into one indexed `.pack` volume with an offset table and an 8-byte integrity trailer, avoiding thousands of small `.ts` files during final muxing. Bad segments go through three recovery steps: head/tail sync-byte verification → single-segment network re-fetch → byte-offset skip fallback.
- **High-Rate `MediaCodec` + `Sonic` Pipeline**: `PlayerActivity` enables asynchronous `MediaCodec` queueing with resolution-based `KEY_OPERATING_RATE` hints (`720P → 240fps`, `1080P → 120fps`, `4K → 60fps`), drops late non-reference frames at `≥ 4x` to prevent decoder stalls, and routes audio through Media3's `Sonic` time-stretcher.
- **Multi-Mirror Verified Updater**: `AppUpdater` probes GitHub's `releases/latest` API alongside `jsDelivr` / mirror-proxied `version.json` manifests for reliable reachability on restricted networks, fails over across multiple download mirrors automatically if a stream times out or stalls, verifies the `SHA-256` digest on the fly before accepting any APK, and launches the system package installer via `FileProvider`.

---

## Build from Source

Requires **JDK 17** (or **JDK 21**) and **Android SDK 35** (`minSdk = 29`).

```bash
git clone https://github.com/Dante2055/FastVideo-Android.git
cd FastVideo-Android

# Debug APK
./gradlew assembleDebug

# Release APK (falls back to debug signing if keystore.properties is not present)
./gradlew assembleRelease
```

To sign release builds with your own key, create an untracked `keystore.properties` in the repository root:

```properties
storeFile=keystore/release.jks
storePassword=your_store_password
keyAlias=fastvideo
keyPassword=your_key_password
```

---

## Project Structure

```text
app/src/main/java/com/jinbit/fastvideo/
├── FastVideoApp.kt                 # Application entry & global initialization
├── download/
│   ├── DownloadQueueScheduler.kt   # Bounded 1-10 task FIFO scheduler, priority jump & early mux slot handoff
│   ├── DownloadRepository.kt       # Queue persistence, bookmarks, desktop domains & app preferences
│   ├── DownloadService.kt          # Foreground download service, wake-lock & queue orchestration
│   ├── DownloadTaskFiles.kt        # Independent worker-awaited partial/output file cleanup guard
│   ├── HlsMuxDownloader.kt         # 1-32 thread HLS/MP4 downloader, stream-direct & .pack recovery
│   └── InProcessTsMuxSession.kt    # Zero-IPC Media3 TsExtractor in-process MP4 remuxing engine
├── model/
│   ├── LocalVideoScanner.kt        # MediaStore + filesystem (USB OTG / SD) video scanner
│   ├── Models.kt                   # Stream variants, task state & file path helpers
│   └── VideoLibraryStore.kt        # Persistent local video index for instant cold-start library loading
├── net/
│   ├── AdtsAacSanitizer.kt         # ADTS-to-raw AAC unpacker, B-frame PTS guard & 4-byte Annex-B/VCL normalizer
│   ├── AppUpdater.kt               # Multi-mirror release checker, SHA-256 APK downloader & installer
│   ├── DesktopSitePolicy.kt        # Per-domain Desktop UA / viewport spoofing policy
│   ├── HttpClients.kt              # Shared OkHttp pool & session header forwarding
│   ├── MpegTsSanitizer.kt          # Fake image-header stripper & TS/fMP4/AAC payload checks
│   └── StreamingMediaSupport.kt    # Disguised-TS DataSource & local/HLS track sanitizers
├── sniffer/
│   ├── AdBlocker.kt                # Domain/script ad blocker & popup guard
│   ├── HlsSniffer.kt               # Concurrent HLS playlist parser, subtitle sniffer & MP4/CENC prober
│   └── MediaRequestPolicy.kt       # Header sanitization, vertical/desktop main-video scoring & DRM check
├── subtitle/
│   ├── Mp4Tx3gMuxer.kt             # Lossless ISO-BMFF tx3g soft-subtitle track injector
│   ├── SubtitleDownloader.kt       # WebVTT/SRT/ASS/HLS subtitle fetcher & inline blob materializer
│   └── SubtitleParser.kt           # Multi-format cue parser, WebVTT/ASS tag cleaner & deduplicator
└── ui/
    ├── I18n.kt                     # Runtime Chinese/English localization helper
    ├── MainActivity.kt             # 3-tab shell, live language refresh & startup update check
    ├── BrowserViewController.kt    # Multi-tab WebView, JS media/subtitle bridge & Desktop mode
    ├── BrowserSheets.kt            # Unified facade for popovers, Settings & action sheets
    ├── PopoverHost.kt              # Multi-page popover stack, shared UI rows & Canvas vector icons
    ├── SettingsAndAboutSheets.kt   # Browser menu, Settings Center, About & auto-update sheets
    ├── BookmarkSheets.kt           # Tab switcher & drag-to-reorder bookmark manager
    ├── MediaActionSheets.kt        # Library scope/sort & download queue quick-action popovers
    ├── SniffBottomSheet.kt         # Resolution & subtitle picker (stream / download / link refresh)
    ├── DownloadsViewController.kt  # Download cards, queue rank display & inline 'Source ›' jump
    ├── VideosViewController.kt     # Local video search, folder visibility filter & tablet grid
    ├── ListSelection.kt            # Filtered-dataset multi-select state & stale-dialog guard
    ├── MultiSelectBar.kt           # Contextual multi-select header, summary footer & row indicators
    ├── SelectionTargets.kt         # Selection summary & confirmation identity comparators
    ├── LocalVideoDeletion.kt       # Background video & shared-safe companion subtitle deletion
    ├── VideoThumbLoader.kt         # Memory + disk cached video thumbnail loader
    ├── PlayerActivity.kt           # ExoPlayer UI, 1x-8x Sonic speed control & playlist drawer
    ├── PlayerPlaybackPolicy.kt     # Low-latency local buffer & keyframe-aligned seek policy
    ├── PlayerStatusCluster.kt      # Fullscreen top-right system clock & vector battery indicator
    ├── PlayerSubtitleController.kt # Embedded & external CC subtitle track selector & styling
    └── WebFullscreenHost.kt        # Edge-to-edge HTML5 webpage fullscreen host & aspect-ratio orientation
```

---

## Sponsor

FastVideo is free forever with zero ads, exclusively sponsored by [**Taojinniang Douchi (taojinniang.cn)**](https://taojinniang.cn/en/).

---

## Disclaimer & License

1. FastVideo is built for learning and researching streaming protocols, multi-threaded HTTP transport, and Android Media3 playback.
2. Please respect local laws and website terms of service. Only download videos you own or have permission to save.
3. Licensed under the [MIT License](LICENSE).
