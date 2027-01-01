#!/data/data/com.termux/files/usr/bin/sh
# Start TorrServer (MatriX) for FlameTV "Play now" streaming.
#
# PRIVACY/SECURITY: binds 127.0.0.1:8090 ONLY - never a LAN address.
# serve_library.py (:8000, authenticated, LAN-only binds) proxies stream
# requests to it, so players never talk to TorrServer directly. Idempotent:
# returns quietly when the pidfile process is already alive.
#
# Install (one-time, done by setup_all.sh step 4b): the android-arm64
# binary at ~/torrserver. State (config.db etc.) lives in
# ~/torrserver-data; per-stream downloads live in ~/flametv-streams/<id>/.
BIN="$HOME/torrserver"
STATE_DIR="$HOME/torrserver-data"
LOG_DIR="$HOME/torrserver-logs"
PIDFILE="$HOME/torrserver.pid"
mkdir -p "$STATE_DIR" "$LOG_DIR"
command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock

if [ -f "$PIDFILE" ]; then
    OLD=$(cat "$PIDFILE" 2>/dev/null)
    if [ -n "$OLD" ] && kill -0 "$OLD" 2>/dev/null; then
        echo "torrserver already running (pid $OLD)"
        exit 0
    fi
fi
if [ ! -x "$BIN" ]; then
    echo "torrserver binary missing at $BIN - run setup_all.sh to install it"
    exit 1
fi
nohup "$BIN" --port 8090 --ip 127.0.0.1 --path "$STATE_DIR" \
    --logpath "$LOG_DIR" --dontkill \
    > "$HOME/torrserver.log" 2>&1 &
echo $! > "$PIDFILE"
# Wait briefly for /echo so callers can rely on it being up.
i=0
while [ $i -lt 20 ]; do
    if python3 -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8090/echo', timeout=2).status==200 else 1)" 2>/dev/null; then
        echo "torrserver started (pid $!), loopback http://127.0.0.1:8090"
        exit 0
    fi
    i=$((i + 1))
    sleep 0.5
done
echo "WARNING: torrserver started (pid $!) but /echo not answering yet - see ~/torrserver.log"
exit 1
