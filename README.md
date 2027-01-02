# FlameTV — Android TV / phone streaming client + Python host stack

FlameTV is two cooperating parts:

1. **Android app** (`app/`, Kotlin + Jetpack Compose for TV/phone): browses
   libraries and catalogues, indexes metadata into Room, and streams video
   through Media3/ExoPlayer with a LibVLC fallback. It keeps **no permanent
   copy of videos** on a TV: only Room metadata plus a bounded transient
   playback cache (350 MB) and a 30 MB Coil poster cache.
2. **Host stack** (`server-tools/`, Python on Termux/Linux): serves the
   library over HTTP Range, resolves and streams torrents via TorrServer,
   talks to TorBox, runs Stremio-style addon resolution and AI re-ranking,
   optionally downloads with Transmission, and exposes remote-control/update
   helpers on one authenticated port.

The same APK runs on phones and Android TV. A role gate
(`automation/DeviceRole.kt`) makes TVs streaming-only: only the phone build
may queue permanent downloads or paste magnets.

## Architecture at a glance

```
                        home LAN / VPN / tunnel
   ┌──────────────────────────────────────────────────────────────┐
   │ Android TV / phone (single APK, role-gated)                  │
   │  Compose TV UI · Room · DataStore · OkHttp · Coil 30 MB      │
   │  ExoPlayer (Media3 + FFmpeg audio) ──fallback──► LibVLC      │
   │  TorBoxClient ──────────────► api.torbox.app (works standalone)
   └───────────────┬──────────────────────────────────────────────┘
                   │ HTTP Range / JSON API on :8000 (token/Basic auth)
                   │ plain HTTP only on private/LAN/loopback; HTTPS remote
   ┌───────────────▼──────────────────────────────────────────────┐
   │ Host: serve_library.py (:8000)                               │
   │  library listings + Range files · transcode (ffmpeg)         │
   │  /api/resolve · /api/remote · /api/torbox · /api/ai · /stream│
   │  forward proxy for Wi-Fi Direct clients (same-/24 only)      │
   │                                                              │
   │  ├─ flametv_streams.py ──► TorrServer 127.0.0.1:8090        │
   │  │      temporary torrents, Range proxy, GC                 │
   │  ├─ torbox_torrents.py ──► TorBox API (cached/direct links) │
   │  ├─ stremio_addons.py / archive.org / YTS / TPB /           │
   │  │   TorrentClaw  ──► candidate ranking + TorBox upgrade    │
   │  ├─ ai_assistant.py ─────► Groq/Kilo-compatible LLM         │
   │  ├─ download_requests.py ► Transmission 127.0.0.1:9091      │
   │  └─ auto_sync / privacy_guard / maintenance helpers         │
   │                                                              │
   │  optional: multi-torrserver addon (:7000) ──► TorrServer     │
   └──────────────────────────────────────────────────────────────┘
```

## 1. Android app

### Screens and role gate

Navigation rail (`MainActivity.kt`):

- **Search**, **Home**, **Discover**, **My Library**, **Movies**, **TV Shows**,
  **Sync Library** — available on both phone and TV.
- **Add Torrent** and **TV Remote** — phone only.
- **TorBox Auth** — shown until TorBox is authorized.
- **Settings** (`AISettingsScreen`) — AI/playback status and optimization.

UI is D-pad first but touch-capable: every screen requests initial focus and
draws a visible focus state on cards/buttons/rows. Discover opens a title
detail sheet with Play / Download / Stream actions; Play is enabled when the
title exists in the library, Download queues a permanent copy on the phone,
and Stream starts temporary playback through the host.

Android TV detection uses `uiMode`/leanback features; TVs refuse queue writes
and never advertise their empty library folder.

### Library sync and discovery

- `MediaRepository.syncVirtualFolder()` crawls the host's HTML/WebDAV index
  with Jsoup (`VirtualFolderCrawler`), parses filenames with
  `TorrentFilenameParser` (title/year/season/episode + MIME), upserts Room
  rows while preserving progress, and enriches posters/backdrops/episodes
  from TMDB.
- Incomplete host downloads (`/library/torrents`) are indexed as placeholders
  with a `download://` URL so an in-progress title can be streamed early.
- `FlameServer.kt` centralizes the canonical port and prewired hosts
  (Debian library host, phone LAN/direct/hotspot addresses, loopback).
  Cross-device legacy `:8100` URLs are normalized to `:8000`; site-local
  hosts keep their port so an embedded server remains reachable on a LAN.
- `autoSetupAndSync()` runs on launch and every minute. It tries the saved
  server, probes the library host and known LAN bases, falls back to mDNS
  discovery (`_flametv._tcp`, token in TXT when enabled), and finally this
  device's own embedded server.
- `EmbeddedHttpServer` on **:8100** is the built-in foreground service
  (`MediaServerService`): loopback + site-local IPv4 binds only, GET/HEAD,
  Range support, canonical-path containment, connection/header caps, Basic
  auth via explicit credentials or a random mDNS-advertised auto-token.
- Discover combines TMDB rails, keyless providers (YTS, TVmaze), Stremio
  addon sources from the host, and local/Internet playback options.

### Playback

`PlayerScreen.kt` owns one active player at a time
(`ActivePlayerRegistry` releases any previous ExoPlayer/VLC session).

- **ExoPlayer (Media3 1.7.1)** is primary: explicit MIME per extension,
  resume seek only after `STATE_READY`, D-pad seek/audio/subtitle controls,
  progress saved every 10 s, PiP/media session, diagnostics HUD, audio/subtitle
  delay, aspect ratio, sleep timer, speed, prebuffer tuning and optional
  no-buffer mode. Pausing does not stop read-ahead: the load control keeps
  filling to its time target (bounded by the byte budget) and disk prefetch
  continues through the cache up to the configured cushion. The Jellyfin
  `media3-ffmpeg-decoder` handles AC-3/E-AC-3/DTS/TrueHD etc. in software.
- **LibVLC** is the automatic fallback when ExoPlayer cannot prepare/play the
  source (10-bit/AV1/unusual codecs), with the same track and seek controls.
- **Transient transport** (`StreamTransport.kt`): one pooled OkHttp client,
  15 s connect / 30 s read timeouts, retry/backoff on 429/5xx, and a single
  `SimpleCache` capped at 350 MB under the app cache directory; cleared when
  free storage drops below 500 MB. Resolved TorBox `requestdl` URLs are cached
  in memory for 2.5 h.
- **Auto transcode path**: a tightly gated `?tr=1&w=<width>&start=<ms>`
  request to the host is used when playback is impossible on the device
  (decoder error before first READY + hard codec, or manual retry). Transcode
  is live fragmented MP4 with all audio converted to stereo AAC and text subs
  to mov_text; there is no live seek, the start offset is baked into ffmpeg.
- **Autoplay/Next Episode**: library episodes advance via Room ordering;
  TorBox episodes are grouped from cloud items and resume from per-URL saved
  positions.

### TorBox and Internet streams

- `TorBoxClient` talks directly to `https://api.torbox.app` for cloud
  listings, device-code auth, cache checks and direct links, so TorBox
  playback still works when the host is off.
- When a host is present, `/api/torbox/key` and `/api/torbox/library` let the
  host supply the same key/cloud list to LAN/direct clients that lack a route.
- `/api/resolve` returns ranked Internet candidates (addons, archive.org,
  YTS, TPB, TorrentClaw, TorBox upgrades); the app probes/ranks them, tries
  candidates in order, and falls through on dead sources. Magnets become
  temporary host TorrServer sessions.

### Remote control, cast and updates

- Phone **TV Remote** posts allowlisted commands to `/api/remote/send`; the TV
  long-polls `/api/remote/poll?since=<seq>` via `RemoteBridge` and dispatches
  real key events or playback controls. Cast sends a `cast` command with a URL
  over the same channel; UDP is also used for direct-link force-update/cast.
- Updates come from GitHub Releases over HTTPS only, with an allowed-host
  check on every redirect, size cap, SHA-256 verification and a LAN mirror
  fast path (`/FlameTV.apk` + `/flametv-version.json`) validated by the same
  hash. Android still requires the final system install confirmation.

## 2. Host stack (`server-tools/`)

### Ports and trust boundary

| Port | Service | Binding / exposure |
| --- | --- | --- |
| `:8000` | `serve_library.py` | Explicit LAN/private IP + loopback (Termux scripts); refuses `0.0.0.0` unless `FLAMETV_ALLOW_WILDCARD_BIND=1`. All app APIs, library streaming, proxy and remote control live here. |
| `:8100` | Android embedded server | Loopback + site-local IPv4 only inside the app. Finished files + APK bootstrap fallback. |
| `:8090` | TorrServer | `127.0.0.1` only; proxied through `:8000`. |
| `:7000` | `multi-torrserver` Stremio addon | Optional standalone service (default config `0.0.0.0`; bind privately). Proxies to `:8090`. |
| `:9091` | Transmission RPC | `127.0.0.1` only. |
| `:1080` | legacy SOCKS5 proxy helper | Optional direct-link helper; same-/24 ACL, never public. |

### `serve_library.py` (`:8000`)

The single host entry point. It provides:

- Directory listings in the format `VirtualFolderCrawler` understands and
  single-Range file serving (`206`/`416`) across one or more served roots.
- Dot-prefixed paths (`.requests/`, `.incoming/`) are hidden and return 404.
- **`/stream/candidates`, `/stream/start`, `/stream/status`, `/stream/stop`,
  `/stream/<sid>/<file>`** for temporary torrent sessions.
- **`/api/resolve`** for cross-source search/ranking, **`/api/ai/*`** for
  title cleanup and A/V sync estimation, **`/api/addons*`** for addon
  registry/health, **`/api/torbox/*`** for key/library/device-code helpers,
  **`/api/remote/*`** for TV remote long-polling, **`/api/library/*`** for
  version fingerprinting/SSE change push and incomplete torrents.
- **`?tr=1`** on a library/stream file to upload a live ffmpeg transcode.
- **`/download`**, **`/install`**, **`/FlameTV.apk`**,
  **`/flametv-version.json`** for APK bootstrap/mirroring (`/install` is
  local-client only; `/FlameTV.apk` is deliberately auth-exempt like the
  GitHub release asset).
- **Forward proxy** for Wi-Fi Direct TVs: same-/24 clients can send absolute
  HTTP URIs and CONNECT tunnels to the internet through `:8000`; private/
  loopback/link-local/metadata proxy targets are rejected. A background
  health watchdog exits for supervisor restart, and a transcode reaper kills
  stalled/orphan ffmpeg processes.

State and logs live in `$HOME` (or `FLAMETV_HOME`): automation config,
queue/pidfiles, TorrServer data, stream temp folders and `flametv-*.log`.

### Torrent "Play now" pipeline

`flametv_streams.py` is imported by `serve_library.py` (no separate port):

1. `download_requests.py` resolves a title from a pasted magnet, configured
   JSON API sources, RSS feeds or Stremio addons.
2. The selected magnet/torrent is added to **TorrServer** on loopback with a
   per-stream temporary folder, prioritising the pieces the player reads.
3. `serve_library.py` proxies Range requests to TorrServer and streams the
   response; player buffer health telemetry can kick an ahead chunk when the
   TV buffer drains.
4. `stop()` drops the torrent and deletes temporary data. `gc()` clears idle
   (30 min) or old (6 h) sessions; a storage budget/free-space reserve limits
   new temporary torrents. TorrServer uses a small in-memory/disk cache by
   default (`torrserver_use_disk` / `torrserver_cache_bytes` in
   `flametv-automation.json`).

Library (incomplete) torrents can also be attached by hash for early playback
without modifying the permanent Transmission download.

### Download automation (phone only)

- Phone **Discover** and **Add Torrent** write JSON lines to
  `<media_dir>/.requests/queue.jsonl`; TVs never write this queue.
- `download_requests.py` matches a request against RSS/json-API sources or
  uses the pasted magnet, then adds it to Transmission with the library folder
  as `download-dir` and `<media_dir>/.incoming` as incomplete-dir.
- `auto_sync_torrents.py` finalizes/moves completed files safely (atomic
  rename on the same filesystem), removes duplicate copies and moves sidecar
  subtitles.
- `torrent_privacy_guard.py` hardens Transmission: random listen port,
  UPnP/NAT-PMP off, DHT/PEX/LSD off, loopback RPC check, optional SOCKS5 or
  VPN kill-switch mode with a status file shown by the app.
- `setup_all.sh` installs/configures/starts the whole Termux stack
  idempotently and installs a Termux:Boot entry; it never overwrites an
  existing `flametv-automation.json`. `keep_termux_alive.sh` and
  `flametv_maintenance.py` handle wake-lock, dead service recovery and
  orphan reaping.

### Multi-source resolution and optional addon

- `stremio_addons.py` queries enabled Stremio addon manifests in parallel
  with health/circuit-breaker state and caches manifests/results.
- `archive_org_torrents.py`, `yts_torrents.py`, `thepiratebay_torrents.py`,
  `torrentclaw_torrents.py` add title-search sources (all fail-fast).
- `torbox_torrents.py` batch-checks cache and upgrades magnets to TorBox
  direct links before playback; `ai_assistant.py` optionally rewrites queries
  and re-ranks candidates via a configured OpenAI-compatible endpoint (local
  heuristics remain when no key/health).
- `multi-torrserver/` is a separate Flask Stremio addon on `:7000` that
  aggregates Torrentio/MediaFusion/TorrentsDB/Orion and returns streams
  pointed at `TORRSERVER_URL` (default `http://127.0.0.1:8090`). It is not
  required by the Android app; it is an optional external/Stremio integration.

## 3. Playback paths

| Source | Path |
| --- | --- |
| **Library file** | Host `:8000/<file>` Range → ExoPlayer/VLC. Local phone files may also play from `file://`. |
| **Play-now torrent** | App `POST /stream/candidates` → picks candidate → `POST /stream/start` → host adds magnet to loopback TorrServer → app plays `GET /stream/<sid>/<file>` (Range proxied). Session stopped on exit. |
| **TorBox cloud** | App resolves cached magnet/file via `api.torbox.app` → direct HTTPS CDN URL → bounded cache playback. Works without the host. |
| **Internet resolve** | App/host query addons/sources via `/api/resolve` → direct URL or magnet → as above; fallback candidates tried in order. |
| **Unsupported codec** | App retries with `?tr=1&w=...&start=...` on the host ffmpeg; fragmented MP4, no live seek. |

## 4. Security model

Report vulnerabilities privately per [SECURITY.md](SECURITY.md); do not open a
public issue.

- **No public HTTP exposure / no port forwarding.** Host scripts bind
  loopback and specific private LAN/P2P addresses; `serve_library.py` refuses
  wildcard binds unless explicitly overridden. TorrServer and Transmission
  stay on loopback. Internet access to the host should be only through a
  private VPN/overlay (e.g. Tailscale/WireGuard) or a TLS reverse proxy/tunnel
  with auth; use HTTPS for any public hostname.
- **App credentials only go to safe destinations.** `PrivateHosts.kt` allows
  plain HTTP and Basic/auth headers only to loopback/private/LAN names or
  over HTTPS; `network_security_config.xml` trusts system CAs only and
  backups are disabled. Public plain-HTTP server URLs are refused.
- **Host server auth** (`serve_library.py`):
  - Shared token from `FLAMETV_AUTH_TOKEN` or `~/.flametv_auth_token`
    (the phone can generate and push it to a local host via
    `POST /api/auth/token`). Private/LAN/loopback/CGNAT peers are
    auto-authorized; non-local clients must send `Authorization: Bearer
    <token>` (or `?token=` on stream URLs). Credential-handing/state-changing
    endpoints use a stricter `_require_token` check.
  - Without a token, optional HTTP Basic auth (`FLAMETV_USER` /
    `FLAMETV_PASSWORD` or `--password-file`) applies.
  - App `serverUrl` is the primary LAN/local base and `remoteServerUrl` is
    the fallback remote/VPN/TLS base (`StreamClient` probes the primary and
    falls back when unreachable).
  - **Important:** the token check trusts the socket peer's private address.
    A reverse proxy running on the same host/LAN would make remote clients
    look local and bypass the token unless the proxy enforces its own auth.
    Do not expose `:8000` directly, and keep remote entry behind a trusted
    VPN/TLS proxy.
- **Embedded app server (`:8100`)** uses explicit Basic credentials or a
  random per-install auto-token advertised in mDNS TXT only while no explicit
  password is set. mDNS lets same-Wi-Fi FlameTV clients pair automatically;
  it is not protection against a hostile device already on your Wi-Fi—set an
  explicit password on untrusted networks.
- **Path and queue isolation.** Both servers hide/reject dot-prefixed path
  segments, so queued magnets in `.requests/` are never served. Canonical
  path checks block traversal/sibling-prefix escapes. Transcode input paths
  are re-checked against served roots.
- **Proxy/SSRF limits.** The `:8000` forward proxy is limited to the bind's
  `/24` (or loopback); outbound HTTP proxying keeps only loopback hairpin and
  TorBox targets and rejects private/metadata destinations. `ffprobe` URLs
  are restricted similarly.
- **Update integrity.** Update downloads require HTTPS to allowed GitHub hosts
  on every hop (or private LAN mirror), are size-capped, SHA-256-verified,
  and only then handed to the system installer.
- **Secrets stay out of git/logs.** Keep `TORBOX_API_KEY`, `AI_API_KEY`,
  `ORION_API_KEY`, `TORRENTCLAW_API_KEY`, `TMDB_API_KEY`, `FLAMETV_AUTH_TOKEN`
  and `FLAMETV_PASSWORD` in environment/files with restricted permissions.
  Never paste them into issues or commit them.

Residual risk: LAN streaming is plain HTTP, so on untrusted Wi-Fi a sniffer
can see traffic and Basic credentials. `?token=` stream URLs can appear in
logs. The `docker/` compose file is a **minimal library-only scaffold** that
currently maps `0.0.0.0:8000` and defaults a token—treat it as insecure until
you bind a private IP, set real credentials and add TLS/auth at a proxy.

## 5. Build, install and deploy

### Build (CI only)

Never build locally (especially on the phone/Termux). Every push/PR runs
`.github/workflows/build-apk.yml` on `ubuntu-latest` with JDK 17, Android SDK
35, Gradle 8.14.4, `./gradlew assembleRelease --no-daemon`; lint is
deliberately disabled for release because AGP 8.7.3's lint crashes on Kotlin
2.1. Pushing a `v*` tag also creates a GitHub Release with `FlameTV.apk`.

- Every shipped app change must bump **both** `versionCode` and `versionName`
  in `app/build.gradle.kts`.
- CI decodes the stable release keystore from `FLAMETV_KEYSTORE_*` secrets to
  `flametv-release.p12` (gitignored). Without it, builds fall back to debug
  signing; installs signed with a different key cannot update in place.
- `TMDB_API_KEY` and `TORBOX_API_KEY` are baked into `BuildConfig` when set;
  values typed in the app override them.

Sideload:

```bash
adb connect <TV_IP>:5555
adb install -r FlameTV.apk
```

### Termux / Linux host

```bash
sh server-tools/setup_all.sh
```

This sets up the library server (`:8000` on LAN/P2P/loopback interfaces),
loopback Transmission (`:9091`), loopback TorrServer (`:8090`), the queue
worker, auto-sync and boot persistence, and verifies live endpoints. Re-running
is idempotent; edit `~/flametv-automation.json` for RSS/API/addon sources.
Point `FLAMETV_MEDIA_DIR` at an SD card/network mount if internal storage
should stay free; the tiny request queue remains at
`/storage/emulated/0/FlameTV/.requests/queue.jsonl`.

For a Linux/NAS host, run `serve_library.py` bound to the NAS LAN/VPN address
with `--directory` (repeatable), the needed env secrets, and TorrServer on
loopback plus any download worker; `docker/` currently packages only the
library container (see the caveat above). On Android, Docker cannot run
inside Termux—run the native scripts instead.

### Wi-Fi Direct / no-router mode

The phone can become the Wi-Fi Direct group owner (`192.168.49.1`); the
TV auto-joins, uses `http://192.168.49.1:8000`, binds its process to the p2p
network (`AppNet.kt`), and routes internet hosts through the phone's `:8000`
HTTP proxy. The embedded `:8100` server is the first-install/APK bootstrap
fallback. The phone never binds its VPN interfaces into the LAN server.

### Termux survival

Install Termux/Termux:Boot from F-Droid or GitHub (not Play Store), set
battery usage to Unrestricted, lock Termux in Recents, and optionally run:

```bash
adb shell settings put global max_phantom_processes 2147483647
```

`keep_termux_alive.sh --open-settings` checks/restarts services and prints the
remaining privileged steps.

## 6. Project layout

```
app/src/main/java/com/flametv/
├── MainActivity.kt                  # Compose TV nav/rail + global media keys
├── FlameTVApplication.kt            # Coil 30 MB disk cache
├── BootReceiver.kt                  # restart host server on boot
├── automation/
│   ├── DeviceRole.kt                # TV vs phone capability gate
│   └── DownloadRequests.kt          # .requests/queue.jsonl writer
├── data/
│   ├── database/                    # Room entities/DAO/database
│   ├── network/                     # TMDB, crawler, StreamClient, TorBoxClient,
│   │                                # ExternalCatalog, PrivateHosts, ...
│   ├── parser/TorrentFilenameParser.kt
│   └── repository/                  # MediaRepository, preferences/settings
├── player/                          # ExoPlayer/stream transport, candidates,
│                                    # resolver, prober, ranker, RemoteBridge
├── server/                          # FlameServer, EmbeddedHttpServer (:8100),
│                                    # MediaServerService, DirectLink/AppNet,
│                                    # ServiceDiscovery, ServerAuth
├── ui/                              # theme, components, screens, player UI
└── update/UpdateChecker.kt          # verified GitHub/LAN auto-update

server-tools/
├── serve_library.py                 # :8000 library/API/stream/proxy host
├── flametv_streams.py               # TorrServer session pipeline + GC
├── torbox_torrents.py               # TorBox cache/direct-link helper
├── download_requests.py             # queue worker → Transmission
├── stremio_addons.py                # addon registry/fetch/health
├── archive_org_torrents.py, yts_torrents.py,
│   thepiratebay_torrents.py, torrentclaw_torrents.py
├── ai_assistant.py                  # optional query rewrite/ranking/AV sync
├── auto_sync_torrents.py            # finalize downloads into library
├── torrent_privacy_guard.py         # Transmission hardening/VPN mode
├── media_binds_watcher.py           # transient LAN/P2P :8000 binders
├── direct_proxy.py                  # same-/24 CONNECT proxy
├── setup_all.sh / start_*.sh / keep_termux_alive.sh / flametv_maintenance.py
└── multi-torrserver/                # optional Stremio addon (:7000)

docker/                              # minimal library-only container scaffold
.devcontainer/                       # cloud dev helper (not permanent hosting)
scripts/harden_flametv.sh            # Debian host UFW/env hardening helper
```

Plain HTTP LAN streaming is enabled in `network_security_config.xml` for
private hosts only, with system trust anchors and no backups; credential and
URL gating lives in `PrivateHosts.kt` and the network clients.
