# FlameTV — agent notes

Android TV/phone app (Kotlin + Compose for TV, Media3/ExoPlayer, Room) that
streams from a folder served by the phone. No video bytes are stored on the
TV. Full product/security description: `README.md` (verify against code;
code wins on conflict).

## Build: CI only, no tests

- Never build locally (especially not on the phone/Termux). Every push to
  `main` builds in GitHub Actions (`.github/workflows/build-apk.yml`:
  Ubuntu, JDK 17, Gradle 8.9 generated if wrapper missing, SDK 35,
  `./gradlew assembleRelease --no-daemon`), uploads `FlameTV.apk` artifact;
  pushing tag `v*` also makes a Release. Sideload that APK.
- No unit/instrumented tests, lint, or formatter config exist in the repo.
  Don't invent a test command; verification is CI compile + on-device.
- Lint is deliberately off for release (`app/build.gradle.kts`:
  `checkReleaseBuilds=false`) — AGP 8.7.3's bundled lint crashes on Kotlin
  2.1. That's a lint bug, not a code error; don't "fix" by re-enabling it.
- Every shipped change bumps **both** `versionCode` and `versionName` in
  `app/build.gradle.kts` together.
- Signing: stable release key is decoded in CI from `FLAMETV_KEYSTORE_*`
  secrets to `flametv-release.p12` at repo root (gitignored, never commit).
  `build.gradle.kts` resolves it via `rootProject.file(...)` — plain
  `file(...)` would resolve under `app/`. Absent keystore (forks/PRs) →
  debug signing fallback, build still succeeds. `TMDB_API_KEY` env is baked
  into `BuildConfig`; a key typed in Server Setup (DataStore) overrides it.

## Architecture (single module `:app`, one APK for phone + TV)

- Entry: `MainActivity.kt` (sole activity, `LEANBACK_LAUNCHER`) → Compose nav
  rail. `FlameTVApplication.kt` sets Coil's hard 30 MB disk cache — don't
  raise it; poster cache must stay tiny on the TV box.
- Role gate: `automation/DeviceRole.isTelevision()` (uiMode/leanback).
  Same APK on both; TVs stream only — permanent-download queue writes are
  phone-only (`canManageDownloads`). Discover/Play-now *is* allowed on TV
  (streams through the phone, stores nothing).
- Player is all of `ui/screen/PlayerScreen.kt` (~1100 lines): single-active
  `ActivePlayerRegistry` (claiming releases the previous ExoPlayer),
  explicit per-file MIME via `mimeTypeForFile` (servers may send
  `application/octet-stream`), resume-seek on `STATE_READY` only (seeking
  before READY gets dropped), auto-retry ≤2/burst, progress saved every 10s.
- Data sync: `MediaRepository.kt` crawl folder listings
  (`data/network/VirtualFolderCrawler.kt`, Jsoup) →
  `TorrentFilenameParser` (title/year/SxxExx *and* container MIME) → Room
  upsert preserving progress → TMDB enrich. Parser changes affect grouping
  *and* playback demuxing.

## Ports — the #1 confusion

- **`:8000` canonical cross-device server**: Termux `server-tools/serve_library.py`
  (Range 206/416 + `os.sendfile`, `/download`, Play-now `/stream/*`,
  `?tr=1` ffmpeg transcode, and HTTP proxy CONNECT/absolute-URI for internet
  — all on the same port). Includes incomplete titles.
- **`:8100` embedded APK server** (`server/EmbeddedHttpServer.kt` +
  `MediaServerService`, mDNS `_flametv._tcp.`): finished files only, no
  transcode/stream. Same-device loopback fallback + `/download` bootstrap.
- `server/FlameServer.kt` is the source of truth: prewired bases for
  direct-link and loopback; `normalize()` rewrites non-loopback `:8100`→`:8000`,
  loopback `:8100` stays. Changing the phone's IP means editing these
  hardcoded constants, not just discovery.
- Playback transcode (`?tr=1&w=<width>&start=<ms>`): live, **no seek**
  (offset baked into ffmpeg), always fragmented MP4. Auto-switch in
  `shouldAutoTranscode` is tightly gated: decoder error *before* first
  READY + hard codec (HEVC/AV1/VP9 by stream MIME or filename heuristic);
  never native H.264, never after READY. Manual button may offer it for
  other decoder failures. Don't loosen the auto gate — false positives
  froze H.264 playback before.
- Offline-first on the phone: `localLibraryFile()` plays an existing file
  in `/storage/emulated/0/FlameTV` via `file://`, bypassing servers.

## Phone host (`server-tools/`, runs live on this device)

- Live services run **copies in `$HOME`**, not the repo copies (e.g.
  `~/serve_library.py`). After editing `server-tools/*`, copy it to `$HOME`
  and restart by **pidfile only** (`start_media_server.sh`,
  `setup_all.sh [--skip-install|--no-restart]`, idempotent). Never
  `pkill -f serve_library` — it once matched the launching shell.
- `setup_all.sh` never overwrites `~/flametv-automation.json`.
  `FLAMETV_MEDIA_DIR` moves the library (SD/network), but the download
  queue stays at `/storage/emulated/0/FlameTV/.requests/queue.jsonl`.
- Termux gets killed by Android (phantom-process limit + LMK) — sessions
  and `opencode serve` die mid-work. Keep shell commands short/single-purpose;
  avoid huge `logcat -d` dumps and local Gradle/ffmpeg work (a runaway
  ffmpeg at ~400% CPU starves the box and invites LMK). Diagnose/fix with
  `server-tools/keep_termux_alive.sh`. In-app `settings put global
  max_phantom_processes 2147483647` and battery-whitelist commands are
  denied (need adb-shell/Shizuku uid) — print them, don't retry in-app.
  User-side only: Battery → Unrestricted, lock Termux in Recents.
- `docker/` is for a Linux/NAS host only (loopback :8000 by default);
  Docker does not run on the Android phone itself.

## Security invariants — don't weaken

- Never bind `0.0.0.0`: servers bind loopback + specific private IPs only.
  Never port-forward. Dot-prefixed path segments (`.requests/`) must stay
  404/hidden in listings.
- Cleartext HTTP is allowed only because private host streaming needs it
  (`network_security_config.xml`, system trust anchors only). Code must
  refuse plain HTTP to public hosts and send credentials only over HTTPS
  or to private/loopback hosts (`data/network/PrivateHosts.kt`, used by
  repositories, StreamClient, and the player interceptor).
- Wi-Fi Direct: `server/AppNet.kt` binds the TV process to the p2p network
  (default-network routing silently fails there, incl. dead-Ethernet
  boxes); private hosts bypass the proxy, internet goes via the phone's
  `:8000` proxy. Phone/group-owner is never bound.