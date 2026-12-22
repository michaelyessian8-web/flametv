#!/data/data/com.termux/files/usr/bin/sh
# FlameTV one-command setup: installs, configures and starts EVERYTHING.
#
#   sh setup_all.sh                  # full setup + start + verify
#   sh setup_all.sh --skip-install   # boot-time: start + verify only
#   sh setup_all.sh --no-restart     # keep already-running servers
#
# Automates (idempotent - safe to re-run any time):
#   1. wakes the CPU lock and refreshes the helper scripts in $HOME
#   2. creates the virtual library folders (.requests queue, .incoming)
#   3. creates ~/flametv-automation.json from the example (never overwrites)
#   4. installs Transmission via Termux apt (loopback RPC only, never LAN)
#   5. configures Transmission: downloads straight into the virtual
#      folder, partials in <library>/.incoming (keeps device storage to
#      ONE copy of every video; point FLAMETV_MEDIA_DIR at an SD card /
#      network mount to keep internal storage completely free)
#   6. (re)starts by pidfile only: media server :8000, auto-sync watcher,
#      download-request worker, transmission-daemon, torrserver (loopback)
#   7. verifies live: /download page, dot-folder hiding (404 + listings),
#      Range streaming, Transmission RPC, worker pidfiles
#   8. installs a Termux:Boot entry so all of it returns after reboot
#
# Only three things cannot be automated from Termux (different Android
# uid / user secrets) and are printed at the end if still pending:
#   - "All files access" for the FlameTV app (Android Settings toggle)
#   - your free TMDB API key in FlameTV > Server Setup (or Discover)
#   - RSS feed URLs in ~/flametv-automation.json (optional: pasting a
#     magnet/torrent link in Discover works with no feeds at all)
#
# Privacy: nothing binds 0.0.0.0. Media servers bind the LAN/SiFi IP
# only; Transmission RPC binds 127.0.0.1 only. Never port-forward.

set -u

# --- locations -------------------------------------------------------------
if [ -d /data/data/com.termux/files/home ]; then
    HOME_DIR=/data/data/com.termux/files/home
else
    HOME_DIR=${HOME:-/data/data/com.termux/files/home}
fi
TERMUX_PREFIX=/data/data/com.termux/files/usr
MEDIA_DIR=${FLAMETV_MEDIA_DIR:-/storage/emulated/0/FlameTV}
# Queue file stays where the FlameTV app writes it (internal shared
# storage) even when MEDIA_DIR is an SD card: only the tiny queue JSONL
# is internal, all torrent bytes go to MEDIA_DIR.
QUEUE_FILE=${FLAMETV_QUEUE:-/storage/emulated/0/FlameTV/.requests/queue.jsonl}
QUEUE_DIR=$(dirname "$QUEUE_FILE")
CONFIG_FILE="$HOME_DIR/flametv-automation.json"
TRANSMISSION_CONFIG_DIR="$HOME_DIR/.config/transmission-daemon"
TRANSMISSION_PIDFILE="$HOME_DIR/transmission-daemon.pid"
SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd)

SKIP_INSTALL=0
NO_RESTART=0
for arg in "$@"; do
    case "$arg" in
        --skip-install) SKIP_INSTALL=1 ;;
        --no-restart)   NO_RESTART=1 ;;
        -h|--help)      echo "usage: sh setup_all.sh [--skip-install] [--no-restart]"; exit 0 ;;
        *) echo "unknown option: $arg (try --help)"; exit 2 ;;
    esac
done

FAIL=0
step() { echo ""; echo "== $* =="; }
ok()   { echo "  OK  $*"; }
bad()  { echo "  FAIL $*"; FAIL=1; }
info() { echo "  ..  $*"; }

alive() {
    [ -n "${1:-}" ] && kill -0 "$1" 2>/dev/null
}
pid_of() {
    [ -f "$1" ] && cat "$1" 2>/dev/null
    return 0
}
stop_pidfile() {
    # Stop ONLY the pid recorded in a pidfile (never pkill -f: that once
    # matched the shell that launched it).
    p=$(pid_of "$1")
    if alive "$p"; then
        kill "$p" 2>/dev/null
        sleep 1
        alive "$p" && kill -9 "$p" 2>/dev/null
        info "stopped old pid $p ($2)"
    fi
    rm -f "$1"
}

command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock

# --- 1. helper scripts in $HOME --------------------------------------------
step "1/8 Helper scripts"
for f in serve_library.py auto_sync_torrents.py download_requests.py \
         flametv_streams.py purge_sequential_streams.py \
         start_media_server.sh start_auto_sync.sh start_download_requests.sh \
         start_torrserver.sh \
         stop_download_requests.sh stop_auto_sync.sh setup_all.sh \
         flametv-automation.example.json keep_termux_alive.sh; do
    src="$SCRIPT_DIR/$f"
    [ -f "$src" ] || continue
    if [ "$src" != "$HOME_DIR/$f" ]; then
        cp -f "$src" "$HOME_DIR/$f" 2>/dev/null && chmod +x "$HOME_DIR/$f" 2>/dev/null
        ok "refreshed $f"
    else
        ok "$f already in place"
    fi
done
python3 -m py_compile "$HOME_DIR/serve_library.py" \
    "$HOME_DIR/auto_sync_torrents.py" "$HOME_DIR/download_requests.py" \
    "$HOME_DIR/flametv_streams.py" "$HOME_DIR/purge_sequential_streams.py" \
    && ok "python helpers compile" || bad "python helpers do not compile"

# --- 2. virtual library folders --------------------------------------------
step "2/8 Virtual library folders"
mkdir -p "$MEDIA_DIR" "$QUEUE_DIR" "$MEDIA_DIR/.incoming" \
    && ok "library=$MEDIA_DIR queue=$QUEUE_DIR incoming=$MEDIA_DIR/.incoming" \
    || bad "cannot create library folders (mounted? FLAMETV_MEDIA_DIR=$MEDIA_DIR)"
[ -f "$QUEUE_FILE" ] || : > "$QUEUE_FILE"
ok "queue file ready: $QUEUE_FILE"

# --- 3. automation config ----------------------------------------------------
step "3/8 Download automation config"
if [ -f "$CONFIG_FILE" ]; then
    ok "kept existing $CONFIG_FILE (your feeds/settings untouched)"
else
    if [ -f "$HOME_DIR/flametv-automation.example.json" ]; then
        cp "$HOME_DIR/flametv-automation.example.json" "$CONFIG_FILE"
    else
        printf '{\n  "media_dir": "%s",\n  "transmission_url": "http://127.0.0.1:9091/transmission/rpc",\n  "transmission_user": "",\n  "transmission_pass": "",\n  "rss_feeds": [],\n  "min_score": 60\n}\n' "$MEDIA_DIR" > "$CONFIG_FILE"
    fi
    ok "created $CONFIG_FILE from example"
fi
if grep -q 'example.test' "$CONFIG_FILE" 2>/dev/null; then
    info "placeholder feed still present: edit rss_feeds (or just paste magnets in Discover)"
fi
if [ -n "${FLAMETV_MEDIA_DIR:-}" ]; then
    info "FLAMETV_MEDIA_DIR=$MEDIA_DIR overrides the config at runtime"
fi

# --- 3b. server password for VLC remote access ------------------------------
step "3b/8 Server password (VLC remote access)"
PW_FILE="$HOME_DIR/.flametv_server_password"
if [ -f "$PW_FILE" ] && [ -s "$PW_FILE" ]; then
    ok "server password already set ($PW_FILE)"
else
    PW=$(head -c 24 /dev/urandom 2>/dev/null | base64 | tr -dc 'A-Za-z0-9' | head -c 24)
    if [ -z "$PW" ]; then
        PW=$(date +%s | sha256sum | base64 | head -c 24)
    fi
    printf '%s' "$PW" > "$PW_FILE"
    chmod 600 "$PW_FILE"
    ok "created server password at $PW_FILE"
fi

# --- 4. Transmission install ---------------------------------------------------
step "4/8 Transmission (loopback downloader)"
if command -v transmission-daemon >/dev/null 2>&1 || [ -x "$TERMUX_PREFIX/bin/transmission-daemon" ]; then
    ok "transmission-daemon already installed"
elif [ "$SKIP_INSTALL" = "1" ]; then
    info "skipped install (--skip-install); worker will report no-source until installed"
else
    # Prefer Termux's own apt (the host /usr/bin/apt would install a
    # Debian binary with wrong prefix paths). pkg wraps the same repos.
    APT_GET=""
    if [ -x "$TERMUX_PREFIX/bin/apt-get" ]; then APT_GET="$TERMUX_PREFIX/bin/apt-get";
    elif command -v pkg >/dev/null 2>&1; then APT_GET="pkg"; fi
    if [ -n "$APT_GET" ]; then
        info "installing transmission via $APT_GET (one-time, ~a minute)..."
        INSTALL_LOG="$HOME_DIR/transmission_install.log"
        if [ "$(id -u 2>/dev/null)" = "0" ]; then
            # Termux's apt is patched to refuse root ("disabled permanently
            # for safety"). A normal phone Termux session runs as the app
            # uid, never root - this only bites root sandboxes/containers.
            bad "running as root: Termux apt refuses root installs. Re-run inside a normal (non-root) Termux session, or run manually: pkg install -y transmission"
        elif [ "$APT_GET" = "pkg" ]; then
            pkg install -y transmission >"$INSTALL_LOG" 2>&1 \
                || { pkg update -y >>"$INSTALL_LOG" 2>&1 && pkg install -y transmission >>"$INSTALL_LOG" 2>&1; }
        else
            "$APT_GET" update -y >"$INSTALL_LOG" 2>&1
            "$APT_GET" install -y transmission >>"$INSTALL_LOG" 2>&1
        fi
        if ! command -v transmission-daemon >/dev/null 2>&1 && [ ! -x "$TERMUX_PREFIX/bin/transmission-daemon" ]; then
            info "install log tail ($INSTALL_LOG):"
            tail -5 "$INSTALL_LOG" 2>/dev/null | sed 's/^/    /'
        fi
    fi
    if command -v transmission-daemon >/dev/null 2>&1 || [ -x "$TERMUX_PREFIX/bin/transmission-daemon" ]; then
        ok "transmission installed"
    else
        bad "transmission install failed (no network? run: pkg install -y transmission)"
    fi
fi
# Make Termux binaries visible even when PATH lacks the prefix (sandbox shells).
case ":$PATH:" in
    *":$TERMUX_PREFIX/bin:"*) ;;
    *) PATH="$TERMUX_PREFIX/bin:$PATH"; export PATH ;;
esac

# ffmpeg powers the phone-compatible transcoded stream (?tr=1) for files
# a phone decoder cannot handle (e.g. HEVC 10-bit). One-time install.
if command -v ffmpeg >/dev/null 2>&1 || [ -x "$TERMUX_PREFIX/bin/ffmpeg" ]; then
    ok "ffmpeg already installed (transcoding available)"
elif [ "$SKIP_INSTALL" = "1" ]; then
    info "ffmpeg missing and --skip-install set: direct playback only until 'pkg install -y ffmpeg'"
else
    info "installing ffmpeg via pkg (one-time)..."
    # Attempt the install even as root (proot/CI shells report uid 0 but
    # pkg can still work there); the verify below reports honestly.
    if command -v pkg >/dev/null 2>&1; then
        pkg install -y ffmpeg >"$HOME_DIR/ffmpeg_install.log" 2>&1 \
            || { pkg update -y >>"$HOME_DIR/ffmpeg_install.log" 2>&1 && pkg install -y ffmpeg >>"$HOME_DIR/ffmpeg_install.log" 2>&1; }
        if command -v ffmpeg >/dev/null 2>&1 || [ -x "$TERMUX_PREFIX/bin/ffmpeg" ]; then
            ok "ffmpeg installed (transcoding available)"
        else
            bad "ffmpeg install failed (run: pkg install -y ffmpeg)"
        fi
    fi
fi

# --- 4b. TorrServer install (loopback streamer for "Play now") ----------------
# TorrServer (MatriX.152, android-arm64) does torrent-to-HTTP streaming with
# per-range piece prioritisation - the old sequential Transmission engine
# was far too slow to stream from. It runs bound to 127.0.0.1:8090 ONLY;
# serve_library.py proxies authenticated :8000 stream requests to it.
step "4b/8 TorrServer (loopback streamer)"
TS_BIN="$HOME_DIR/torrserver"
TS_URL="https://github.com/YouROK/TorrServer/releases/download/MatriX.152/TorrServer-android-arm64"
if [ -x "$TS_BIN" ]; then
    ok "torrserver binary already installed ($TS_BIN)"
elif [ -f "/sdcard/Download/TorrServer-android-arm64" ]; then
    cp "/sdcard/Download/TorrServer-android-arm64" "$TS_BIN" && chmod +x "$TS_BIN" \
        && ok "torrserver installed from /sdcard/Download copy" \
        || bad "could not copy torrserver from /sdcard/Download"
elif [ "$SKIP_INSTALL" = "1" ]; then
    info "torrserver missing and --skip-install set: streaming unavailable until installed"
else
    info "downloading torrserver (MatriX.152 android-arm64, ~65 MB)..."
    if python3 - "$TS_URL" "$TS_BIN" >"$HOME_DIR/torrserver_install.log" 2>&1 <<'PYEOF'
import sys, urllib.request, os
url, dest = sys.argv[1], sys.argv[2]
tmp = dest + ".tmp"
urllib.request.urlretrieve(url, tmp)
os.chmod(tmp, 0o755)
os.replace(tmp, dest)
print("installed", dest)
PYEOF
    then
        [ -x "$TS_BIN" ] && ok "torrserver installed" || bad "torrserver download produced no binary"
    else
        bad "torrserver download failed (see ~/torrserver_install.log; or push the binary to /sdcard/Download/TorrServer-android-arm64 and re-run)"
    fi
fi

# --- 5. Transmission configuration --------------------------------------------
step "5/8 Transmission settings (virtual folder, loopback RPC)"
# Stop the daemon BEFORE writing settings: on shutdown Transmission
# rewrites settings.json from memory, which would clobber this step.
if [ "$NO_RESTART" != "1" ]; then
    stop_pidfile "$TRANSMISSION_PIDFILE" "transmission-daemon"
fi
mkdir -p "$TRANSMISSION_CONFIG_DIR"
SETTINGS="$TRANSMISSION_CONFIG_DIR/settings.json"
python3 - "$SETTINGS" "$MEDIA_DIR" <<'PYEOF'
import json, os, sys
path, media = sys.argv[1], sys.argv[2]
settings = {}
if os.path.isfile(path):
    try:
        with open(path, encoding="utf-8") as fh:
            loaded = json.load(fh)
        if isinstance(loaded, dict):
            settings = loaded
    except (OSError, ValueError):
        settings = {}
# Only the automation contract is enforced; peer/credential choices stay.
settings["download-dir"] = media
settings["incomplete-dir"] = os.path.join(media, ".incoming")
settings["incomplete-dir-enabled"] = True
settings["rpc-bind-address"] = "127.0.0.1"   # loopback ONLY - never the LAN
settings["rpc-enabled"] = True
settings["rpc-port"] = 9091
# --- Privacy: never let torrent peers see this device's real IP ----------
# Torrent peers inevitably see the IP they connect to, so downloads must
# leave through a VPN tunnel only. Resolution order:
#   1. FLAMETV_VPN_BIND_IP env override (forced bind address)
#   2. the IPv4 address of a tun* tunnel interface, when one is up
#      (Android VpnService / WireGuard / OpenVPN app)
# Binding a specific tunnel IP is fail-closed: if the VPN drops, the
# daemon has no address to bind and downloads pause instead of leaking
# the home IP. With no tunnel at all we warn loudly (peers WILL see the
# real IP) but keep downloading. IPv6 is pinned to loopback whenever we
# bind IPv4 to the tunnel, so a v6 path cannot leak around it either.
import re, shutil, subprocess
vpn_ip = os.environ.get("FLAMETV_VPN_BIND_IP", "").strip()
bind_source = "env FLAMETV_VPN_BIND_IP" if vpn_ip else ""
if not vpn_ip and shutil.which("ifconfig"):
    # NOTE: bare `ifconfig` lists every interface here; `ifconfig tun0`
    # prints only a permission warning in this sandbox and no addresses.
    try:
        out = subprocess.run(["ifconfig"], capture_output=True,
                             text=True, timeout=5).stdout or ""
    except Exception:
        out = ""
    for block in re.split(r"\n\s*\n", out):
        head = block.strip().split(":", 1)[0].strip()
        if head in ("tun0", "tun1", "wg0"):
            m = re.search(r"inet\s+(\d{1,3}(?:\.\d{1,3}){3})", block)
            if m and not m.group(1).startswith("127."):
                vpn_ip, bind_source = m.group(1), head
                break
if vpn_ip:
    settings["bind-address-ipv4"] = vpn_ip
    settings["bind-address-ipv6"] = "::1"
    print(f"privacy: torrent traffic bound to VPN tunnel IP {vpn_ip} ({bind_source}) - "
          "peers see the VPN exit IP, never this device's real IP; fail-closed if VPN drops")
else:
    print("WARNING privacy: no VPN tunnel found - torrent peers WILL see this "
          "device's real IP. Install/enable a VPN app (WireGuard/OpenVPN) or "
          "set FLAMETV_VPN_BIND_IP to bind downloads to a tunnel.")
settings["lpd-enabled"] = False   # no LAN peer-discovery broadcasts advertising this device
if not settings.get("rpc-username"):
    settings["rpc-authentication-required"] = False
os.makedirs(os.path.dirname(path), exist_ok=True)
tmp = path + ".tmp"
with open(tmp, "w", encoding="utf-8") as fh:
    json.dump(settings, fh, indent=4, sort_keys=True)
os.replace(tmp, path)
print("settings.json: download-dir + .incoming + rpc 127.0.0.1:9091")
PYEOF
[ -f "$SETTINGS" ] && ok "settings written: $SETTINGS" || bad "could not write transmission settings"

# --- 6. (re)start every service -------------------------------------------------
step "6/8 Services"
if [ "$NO_RESTART" = "1" ]; then
    info "--no-restart: leaving running processes alone"
else
    stop_pidfile "$HOME_DIR/media_server.pid" "media server (legacy LAN)"
    stop_pidfile "$HOME_DIR/media_server_p2p.pid" "p2p media server"
    stop_pidfile "$HOME_DIR/media_server_loopback.pid" "loopback media server"
    stop_pidfile "$HOME_DIR/auto_sync_torrents.pid" "auto-sync"
    stop_pidfile "$HOME_DIR/download_requests.pid" "download worker"
    stop_pidfile "$HOME_DIR/torrserver.pid" "torrserver"
    stop_pidfile "$TRANSMISSION_PIDFILE" "transmission-daemon"
fi

# Transmission daemon (only when installed).
if command -v transmission-daemon >/dev/null 2>&1 || [ -x "$TERMUX_PREFIX/bin/transmission-daemon" ]; then
    DAEMON_BIN=$(command -v transmission-daemon 2>/dev/null || echo "$TERMUX_PREFIX/bin/transmission-daemon")
    if alive "$(pid_of "$TRANSMISSION_PIDFILE")"; then
        ok "transmission-daemon already running (pid $(pid_of "$TRANSMISSION_PIDFILE"))"
    else
        rpc_up() {
            python3 -c "import socket,sys; s=socket.socket(); s.settimeout(2); sys.exit(0 if s.connect_ex(('127.0.0.1',9091))==0 else 1)" 2>/dev/null
        }
        if rpc_up; then
            ok "transmission RPC already answering on 127.0.0.1:9091"
        else
            nohup "$DAEMON_BIN" -f -g "$TRANSMISSION_CONFIG_DIR" \
                >> "$HOME_DIR/transmission.log" 2>&1 &
            echo $! > "$TRANSMISSION_PIDFILE"
            tries=0
            while [ $tries -lt 15 ] && ! rpc_up; do tries=$((tries+1)); sleep 1; done
            if rpc_up; then
                ok "transmission-daemon started (pid $(cat "$TRANSMISSION_PIDFILE")), RPC on 127.0.0.1:9091"
            else
                bad "transmission-daemon started but RPC not answering (see ~/transmission.log)"
            fi
        fi
    fi
else
    info "transmission not installed - worker runs, requests stay queued"
fi

sh "$HOME_DIR/start_media_server.sh" || bad "media server starter failed"
sh "$HOME_DIR/start_auto_sync.sh" || bad "auto-sync starter failed"
sh "$HOME_DIR/start_download_requests.sh" || bad "download worker starter failed"
if [ -x "$HOME_DIR/torrserver" ]; then
    sh "$HOME_DIR/start_torrserver.sh" || bad "torrserver starter failed (streaming unavailable)"
else
    info "torrserver not installed - Play-now streaming unavailable until installed"
fi

# --- 7. verify -------------------------------------------------------------------
step "7/8 Live verification"
# No LAN bind any more: verify against loopback (127.0.0.1).
BASE="http://127.0.0.1:8000"
python3 - "$BASE" "$HOME_DIR/download_requests.py" "$HOME_DIR" <<'PYEOF'
import importlib.util, os, sys, urllib.error, urllib.request
base, worker_path, home = sys.argv[1], sys.argv[2], sys.argv[3]
failures = []

def fetch(path, headers=None):
    req = urllib.request.Request(base + path, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            return resp.status, resp.read().decode("utf-8", "replace"), resp.headers
    except urllib.error.HTTPError as e:
        return e.code, "", e.headers

code, body, _ = fetch("/download")
print(("  OK  " if code == 200 else "  FAIL") + f" GET {base}/download -> {code}")
if code != 200: failures.append("download page")

code, body, _ = fetch("/")
hidden_leak = (".requests" in body) or (".incoming" in body)
print(("  OK  " if code == 200 and not hidden_leak else "  FAIL") +
      f" listing hides dot-folders (status {code}, leak={hidden_leak})")
if code != 200 or hidden_leak: failures.append("listing")

for path in ("/.requests/queue.jsonl", "/.requests/", "/.incoming/"):
    code, _, _ = fetch(path)
    print(("  OK  " if code == 404 else "  FAIL") + f" GET {path} -> {code} (want 404)")
    if code != 404: failures.append(path)

code, _, headers = fetch("/FlameTV.apk", {"Range": "bytes=0-99"})
print(("  OK  " if code == 206 else "  FAIL") + f" Range on FlameTV.apk -> {code} (want 206)")
if code != 206: failures.append("range")

# Transmission RPC via the worker's own client (handles the 409 session id).
try:
    spec = importlib.util.spec_from_file_location("dr", worker_path)
    dr = importlib.util.module_from_spec(spec); spec.loader.exec_module(dr)
    sessions = dr.Transmission("http://127.0.0.1:9091/transmission/rpc").session_get()
    if (sessions.get("result") == "success"):
        print("  OK   Transmission RPC session-get -> success")
    else:
        print(f"  FAIL Transmission RPC session-get -> {sessions.get('result')}")
        failures.append("rpc")
except Exception as e:
    print(f"  ..   Transmission RPC unavailable ({e}) - install/start it to enable downloads")

try:
    with urllib.request.urlopen("http://127.0.0.1:8090/echo", timeout=5) as resp:
        ts_ok = resp.status == 200
except Exception:
    ts_ok = False
print(("  OK  " if ts_ok else "  FAIL") + " TorrServer /echo on 127.0.0.1:8090")
if not ts_ok: failures.append("torrserver")

for name in ("media_server_p2p", "media_server_loopback", "auto_sync_torrents", "download_requests"):
    try:
        with open(f"{home}/{name}.pid") as fh:
            pid = int(fh.read().strip())
    except (OSError, ValueError):
        pid = 0
    def proc_alive(p):
        if p <= 0:
            return False
        try:
            os.kill(p, 0)
            return True
        except OSError:
            return False
    alive = proc_alive(pid)
    print(("  OK  " if alive else "  FAIL") + f" {name} pidfile -> pid {pid or 'missing'}")
    if not alive: failures.append(name)

sys.exit(1 if failures else 0)
PYEOF
[ $? -eq 0 ] && ok "verification passed" || bad "verification had failures (see above)"

# --- 8. reboot persistence ---------------------------------------------------------
step "8/8 Boot persistence (Termux:Boot)"
BOOT_DIR="$HOME_DIR/.termux/boot"
mkdir -p "$BOOT_DIR"
BOOT_FILE="$BOOT_DIR/flametv.sh"
{
    echo '#!/data/data/com.termux/files/usr/bin/sh'
    echo '# FlameTV: restore media server + sync + download worker after reboot.'
    echo "command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock"
    echo "sh $HOME_DIR/setup_all.sh --skip-install >> $HOME_DIR/setup_all.log 2>&1"
} > "$BOOT_FILE"
chmod +x "$BOOT_FILE"
ok "boot entry installed: $BOOT_FILE (needs the Termux:Boot app once)"

# --- summary -------------------------------------------------------------------------
echo ""
echo "================ FlameTV setup summary ================"
echo "Library (virtual folder): $MEDIA_DIR"
echo "Queue:                    $QUEUE_FILE"
echo "Partial downloads:         $MEDIA_DIR/.incoming (hidden, one copy only)"
echo "TV install page:           $BASE/download"
echo "Direct APK:                $BASE/FlameTV.apk"
echo "Config:                    $CONFIG_FILE"
echo "Logs:                      ~/media_server.log ~/auto_sync.log ~/download_requests.log ~/transmission.log ~/torrserver.log"
echo "Streaming:                 TorrServer on 127.0.0.1:8090 (loopback, proxied via :8000)"
echo ""
echo "--- VLC remote access -----------------------------------------------"
echo "VLC on any LAN device can open the library directly:"
echo "  http://127.0.0.1:8000/<path/to/video.mkv> (loopback)"
echo "  or on the P2P access point: http://192.168.49.1:8000/<path/to/video.mkv> (group owner)"
echo "If a server password was set ($PW_FILE), open in VLC as:"
echo "  http://flametv:<password>@127.0.0.1:8000/<path/to/video.mkv> (loopback)"
echo "  or http://flametv:<password>@192.168.49.1:8000/<path/to/video.mkv> (P2P)"
echo "  Username is always \"flametv\"."
echo "Never port-forward this server - binds loopback + P2P only."
echo ""
echo "Still manual (cannot be done from Termux):"
echo "  1. FlameTV app > Server Setup: grant 'All files access' (queue"
echo "     must be readable by the worker) and paste your TMDB key."
echo "  2. Optional: replace the placeholder in rss_feeds in"
echo "     $CONFIG_FILE with feeds you may use - or just paste a"
echo "     magnet/torrent link in the phone app's Discover tab."
echo "  3. Termux:Boot app installed once (from F-Droid) for auto-start."
echo "Everything else above is automated and verified."
if [ "$FAIL" != "0" ]; then
    echo ""
    echo "SETUP FINISHED WITH FAILURES - see FAIL lines above."
    exit 1
fi
echo ""
echo "SETUP COMPLETE"
exit 0
