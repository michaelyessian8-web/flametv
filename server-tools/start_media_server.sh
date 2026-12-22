#!/data/data/com.termux/files/usr/bin/sh
# Durable fallback media server: serves the canonical library folder
# /storage/emulated/0/FlameTV on port 8000.
#
# PRIVACY: binds ONLY to loopback and P2P (Wi-Fi Direct access point) -
# never a LAN address. So the library is reachable from the TV on the
# direct P2P link (192.168.49.1:8000) and this device's loopback only.
# No home-LAN exposure, never port-forward.
#
# Uses serve_library.py (real HTTP Range 206/416 for streaming/seeking).
# Library folder: FLAMETV_MEDIA_DIR overrides (e.g. SD card).
LIB="${FLAMETV_MEDIA_DIR:-/storage/emulated/0/FlameTV}"
PID_P2P="$HOME/media_server_p2p.pid"
PID_LOOPBACK="$HOME/media_server_loopback.pid"
mkdir -p "$LIB"
command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock
SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
SRV_PY=""
for cand in "$SCRIPT_DIR/serve_library.py" "$HOME/serve_library.py"; do
    if [ -f "$cand" ]; then SRV_PY="$cand"; break; fi
done
# HTTP Basic Auth for remote VLC access (same port, same pw file).
PW_ARGS=""
if [ -f "$HOME/.flametv_server_password" ]; then
    PW_ARGS="--password-file $HOME/.flametv_server_password"
    PW_INFO=" + Basic auth (user flametv)"
elif [ -n "${FLAMETV_PASSWORD:-}" ]; then
    PW_INFO=" + Basic auth via FLAMETV_PASSWORD env"
else
    PW_INFO=" - NO AUTH (trusted-LAN only!)"
fi

# P2P instance on Wi-Fi Direct access point (192.168.49.1) - TV connects here.
# The P2P interface is typically named p2p-p2p0-3; its address comes from
# the kernel Wi-Fi Direct stack (the same address used by the phone's hotspot
# link). Detect it via ip addr show; fall back to hostname -I if needed.
P2P_IP=$(ip -4 addr show 2>/dev/null | grep -B0 'inet 192\.168\.49\.' | grep -oE '192\.168\.49\.[0-9]+' | head -1)
if [ -z "$P2P_IP" ]; then
    # Fallback: parse all inet addresses for the p2p prefix
    P2P_IP=$(ip -4 addr show 2>/dev/null | grep -E 'inet 192\.168\.49\.[0-9]+' | grep -oE '192\.168\.49\.[0-9]+' | head -1)
fi
if [ -z "$P2P_IP" ]; then
    for ifname in $(ls /sys/class/net/ 2>/dev/null | grep '^p2p' | grep -v p2p0); do
        ip -4 addr show "$ifname" 2>/dev/null | grep -oE '192\.168\.49\.[0-9]+' | head -1 | sed "s/^/$P2P_IP/"
    done
fi
# Also try the specific interface names seen in practice
for ifname in $(ls /sys/class/net/ 2>/dev/null | grep '^p2p'); do
    [ -n "$(ip -4 addr show "$ifname" 2>/dev/null | grep -oE '192\.168\.49\.[0-9]+')" ] && P2P_IP=$(ip -4 addr show "$ifname" 2>/dev/null | grep -oE '192\.168\.49\.[0-9]+' | head -1) && break
done
if [ -n "$P2P_IP" ]; then
    if [ -f "$PID_P2P" ] && kill -0 "$(cat "$PID_P2P" 2>/dev/null)" 2>/dev/null; then
        echo "p2p media server already running (pid $(cat "$PID_P2P"))"
    else
        if [ -n "$SRV_PY" ]; then
            # shellcheck disable=SC2086
            nohup python3 "$SRV_PY" --port 8000 --bind "$P2P_IP" --directory "$LIB" $PW_ARGS > "$HOME/media_server_p2p.log" 2>&1 &
        else
            nohup python3 -m http.server 8000 --bind "$P2P_IP" --directory "$LIB" > "$HOME/media_server_p2p.log" 2>&1 &
        fi
        echo $! > "$PID_P2P"
        echo "p2p media server started (pid $!), serving $LIB on http://$P2P_IP:8000 (SiFi link$PW_INFO)"
    fi
else
    echo "no P2P interface (192.168.49.x) up - TV direct link unavailable"
fi

# Loopback instance: serves this device's own FlameTV install at
# 127.0.0.1:8000 (e.g. compatible-stream transcoding for library URLs
# that point at the built-in :8100 loopback). Loopback-only, no LAN exposure.
if [ -f "$PID_LOOPBACK" ] && kill -0 "$(cat "$PID_LOOPBACK" 2>/dev/null)" 2>/dev/null; then
    echo "loopback media server already running (pid $(cat "$PID_LOOPBACK"))"
else
    if [ -n "$SRV_PY" ]; then
        # shellcheck disable=SC2086
        nohup python3 "$SRV_PY" --port 8000 --bind 127.0.0.1 --directory "$LIB" $PW_ARGS > "$HOME/media_server_loopback.log" 2>&1 &
    else
        nohup python3 -m http.server 8000 --bind 127.0.0.1 --directory "$LIB" > "$HOME/media_server_loopback.log" 2>&1 &
    fi
    echo $! > "$PID_LOOPBACK"
    echo "loopback media server started (pid $!), serving $LIB on http://127.0.0.1:8000$PW_INFO"
fi