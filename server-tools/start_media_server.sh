#!/data/data/com.termux/files/usr/bin/sh
# Durable fallback media server: serves the canonical library folder
# /storage/emulated/0/FlameTV on port 8000 (the FlameTV APK also has a
# built-in server on 8100 with mDNS auto-discovery; this one keeps working
# even if the app process is closed). Idempotent.
#
# PRIVACY: binds ONLY to this device's Wi-Fi/LAN IPv4 address - never
# 0.0.0.0 - so the library is reachable from your home LAN only, never
# from the internet or other networks. Never port-forward this server.
#
# Uses serve_library.py when available (real HTTP Range 206/416 for
# streaming/seeking; listings stay in the relative-href format the app
# crawler parses). Falls back to python3 -m http.server otherwise.
# Library folder: FLAMETV_MEDIA_DIR overrides (e.g. an SD card at
# /storage/XXXX-XXXX/FlameTV) so torrents/downloads need not live on
# internal storage. Default: internal shared storage.
LIB="${FLAMETV_MEDIA_DIR:-/storage/emulated/0/FlameTV}"
PIDFILE="$HOME/media_server.pid"
PID2="$HOME/media_server_p2p.pid"
PID3="$HOME/media_server_loopback.pid"
mkdir -p "$LIB"
MAIN_RUNNING=""
if [ -f "$PIDFILE" ]; then
    OLD=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then
        MAIN_RUNNING="$OLD"
    fi
fi
command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock
# Prefer a home-LAN 192.168.x.x address (never the Wi-Fi Direct/SiFi
# 192.168.49.x one - a second instance below serves that link, and the
# app's built-in server :8100 covers it too). wlan0's address is only a
# fallback: it can be a VPN/CGNAT address (10.x) the TV cannot route to.
IP=$(hostname -I 2>/dev/null | tr ' ' '\n' | grep -E '^192\.168\.[0-9]+\.[0-9]+$' | grep -v '^192\.168\.49\.' | head -1)
# Termux's hostname has no -I and Termux ships no ip(8): fall back to the
# primary route's local address via python3, then ifconfig wlan0. Without
# this the server binds loopback only and a TV on the LAN cannot reach it.
[ -n "$IP" ] || IP=$(python3 -c "import socket; s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.connect(('8.8.8.8',80)); print(s.getsockname()[0])" 2>/dev/null | grep -E '^192\.168\.[0-9]+\.[0-9]+$' | grep -v '^192\.168\.49\.' | head -1)
[ -n "$IP" ] || IP=$(ifconfig wlan0 2>/dev/null | grep -oE '192\.168\.[0-9]+\.[0-9]+' | grep -v '^192\.168\.49\.' | head -1)
[ -n "$IP" ] || IP=$(ip -4 addr show wlan0 2>/dev/null | awk '/inet /{split($2,a,"/"); print a[1]; exit}')
[ -n "$IP" ] || IP=$(hostname -I 2>/dev/null | tr ' ' '\n' | grep -E '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$' | grep -v '^192\.168\.49\.' | head -1)
[ -n "$IP" ] || IP=$(hostname -I 2>/dev/null | tr ' ' '\n' | grep -E '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$' | head -1)
BIND="${IP:-127.0.0.1}"
SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
SRV_PY=""
for cand in "$SCRIPT_DIR/serve_library.py" "$HOME/serve_library.py"; do
    if [ -f "$cand" ]; then SRV_PY="$cand"; break; fi
done
# HTTP Basic Auth for remote VLC access: VLC sends
# ``http://user:pass@host:8000/...`` and the server answers 401 without it.
# The password file is created by setup_all.sh (or manually with:
#   echo -n "yourpassword" > ~/.flametv_server_password
# Username is always ``flametv``; only ever set this on a trusted home LAN.
PW_ARGS=""
if [ -f "$HOME/.flametv_server_password" ]; then
    PW_ARGS="--password-file $HOME/.flametv_server_password"
    PW_INFO=" + Basic auth (user flametv)"
elif [ -n "${FLAMETV_PASSWORD:-}" ]; then
    PW_INFO=" + Basic auth via FLAMETV_PASSWORD env"
else
    PW_INFO=" - NO AUTH (trusted-LAN only!)"
fi
if [ -n "$MAIN_RUNNING" ]; then
    echo "media server already running (pid $MAIN_RUNNING)"
else
    if [ -n "$SRV_PY" ]; then
        # shellcheck disable=SC2086
        nohup python3 "$SRV_PY" --port 8000 --bind "$BIND" --directory "$LIB" $PW_ARGS > "$HOME/media_server.log" 2>&1 &
        KIND="serve_library.py"
    else
        nohup python3 -m http.server 8000 --bind "$BIND" --directory "$LIB" > "$HOME/media_server.log" 2>&1 &
        KIND="http.server fallback"
    fi
    echo $! > "$PIDFILE"
    echo "media server started (pid $!), serving $LIB on http://$BIND:8000 (home LAN only$PW_INFO, $KIND)"
fi
# Second instance on the Wi-Fi Direct (SiFi) address when a group is up,
# so a TV joined to the phone's SiFi group can sync/download with no
# home Wi-Fi. Skipped when BIND already is that address (only addr up).
P2P_IP=$(hostname -I 2>/dev/null | tr ' ' '\n' | grep -E '^192\.168\.49\.[0-9]+$' | head -1)
if [ -n "$P2P_IP" ] && [ "$P2P_IP" != "$BIND" ]; then
    if [ -f "$PID2" ] && kill -0 "$(cat "$PID2" 2>/dev/null)" 2>/dev/null; then
        echo "p2p media server already running (pid $(cat "$PID2"))"
    else
        if [ -n "$SRV_PY" ]; then
            # shellcheck disable=SC2086
            nohup python3 "$SRV_PY" --port 8000 --bind "$P2P_IP" --directory "$LIB" $PW_ARGS > "$HOME/media_server_p2p.log" 2>&1 &
        else
            nohup python3 -m http.server 8000 --bind "$P2P_IP" --directory "$LIB" > "$HOME/media_server_p2p.log" 2>&1 &
        fi
        echo $! > "$PID2"
        echo "p2p media server started (pid $!), serving $LIB on http://$P2P_IP:8000 (SiFi link$PW_INFO)"
    fi
fi
# Loopback instance: serves this device's own FlameTV install at
# 127.0.0.1:8000 (e.g. compatible-stream transcoding for library URLs
# that point at the built-in :8100 loopback). Loopback-only, no LAN exposure.
if [ "$BIND" != "127.0.0.1" ]; then
    if [ -f "$PID3" ] && kill -0 "$(cat "$PID3" 2>/dev/null)" 2>/dev/null; then
        echo "loopback media server already running (pid $(cat "$PID3"))"
    else
        if [ -n "$SRV_PY" ]; then
            # shellcheck disable=SC2086
            nohup python3 "$SRV_PY" --port 8000 --bind 127.0.0.1 --directory "$LIB" $PW_ARGS > "$HOME/media_server_loopback.log" 2>&1 &
        else
            nohup python3 -m http.server 8000 --bind 127.0.0.1 --directory "$LIB" > "$HOME/media_server_loopback.log" 2>&1 &
        fi
        echo $! > "$PID3"
        echo "loopback media server started (pid $!), serving $LIB on http://127.0.0.1:8000$PW_INFO"
    fi
fi
