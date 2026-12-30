# FlameTV — Netflix-style Android TV player for Walmart Onn 4K / 4K Pro

Native **Kotlin + Jetpack Compose for TV** app. It streams video over your
home Wi-Fi from a **100% free virtual folder hosted on Termux/Linux**
(`python3 -m http.server`, `miniserve`, or `rclone serve webdav/http`).
**No video bytes are ever downloaded to the Onn box** — ExoPlayer (Media3)
streams via HTTP Range requests, and Coil's poster cache is hard-capped at
**30 MB disk**. Room stores only URLs, parsed titles, TMDB text/art URLs,
and watch progress.

- D-pad first UI: navigation rail (Search, Home, Discover on phones, Movies,
  TV Shows, Server Setup), featured hero, horizontal `TvLazyRow` carousels
  (Continue Watching with progress bars, Recently Added, Movies, TV Shows),
  detail screens with season selector + episode list, full-screen player.
- Torrent filename parser: `Severance.S02E01.1080p.WEB-DL.x265.mkv` →
  Title *Severance*, S2 E1; scene tags stripped; movies vs. episodes classified.
- TMDB: free API key (stored in DataStore) fetches posters, backdrops, synopses,
  ratings, and per-episode titles/stills via `/tv/{id}/season/{season}`.
- Player: every common container — `.mkv/.mp4/.m4v/.mov/.webm/.avi/.divx/.ts/.mts/.m2ts/.mpg/.mpeg/.m2v/.vob/.wmv/.asf/.flv/.f4v/.3gp/.3g2/.ogv/.rmvb`,
  HEVC H.265, AC3/EAC3, external `.srt/.vtt/.ass/.ssa/.sub`.
  D-pad **Left/Right** seek ±10s, **Up** cycles audio tracks, **Down** cycles
  subtitles/off, progress auto-saves every 10s, **Next Episode** prompt at the end.
  The explicit MIME type is passed to Media3 per file, and both LAN servers
  send the matching `Content-Type`.

## 1. Start the free virtual media server (Termux / Linux)

```bash
pkg update -y && pkg install -y python   # one-time (already needed for Termux)
mkdir -p ~/torrents
# drop your downloaded .mkv/.mp4/.srt files into ~/torrents, e.g.
#   ~/torrents/Severance.S02E01.1080p.WEB-DL.x265.mkv
#   ~/torrents/Severance.S02E01.srt          <- optional sidecar subtitle
cd ~/torrents
python3 -m http.server 8000                # Range-capable, zero cost
```

Alternatives (same folder): `rclone serve webdav ~/torrents --addr :8080`
or `miniserve -p 8080 ~/torrents`.

Find this machine's Wi-Fi IP with `ifconfig` / `ip addr` (e.g. `192.168.1.20`),
then in FlameTV open **Server Setup**, enter `http://192.168.1.20:8000`
(optional username/password), paste a free TMDB API key from
<https://www.themoviedb.org/settings/api>, and press **Sync Virtual Folder**.

## 2. Build the APK (GitHub Actions only)

Builds never run locally. Every push to `main` triggers
`.github/workflows/build-apk.yml` on a GitHub `ubuntu-latest` runner
(JDK 17, Android SDK platform 35, Gradle 8.14.4). It runs
`./gradlew assembleRelease` and uploads **`FlameTV.apk`** as the
`FlameTV-apk` workflow artifact (repo → Actions tab → latest run →
Artifacts).

Pushing a version tag (e.g. `v1.0.0`) additionally attaches `FlameTV.apk`
to a GitHub Release:

```bash
git tag v1.0.0 && git push origin v1.0.0
```

Download the APK from the Release (or artifact), then sideload it below.

> **One-time signing note (v1.3.0).** Releases before `v1.3.0` were built with
> a different, throwaway CI key each run, so Android refused to update over
> them. From `v1.3.0` on, builds are signed with one permanent key stored only
> as GitHub secrets (`FLAMETV_KEYSTORE_BASE64`, `FLAMETV_KEYSTORE_PASSWORD`,
> `FLAMETV_KEY_ALIAS`, `FLAMETV_KEY_PASSWORD`). Uninstall the old FlameTV **once**
> and install `v1.3.0`; after that every new version installs in place
> automatically. The app detects a mismatched installer and says so instead of
> failing silently.

## 3. Sideload onto the Onn 4K / 4K Pro via ADB

On the Onn box: **Settings → Device Preferences → About →/internal storage** —
enable **Developer options → Network debugging** (shows its IP, port 5555).

```bash
pkg install -y android-tools   # adb, if not already present
adb connect <ONN_IP>:5555      # e.g. adb connect 192.168.1.50:5555
adb install -r /storage/emulated/0/Download/FlameTV.apk
```

Launch **FlameTV** from the TV home screen (it registers `LEANBACK_LAUNCHER`),
open **Server Setup**, sync, and play.

## Zero-setup playback (no manual server entry)

FlameTV is designed to be install-and-watch, permanently:

1. **Phone-hosted built-in server (recommended).** Run FlameTV once on the
   phone holding the library (canonical folder:
   `/storage/emulated/0/FlameTV`). The APK's built-in server starts
   automatically (foreground service, port 8100, re-started on boot) and
   advertises itself on Wi-Fi via mDNS (`_flametv._tcp.`). Grant
   "all files access" once in Server Setup so it can read the folder.
   Every other FlameTV install (TV box, phone) discovers it automatically
   on launch, saves the URL permanently, and syncs — no URL typing.
   A single-device install just uses `http://127.0.0.1:8100`.
2. **Termux fallback server.** `server-tools/start_media_server.sh` serves
   the same folder on port 8000 even if the app process is closed;
   `server-tools/auto_sync_torrents.py` finalizes finished downloads into
   the folder (one copy kept, duplicates removed, subtitle sidecars moved
   along). Both are hooked into Termux:Boot by `start_auto_sync.sh`.
   Moves on the same filesystem are atomic renames, so a finished torrent
   is never copied a second time.
2b. **Phone-side download automation (optional, v1.4.0+).** The phone app's
   **Discover** tab browses TMDB trending/popular titles and writes a
   request into a hidden queue (`<library>/.requests/queue.jsonl`). The
   Termux worker `server-tools/download_requests.py` resolves each request
   from RSS feeds you configure (or a magnet/torrent URL you paste) and
   sends it to Transmission, which downloads **directly into the virtual
   folder**. No scraper or hard-coded indexer is included — point it only
   at sources you are allowed to use. The TV APK has no Discover tab and
   refuses every queue write, so a TV can never start a download.
   To keep the phone's internal storage free, set `FLAMETV_MEDIA_DIR` to
   an SD-card or network mount before starting the worker; the library is
   then stored there and streamed over the LAN as usual.
3. **GitHub Codespaces (cloud dev only).** `.devcontainer/` spins up a
   cloud environment; run `.devcontainer/serve.sh` and forward port 8000.
   Codespaces auto-stop when idle and their storage is wiped when deleted,
   so they cannot permanently host a library — use mode 1 for that.
4. **Virtual drive (Docker).** `docker/` contains a containerized library
   drive (read-only volume, port 8000, auto-restart). On any Linux/NAS host:
   `cd docker && docker compose up -d`. On this Android device the identical
   folder is served natively (see `server-tools/`); Docker itself needs a
   Linux host. Details in `docker/README.md`.
5. **Automatic app updates.** Installed apps check GitHub Releases on launch
   (throttled to every 6 hours; manual check in Server Setup). A newer
   tagged release (`vX.Y.Z`) is downloaded in the background and installed
   with one tap on the system installer — Android requires that final
   confirmation for every app, so install FlameTV once and updates arrive
   by themselves after that.

## Automatic downloads (phone only)

**One command does the whole Termux setup** (installs Transmission, writes
its loopback-only settings, creates the queue/incomplete folders, restarts
every service by pidfile, verifies the live servers, and installs a
Termux:Boot entry):

```bash
sh ~/server-tools/setup_all.sh
```

Re-running it is always safe (idempotent): existing
`~/flametv-automation.json` is never overwritten. The only steps no script
can do for you are the Android "All files access" toggle + free TMDB key
in the app, and (optionally) your own RSS feed URLs.

Manual equivalent, if you prefer step by step:

The phone app can queue a title; the TV cannot. One-time Termux setup:

```bash
pkg install -y transmission
transmission-daemon                      # loopback RPC on 127.0.0.1:9091
cp ~/server-tools/flametv-automation.example.json ~/flametv-automation.json
# edit the "rss_feeds" list (feeds you are allowed to use), then:
sh ~/server-tools/start_download_requests.sh
```

- Open **Discover** on the phone, tap a poster, or paste a magnet /
  `.torrent` URL into the queue panel.
- `download_requests.py` matches the request against the RSS feeds, or uses
  the pasted link, and adds it to Transmission with
  `download-dir=<virtual folder>`.
- Title-targeted search APIs can also be configured via
  `"json_api_sources": ["https://…/q.php?q={q}…"]` in
  `~/flametv-automation.json` (the worker builds a magnet from each hit's
  info hash and scores it with the same title matching). TPB's legacy
  `rss.php` feeds now redirect to its homepage, so a search-API template
  is the working way to use TPB as a source. Nothing is hard-coded in the
  app — sources live only in your local config, for feeds you may use.
- Finished files are served immediately; `auto_sync_torrents.py` removes
  duplicate copies and moves sidecar subtitles.
- Storage: set `FLAMETV_MEDIA_DIR=/path/to/mount` (SD card or network
  mount) before starting both scripts to keep internal storage free.
- Partial downloads land in `<media_dir>/.incoming` (Transmission's
  incomplete-dir) until finished, so FlameTV's servers never show
  half-written videos.
- TV blocking: no Discover nav item on Android TV, no queue writes from the
  TV build, and Server Setup says "Blocked on this TV". Only the phone can
  create requests.

## Security model

To report a vulnerability privately, follow [SECURITY.md](SECURITY.md) —
please do not open a public issue for security problems.

FlameTV's servers are for your **home LAN only** — they are never bound
to `0.0.0.0` and must never be port-forwarded to the internet:

- **Built-in server (port 8100)** binds loopback + your device's
  private Wi-Fi address only, requires HTTP Basic auth on every
  request (401 otherwise), serves GET/HEAD only, caps connections and
  header size, and cannot escape the library folder (canonical-path
  containment, including same-prefix sibling tricks like
  `../FlameTV-secret/`). By default each install generates a random
  token and advertises it in its mDNS TXT record, so other FlameTV
  installs on the same Wi-Fi pair automatically while browsers and
  internet scanners get 401. Set a username/password in
  **Server Setup → Advanced** for real LAN protection: that password
  then protects this device's server (enter it on each TV; restart the
  built-in server to apply). Note the token is readable by anything on
  the LAN that speaks mDNS — it stops casual/internet exposure, not a
  determined attacker already on your Wi-Fi.
- **Termux fallback server (port 8000)** (`serve_library.py`) binds
  the LAN IP only and optionally requires Basic auth if
  `~/.flametv_server_password` exists (username `flametv`). The Docker
  drive defaults to a loopback host port; Codespaces serving must stay
  **Private** visibility (never Public — set `FLAMETV_PASSWORD` first
  if you ever need otherwise).
- **Credentials never travel in plaintext to the internet.** The
  server password is only sent over HTTPS or to private/LAN/loopback
  hosts, plain-HTTP server URLs pointing at public addresses are
  refused, HTTPS uses system trust anchors only (a user-installed CA
  cannot MITM TMDB/update traffic), and backups are disabled so the
  TMDB key and server password in local settings can't be extracted
  via `adb backup`.
- **App updates are verified**: downloads must be HTTPS from GitHub
  hosts (checked on every redirect hop), are size-capped, written to
  a temp file, SHA-256-verified against the release asset digest when
  published, and only then offered to the system installer. A
  tampered or truncated APK is discarded, never installed.
- **The download queue is private**: `.requests/` lives inside the
  library folder, but both HTTP servers reject every dot-prefixed path
  segment (404) and hide dot entries from listings, so a queued magnet
  link is never served. The Termux worker only contacts Transmission on
  loopback and opens no ports.

Residual risk, honestly: LAN streaming is plain HTTP, so on an
untrusted/shared Wi-Fi a sniffing attacker on that network could see
traffic (and Basic credentials). On networks you don't fully trust,
set the Advanced password and prefer private/home Wi-Fi.

## If Termux keeps closing (servers stop, downloads stop syncing)

Android kills background apps aggressively, and Android 12+ also has a
**phantom-process limiter** that kills Termux/proot child processes —
the classic "Termux keeps closing" cause. Fix it once:

1. **Settings → Apps → Termux → Battery → Unrestricted.** Also turn
   OFF "Pause app activity if unused" / "Remove permissions if app
   unused" on the same page (Moto/Android 16).
2. In Recents, long-press Termux → lock / "Keep open", and don't
   swipe it away — swiping force-stops everything inside it.
3. Keep **Termux:Boot** (F-Droid) installed so the servers restart
   after reboot.
4. Phantom-process killer, once from a PC with the phone on USB
   debugging (or via Shizuku): `adb shell settings put global max_phantom_processes 2147483647`
5. Use Termux from **F-Droid/GitHub only** — never the Play Store
   build (ancient, gets killed constantly).

`server-tools/keep_termux_alive.sh` does everything possible from
inside Termux (wake lock, restarts dead servers, probes ports, prints
the exact adb/manual steps) — run it any time things die:
`sh ~/server-tools/keep_termux_alive.sh --open-settings`.

## Easiest TV install (no ADB, no passwords)

With either server running on your home Wi-Fi, open this address in the
TV's browser (or the Downloader app):

- Built-in app server: `http://<phone-lan-ip>:8100/download`
- Termux fallback server: `http://<phone-lan-ip>:8000/download`

One big **Download FlameTV.apk** button — the APK needs no password
(it is the same public file as on GitHub Releases); your videos stay
protected. Tap Install, open FlameTV, done: discovery, sync and future
updates are automatic. The exact address for your phone also appears in
**Server Setup → "Put FlameTV on a TV"**.

No home Wi-Fi? During a **SiFi** (Wi-Fi Direct) session the phone is
the group owner at `192.168.49.1`, so the same page is reachable at
`http://192.168.49.1:8100/download` — the built-in server binds every
private interface address (Wi-Fi and Wi-Fi Direct alike), never
`0.0.0.0`.

## Project layout

```
app/src/main/java/com/flametv/
├── MainActivity.kt                  # Compose TV nav graph + navigation rail
├── FlameTVApplication.kt            # Coil ImageLoader, strict 30 MB disk cache
├── data/
│   ├── database/                    # Room: MediaItemEntity, DAO, FlameDatabase
│   ├── network/                     # TMDB Retrofit API + HTTP/WebDAV crawler (Jsoup)
│   ├── parser/TorrentFilenameParser # SxxExx / year / scene-tag cleanup
│   └── repository/                  # MediaRepository (sync+TMDB), Preferences (DataStore)
├── player/                          # (Media3 player lives in ui/screen/PlayerScreen.kt)
└── ui/
    ├── theme/Theme.kt               # dark Netflix-style Material3/TV theme
    ├── component/Components.kt      # focus-scaling cards, posters, progress bars
    └── screen/                      # Home, Details, Library/Search, ServerSetup, Player
```

Manifest declares `LEANBACK_LAUNCHER`. Plain `http://` LAN streaming is
permitted via `res/xml/network_security_config.xml` (system trust
anchors only, no backups); credentials are gated to HTTPS/private
hosts in code — see *Security model* above.
