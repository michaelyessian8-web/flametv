#!/data/data/com.termux/files/usr/bin/python3
"""FlameTV :8000 binder for every transient phone address.

The LAN instance (flametv-media) serves the phone's home Wi-Fi address and
the loopback instance serves 127.0.0.1. This watcher additionally serves
:8000 on EVERY other private IPv4 interface the phone has - Wi-Fi Direct
group-owner (192.168.49.1), phone hotspot / OEM direct variants
(172.29.x.x and friends) - spawning one serve_library.py per address while
it exists and stopping it when the interface goes away. That way a TV that
discovered/saved the phone at any of those addresses always reaches the
FULL server (library incl. incomplete titles, updates, Play-now), never
the app's finished-files-only embedded :8100 fallback.

Never binds: loopback, tun*/VPN interfaces, 10.0.0.0/8 (this phone's VPN
lives there), or the primary LAN address (owned by flametv-media).
Reachable only by devices on those local links - never the internet;
torrent traffic stays bound to the VPN (tun0) regardless of these binds.

The same addresses also host direct_proxy.py (SOCKS5, :1080) so a TV on
Wi-Fi Direct - which has no gateway of its own - gets internet through
the phone. The proxy refuses every peer outside the bind's /24.
"""
import subprocess
import time
import os
import signal
import socket
import sys

HOME = os.path.expanduser("~")
# $HOME under Termux tooling may be /root-mapped; resolve like the run scripts.
TERMUX_HOME = "/data/data/com.termux/files/home"
if not os.path.isdir(os.path.join(TERMUX_HOME, "serve_library.py")):
    TERMUX_HOME = HOME
PY = "/data/data/com.termux/files/usr/bin/python3"
SERVER = os.path.join(TERMUX_HOME, "serve_library.py")
PROXY = os.path.join(TERMUX_HOME, "direct_proxy.py")
PROXY_PORT = "1080"
ROOT = "/storage/emulated/0/FlameTV"
DBG = os.path.join(TERMUX_HOME, "flametv-media-p2p-debug.log")
LOG = os.path.join(TERMUX_HOME, "media_server.log")
PROXY_LOG = os.path.join(TERMUX_HOME, "direct_proxy.log")
PICK_LAN = os.path.join(TERMUX_HOME, "pick_lan_ip.py")


def log(msg):
    try:
        with open(DBG, "a") as f:
            f.write(f"[media-binds] {msg} {time.strftime('%c')}\n")
    except OSError:
        pass


def is_private_kept(ip):
    parts = ip.split(".")
    if len(parts) != 4:
        return False
    try:
        n = [int(p) for p in parts]
    except ValueError:
        return False
    if n[0] == 192 and n[1] == 168:
        return True
    if n[0] == 172 and 16 <= n[1] <= 31:
        return True
    return False


def current_ips():
    """{iface: [ipv4, ...]} from ifconfig, skipping lo/tun*."""
    try:
        out = subprocess.run(["ifconfig"], capture_output=True, text=True,
                             timeout=10).stdout
    except Exception:
        return {}
    result = {}
    iface = None
    for line in out.splitlines():
        if line and not line.startswith((" ", "\t")):
            iface = line.split(":")[0].strip()
            continue
        stripped = line.strip()
        if iface and stripped.startswith("inet "):
            ip = stripped.split()[1]
            if iface.startswith(("lo", "tun")):
                continue
            result.setdefault(iface, [])
            if ip not in result[iface]:
                result[iface].append(ip)
    return result


def primary_lan():
    try:
        out = subprocess.run([PY, PICK_LAN], capture_output=True, text=True,
                             timeout=10).stdout.strip()
        return out or None
    except Exception:
        return None


def reap_orphans():
    """Kill PPID-1 leftovers of our own scripts from a previous watcher
    incarnation (Termux kill / runsv restart). Supervised processes have
    a live parent (runsv/watcher) and are never touched; orphans hold
    :8000/:1080 binds hostage and cause 'Address already in use' flaps
    until they are gone. Their supervised replacements spawn right
    after, with the binds free."""
    me = os.getpid()
    killed = 0
    try:
        names = os.listdir("/proc")
    except OSError:
        return
    for name in names:
        if not name.isdigit():
            continue
        pid = int(name)
        if pid == me:
            continue
        try:
            with open(f"/proc/{pid}/cmdline", "rb") as f:
                cmd = f.read().replace(b"\x00", b" ").decode("utf-8", "replace")
            if not any(s in cmd for s in ("serve_library.py", "direct_proxy.py", "media_binds_watcher.py")):
                continue
            with open(f"/proc/{pid}/stat") as f:
                ppid = int(f.read().rsplit(")", 1)[1].split()[1])
        except (OSError, ValueError, IndexError):
            continue
        if ppid != 1:
            continue
        try:
            os.kill(pid, signal.SIGTERM)
            killed += 1
            log(f"reaped PPID-1 orphan pid={pid} ({cmd.strip()[:90]})")
        except OSError:
            pass
    if killed:
        time.sleep(min(0.5 * killed, 2.0))  # let binds release before spawning


def _proxy_answers(ip):
    """True if a SOCKS5 greeting answers on ip:PROXY_PORT (an unsupervised
    proxy instance from a previous watcher incarnation)."""
    try:
        with socket.create_connection((ip, int(PROXY_PORT)), timeout=1.5) as s:
            s.sendall(b"\x05\x01\x00")
            return s.recv(2) == b"\x05\x00"
    except OSError:
        return False


def main():
    log(f"watcher starting (server={SERVER})")
    children = {}  # ip -> Popen
    proxy_children = {}  # ip -> Popen (SOCKS5 on the same addresses)
    proxy_external = {}  # ip -> last adoption-probe time (unsupervised listener)
    logf = open(LOG, "ab", buffering=0)
    proxy_logf = open(PROXY_LOG, "ab", buffering=0)
    reap_orphans()
    while True:
        try:
            lan = primary_lan()
            desired = set()
            for iface, ips in current_ips().items():
                for ip in ips:
                    # Never bind LAN addresses (192.168.254.x, 192.168.12.x,
                    # or any 192.168.x.x that isn't Wi-Fi Direct 49.x).
                    if ip.startswith("192.168.") and not ip.startswith("192.168.49."):
                        continue
                    if ip == lan:
                        continue  # owned by flametv-media
                    if is_private_kept(ip):
                        desired.add(ip)
            # Stop vanished addresses / dead children.
            for ip in list(children):
                proc = children[ip]
                if ip not in desired or proc.poll() is not None:
                    if proc.poll() is None:
                        proc.terminate()
                        try:
                            proc.wait(timeout=5)
                        except Exception:
                            proc.kill()
                    log(f"stopped :8000 on {ip} (iface gone or child exited rc={proc.poll()})")
                    del children[ip]
            # Start newly appeared addresses.
            for ip in sorted(desired):
                if ip not in children:
                    proc = subprocess.Popen(
                        [PY, SERVER, "--port", "8000", "--bind", ip,
                         "--directory", ROOT],
                        stdout=logf, stderr=logf, cwd=TERMUX_HOME)
                    children[ip] = proc
                    log(f"serving :8000 on {ip} pid={proc.pid}")
            # SOCKS5 internet proxy on the same direct-link addresses:
            # a TV on Wi-Fi Direct has no gateway, so FlameTV routes its
            # internet hosts (TMDB/updates/posters) through the phone on
            # PROXY_PORT while direct-connected.
            for ip in list(proxy_children):
                proc = proxy_children[ip]
                if ip not in desired or proc.poll() is not None:
                    if proc.poll() is None:
                        proc.terminate()
                        try:
                            proc.wait(timeout=5)
                        except Exception:
                            proc.kill()
                    log(f"stopped proxy :{PROXY_PORT} on {ip} (iface gone or child exited rc={proc.poll()})")
                    del proxy_children[ip]
            # SOCKS5 :1080 retired (app >=1.4.28 + the TV's system proxy
            # both use the HTTP proxy on :8000 in serve_library).
            # Adoption/spawn code below kept for manual re-enable only.
            for ip in sorted(desired):
                if False and ip not in proxy_children:  # SOCKS retired: HTTP proxy on :8000
                    # Adopt a live unsupervised proxy instead of spawning
                    # a duplicate that dies with 'Address already in use'
                    # (re-probe at most every 30 s; the maintenance bot
                    # reaps the orphan, then we spawn supervised).
                    last_probe = proxy_external.get(ip, 0)
                    if time.time() - last_probe < 30 or _proxy_answers(ip):
                        if ip not in proxy_external:
                            log(f"proxy already listening on {ip}:{PROXY_PORT} - adopting, not spawning a duplicate")
                        proxy_external[ip] = time.time()
                        continue
                    proxy_external.pop(ip, None)
                    proc = subprocess.Popen(
                        [PY, PROXY, "--bind", ip, "--port", PROXY_PORT],
                        stdout=proxy_logf, stderr=proxy_logf, cwd=TERMUX_HOME)
                    proxy_children[ip] = proc
                    log(f"proxy :{PROXY_PORT} socks5 on {ip} pid={proc.pid}")
        except Exception as e:  # never die: retry next cycle
            log(f"cycle error: {e!r}")
        time.sleep(3)


if __name__ == "__main__":
    main()
