#!/usr/bin/env python3
"""Hardened FlameTV library server (Termux fallback + Docker virtual drive).

Drop-in replacement for ``python3 -m http.server`` with the pieces a media
library actually needs:

  * HTTP Range requests (206/416) so ExoPlayer can stream and seek - the
    stdlib server IGNORES Range and sends the whole file every time.
  * Optional HTTP Basic auth (constant-time compare). Set via
    ``--password-file`` (Termux: ``~/.flametv_server_password``), the
    ``FLAMETV_PASSWORD`` environment variable, or ``--password``.
    Username defaults to ``flametv`` (``FLAMETV_USER`` / ``--user``).
    With no password configured the server is open - only ever run it
    bound to a home-LAN address (the start scripts do this for you).
  * Directory listings in the same relative-href format
    VirtualFolderCrawler understands. Path traversal is rejected by
    SimpleHTTPRequestHandler.translate_path (canonicalised under the
    served directory).
  * No Python/version banner leakage (``Server`` header is generic).

Usage:
  python3 serve_library.py [--port 8000] [--bind 192.168.1.20]
      [--directory /storage/emulated/0/FlameTV]
      [--password-file ~/.flametv_server_password] [--user flametv]
"""
import argparse
import base64
import hashlib
import hmac
import ipaddress
from dataclasses import asdict
import html
import http.client
import json
import os
import socket
import select
import shutil
import socketserver
import struct
import subprocess
import sys
import threading
import time
import urllib.parse
import zipfile
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote
def _is_public_ip(ip):
    """True when *ip* is a globally routable unicast address."""
    if ip.version == 6 and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    return not (
        ip.is_private or ip.is_loopback or ip.is_link_local
        or ip.is_reserved or ip.is_multicast or ip.is_unspecified
    )


def _proxy_target_allowed(host, port):
    """Reject private/loopback/link-local/metadata proxy targets.

    The forward proxy exists to give the TV internet access. Letting it dial
    RFC1918/ULA/link-local/metadata addresses turns it into an internal
    network scanner (SSRF). The library's own loopback hairpin is allowed
    by the caller, not here.
    """
    try:
        infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except OSError:
        return False
    if not infos:
        return False
    for info in infos:
        try:
            ip = ipaddress.ip_address(info[4][0])
        except ValueError:
            return False
        if not _is_public_ip(ip):
            return False
    return True


def _safe_header_value(value):
    """Strip CR/LF so an upstream header cannot split the response."""
    return str(value).replace("\r", "").replace("\n", "")


def _path_under(path, roots):
    """True when *path* (symlinks resolved) is inside one of *roots*."""
    real = os.path.realpath(path)
    for root in roots:
        base = os.path.realpath(root)
        if real == base or real.startswith(base + os.sep):
            return True
    return False


# "Play now" streaming sessions. Imported lazily-tolerant: if the module is
# missing the library server still works exactly as before.
try:
    import flametv_streams as _streams
except Exception as _streams_error:  # noqa: BLE001
    _streams = None
    sys.stderr.write(
        "[serve_library] streaming disabled: %s\n" % _streams_error
    )

# Archive.org public-domain torrent search (lazy-tolerant import).
try:
    import archive_org_torrents as _arch_torrents
except Exception as _arch_error:  # noqa: BLE001
    _arch_torrents = None
    sys.stderr.write(
        "[serve_library] archive.org torrents disabled: %s\n" % _arch_error
    )

# Stremio addon registry + fan-out (lazy-tolerant import).
try:
    import stremio_addons as _stremio_addons
except Exception as _sa_error:  # noqa: BLE001
    _stremio_addons = None
    sys.stderr.write(
        "[serve_library] stremio addons disabled: %s\n" % _sa_error
    )

# YTS (Yify) movie torrents (lazy-tolerant import).
try:
    import yts_torrents as _yts_torrents
except Exception as _yt_error:  # noqa: BLE001
    _yts_torrents = None
    sys.stderr.write(
        "[serve_library] YTS torrents disabled: %s\n" % _yt_error
    )


# TorrentClaw torrents (lazy-tolerant import).
try:
    import torrentclaw_torrents as _torrentclaw_torrents
except Exception as _tc_error:  # noqa: BLE001
    _torrentclaw_torrents = None
    sys.stderr.write(
        "[serve_library] TorrentClaw torrents disabled: %s\n" % _tc_error
    )

# The Pirate Bay (apibay.org JSON behind search.php?q=...&cat=0).
try:
    import thepiratebay_torrents as _tpb_torrents
except Exception as _tpb_error:  # noqa: BLE001
    _tpb_torrents = None
    sys.stderr.write(
        "[serve_library] ThePirateBay torrents disabled: %s\n" % _tpb_error
    )

# TorBox debrid (lazy-tolerant import).
try:
    import torbox_torrents as _torbox_torrents
except Exception as _tb_error:  # noqa: BLE001
    _torbox_torrents = None
    sys.stderr.write(
        "[serve_library] TorBox debrid disabled: %s\n" % _tb_error
    )

_TORBOX_MAX_FILE_BYTES = 200 * 1024 * 1024 * 1024  # Standard guardrail: 200 GiB


def _torbox_playback_score(candidate):
    """Rank hardware-decodable HEVC/H.264/AV1 at 10-35 Mbps over raw remuxes.

    Without duration metadata, a 1.5-40 GiB file is a good size proxy for
    ~10-35 Mbps encodes (feature films ~9-31 GiB, episodes ~3-12 GiB).
    """
    hay = " ".join(str(candidate.get(k) or "") for k in (
        "title", "quality", "provider", "url", "name"
    )).lower()
    size = int(candidate.get("size") or 0)
    gib = size / float(1024 ** 3)
    score = _stream_compat_bonus(candidate) * 2
    if 1.5 <= gib <= 40.0:
        score += 6
    elif gib > 80.0:
        score -= 6
    if any(tok in hay for tok in ("hevc", "x265", "h265", "x264", "h264", "av1")):
        score += 4
    if any(tok in hay for tok in ("aac", "ac3", "eac3", "ddp", "dd5", "atmos")):
        score += 2
    if any(tok in hay for tok in ("remux", "bd50", "untouched", "truehd", "dts-hd")):
        score -= 5
    if candidate.get("torbox"):
        score += 3
    return score


def _torbox_upgrade_candidates(candidates, client_ip):
    """Replace batch-verified cached TorBox magnets with fresh direct links.

    Guardrails for TorBox Standard:
      - batch-verify hashes in ONE /torrents/checkcached call (no per-magnet spam)
      - drop any file/entry over 200 GiB
      - cap requestdl calls per /api/resolve so a resolve cannot stall or burn
        API quota
      - rank hardware-decodable mid-bitrate encodes ahead of raw remuxes
    """
    if _torbox_torrents is None or not _torbox_torrents.TORBOX_API_KEY:
        return candidates

    candidates[:] = [
        _c for _c in candidates
        if int(_c.get("size") or 0) <= _TORBOX_MAX_FILE_BYTES
    ]

    magnets = [
        _c for _c in candidates
        if str(_c.get("url", "")).startswith("magnet:")
    ]
    hashes = [_torbox_torrents.extract_info_hash(_c["url"]) for _c in magnets]
    cached_map = _torbox_torrents.batch_check_cached(hashes) if hashes else {}
    verified = bool(cached_map)

    def _is_cached(_c):
        return bool(cached_map.get(
            _torbox_torrents.extract_info_hash(_c["url"]), {}
        ).get("cached"))

    ordered = sorted(
        (_c for _c in magnets if _is_cached(_c)),
        key=lambda _c: -_torbox_playback_score(_c),
    )

    def _apply_link(_c, _res):
        if not _res.get("ok"):
            _c.pop("torbox", None)
            return False
        file_size = int(_res.get("file_size") or 0)
        if file_size > _TORBOX_MAX_FILE_BYTES:
            _c["size"] = file_size
            _c.pop("torbox", None)
            return False
        _c["url"] = _res["url"]
        _c["torbox"] = True
        _c["provider"] = (_c.get("provider", "") + " (TorBox)").strip()
        if file_size:
            _c["size"] = file_size
        return True

    upgraded = 0
    limit = getattr(_torbox_torrents, "MAX_UPGRADES_PER_RESOLVE", 12)
    for _c in ordered:
        if upgraded >= limit:
            break
        upgraded += 1
        _res = _torbox_torrents.get_download_link_ex(_c["url"], user_ip=client_ip)
        if _apply_link(_c, _res):
            continue
        if _res.get("status") == "link_offline":
            time.sleep(2)
            _apply_link(_c, _torbox_torrents.get_download_link_ex(
                _c["url"], user_ip=client_ip
            ))

    # With a successful checkcached batch, keep only direct links and
    # batch-verified cached magnets: TorBox Standard streams cached items,
    # never waits on peers for an uncached torrent.
    if verified:
        candidates[:] = [
            _c for _c in candidates
            if not str(_c.get("url", "")).startswith("magnet:") or _is_cached(_c)
        ]
    for _c in candidates:
        _c["torbox_score"] = _torbox_playback_score(_c)
    return candidates


# AI optimization layer via Kilo Gateway (lazy-tolerant import).
try:
    import ai_assistant as _ai
except Exception as _ai_error:  # noqa: BLE001
    _ai = None
    sys.stderr.write(
        "[serve_library] AI assistant disabled: %s\n" % _ai_error
    )


# --------------------------------------------------------------------------
# Transcode probing (cached per file version)
# --------------------------------------------------------------------------

_PROBE_CACHE = {}

# Live transcode encoders, pid -> {"proc", "last_out", "started"}. The
# reaper thread kills any encoder that stops producing output (a wedged
# decoder can otherwise spin at 100% CPU forever, as happened once for
# 25 minutes) plus any stray/orphaned ffmpeg burning CPU that this
# server spawned but lost track of.
_active_transcodes = {}

# Remote-control command queue: phone app posts commands via
# POST /api/remote/send; the TV long-polls GET /api/remote/poll?since=<seq>.
# Commands are local-only / token-gated and restricted to a strict allowlist.
# Each entry: {"seq": int, "cmd": str, "op": str|None, "ms": int|None, "ts": float}
_remote_cmds = []
_remote_seq = 0
_remote_lock = __import__("threading").Lock()
_MAX_REMOTE_CMDS = 200


def _remote_allow(op):
    return op in {
        "up", "down", "left", "right", "ok", "back", "home",
        "play", "pause", "volup", "voldown", "seek", "stop", "menu",
    }


def _remote_push(cmd, op=None, ms=None):
    global _remote_seq
    with _remote_lock:
        _remote_seq += 1
        entry = {
            "seq": _remote_seq,
            "cmd": cmd,
            "op": op,
            "ms": int(ms) if ms else None,
            "ts": time.time(),
        }
        _remote_cmds.append(entry)
        # Cap the queue so a disconnected TV never lets it grow unbounded.
        if len(_remote_cmds) > _MAX_REMOTE_CMDS:
            del _remote_cmds[: len(_remote_cmds) - _MAX_REMOTE_CMDS]
        return _remote_seq


def _remote_pop(since):
    with _remote_lock:
        return [e for e in _remote_cmds if e["seq"] > since], _remote_seq


def _kill_proc(proc, why):
    try:
        sys.stderr.write("[serve_library] transcode reaper: %s (pid %s)\n" % (why, proc.pid))
        sys.stderr.flush()
    except Exception:
        pass
    try:
        proc.terminate()
        try:
            proc.wait(timeout=5)
            return
        except Exception:
            pass
        proc.kill()
    except Exception:
        pass


def start_transcode_reaper():
    def _run():
        while True:
            time.sleep(30)
            now = time.time()
            for pid, info in list(_active_transcodes.items()):
                proc = info["proc"]
                if proc.poll() is not None:
                    _active_transcodes.pop(pid, None)
                elif now - info["last_out"] > 180:
                    _active_transcodes.pop(pid, None)
                    _kill_proc(proc, "encoder stalled (no output for 180s)")
            # Sweep /proc for ffmpeg we spawned but no longer track (or
            # orphans reparented to init that already burned >2 min CPU).
            try:
                ticks = os.sysconf("SC_CLK_TCK")
                entries = os.listdir("/proc")
            except (OSError, ValueError):
                continue
            for name in entries:
                if not name.isdigit():
                    continue
                pid = int(name)
                if pid in _active_transcodes:
                    continue
                try:
                    with open("/proc/%d/cmdline" % pid, "rb") as fh:
                        argv0 = fh.read().split(b"\0", 1)[0]
                    if os.path.basename(argv0) != b"ffmpeg":
                        continue
                    with open("/proc/%d/stat" % pid) as fh:
                        parts = fh.read().rsplit(") ", 1)[-1].split()
                    ppid = int(parts[1])
                    cpu_s = (int(parts[11]) + int(parts[12])) / ticks
                except (OSError, ValueError, IndexError):
                    continue
                if ppid == os.getpid() or (ppid == 1 and cpu_s > 120):
                    try:
                        sys.stderr.write(
                            "[serve_library] transcode reaper: killing stray ffmpeg pid %d (ppid %d, cpu %.0fs)\n"
                            % (pid, ppid, cpu_s))
                        sys.stderr.flush()
                        os.kill(pid, 15)
                    except OSError:
                        pass
    threading.Thread(target=_run, name="transcode-reaper", daemon=True).start()
_PROBE_LOCK = threading.Lock()
_HW_ENCODE_OK = None
_TEXT_SUB_CODECS = {"subrip", "ass", "ssa", "mov_text", "text", "webvtt", "ttml"}
_HW_DECODERS = {
    "hevc": "hevc_mediacodec",
    "h264": "h264_mediacodec",
    "av1": "av1_mediacodec",
    "vp9": "vp9_mediacodec",
    "mpeg2video": "mpeg2_mediacodec",
    "mpeg4": "mpeg4_mediacodec",
}


def _stream_compat_bonus(candidate):
    """MP4/AAC tie-break for TorBox/direct candidate sorting (lowest risk)."""
    if _streams is None:
        return 0
    try:
        return _streams.playback_compat_bonus(
            candidate.get("url", ""),
            candidate.get("provider", ""),
            candidate.get("quality", ""),
            candidate.get("title", ""),
            candidate.get("name", ""),
        )
    except Exception:  # noqa: BLE001
        return 0


def _find_binary(name):
    found = shutil.which(name)
    if found:
        return found
    for cand in (
        "/data/data/com.termux/files/usr/bin/" + name,
        "/usr/bin/" + name,
        "/usr/local/bin/" + name,
    ):
        if os.path.isfile(cand) and os.access(cand, os.X_OK):
            return cand
    return None


def _probe_media(path, roots=None):
    """ffprobe stream list for path (cached), or None when unavailable.

    *roots* (when provided) confines the probe to served/torrent directories;
    the path comes from request data, so it must never reach ffprobe as an
    arbitrary filesystem path (path traversal).
    """
    if roots is not None and not _path_under(path, roots):
        return None
    try:
        st = os.stat(path)
        key = (path, st.st_size, st.st_mtime_ns)
    except OSError:
        return None
    with _PROBE_LOCK:
        if key in _PROBE_CACHE:
            return _PROBE_CACHE[key]
    streams = None
    ffprobe = _find_binary("ffprobe")
    if ffprobe:
        try:
            out = subprocess.run(
                [
                    ffprobe, "-hide_banner", "-loglevel", "error",
                    "-show_entries",
                    "stream=index,codec_type,codec_name,width,height,"
                    "disposition:stream_tags=language",
                    "-of", "json", path,
                ],
                capture_output=True, text=True, timeout=30,
            )
            if out.returncode == 0:
                streams = (json.loads(out.stdout or "{}").get("streams") or [])
        except Exception:  # noqa: BLE001 - probe is best-effort
            streams = None
    with _PROBE_LOCK:
        _PROBE_CACHE[key] = streams
    return streams


def _hw_encode_ok(ffmpeg):
    """True when the hardware H.264 encoder really produces output here."""
    global _HW_ENCODE_OK
    if _HW_ENCODE_OK is not None:
        return _HW_ENCODE_OK
    _HW_ENCODE_OK = False
    try:
        out = subprocess.run(
            [
                ffmpeg, "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc=size=640x360:rate=30:duration=1",
                "-c:v", "h264_mediacodec", "-b:v", "1M",
                "-f", "null", "-",
            ],
            capture_output=True, timeout=30,
        )
        _HW_ENCODE_OK = out.returncode == 0
    except Exception:  # noqa: BLE001
        _HW_ENCODE_OK = False
    return _HW_ENCODE_OK


def _transcode_ladder(target_w):
    """(video_kbps, maxrate_kbps, bufsize_kbit) for an output width."""
    if target_w <= 854:
        return 1800, 2160, 3600
    if target_w <= 1280:
        return 3000, 3600, 6000
    return 6000, 7200, 12000


# --------------------------------------------------------------------------
# Mirrored-APK manifest (LAN update check without DNS)
# --------------------------------------------------------------------------

_APK_INFO_CACHE = {}


def _axml_string_pool(data):
    """Strings from the string-pool chunk of a binary AndroidManifest."""
    off = 8
    while off + 8 <= len(data):
        ctype, hsize, csize = struct.unpack_from("<HHI", data, off)
        if ctype == 0x0001:
            count, _styles, flags, strs_start, _ = struct.unpack_from(
                "<IIIII", data, off + 8
            )
            utf8 = bool(flags & 0x100)
            offsets = struct.unpack_from("<%dI" % count, data, off + hsize)
            base = off + strs_start
            strings = []
            for offset in offsets:
                pos = base + offset
                if utf8:
                    def _rd_len(p):
                        first = data[p]
                        if first & 0x80:
                            return ((first & 0x7F) << 8) | data[p + 1], p + 2
                        return first, p + 1

                    _, pos = _rd_len(pos)
                    blen, pos = _rd_len(pos)
                    strings.append(data[pos:pos + blen].decode("utf-8", "replace"))
                else:
                    length = struct.unpack_from("<H", data, pos)[0]
                    pos += 2
                    if length & 0x8000:
                        length = ((length & 0x7FFF) << 16) | struct.unpack_from(
                            "<H", data, pos
                        )[0]
                        pos += 2
                    strings.append(
                        data[pos:pos + length * 2].decode("utf-16-le", "replace")
                    )
            return strings
        if csize == 0:
            break
        off += csize
    return []


def _apk_version_fields(path):
    """(versionName, versionCode) from an APK's binary AndroidManifest."""
    with zipfile.ZipFile(path) as archive:
        data = archive.read("AndroidManifest.xml")
    pool = _axml_string_pool(data)
    version_name = None
    version_code = None
    off = 8
    while off + 8 <= len(data):
        ctype, _hsize, csize = struct.unpack_from("<HHI", data, off)
        if ctype == 0x0102:  # START_ELEMENT
            attr_start, attr_size, attr_count = struct.unpack_from(
                "<HHH", data, off + 24
            )
            abase = off + 16 + attr_start
            for index in range(attr_count):
                at = abase + index * attr_size
                _ns, name_idx, raw_idx = struct.unpack_from("<III", data, at)
                _sz, _res0, dtype, dval = struct.unpack_from("<HBBI", data, at + 12)
                if name_idx >= len(pool):
                    continue
                if pool[name_idx] == "versionName":
                    if raw_idx != 0xFFFFFFFF and raw_idx < len(pool):
                        version_name = pool[raw_idx]
                    elif dtype == 3 and dval < len(pool):
                        version_name = pool[dval]
                elif pool[name_idx] == "versionCode" and dtype == 16:
                    version_code = dval
            if version_name is not None:
                break
        if csize == 0:
            break
        off += csize
    return version_name, version_code


def _mirrored_apk_path(directory):
    """Newest FlameTV.apk across one directory or a list of directories."""
    if isinstance(directory, (list, tuple)):
        paths = [os.path.join(d or ".", "FlameTV.apk") for d in directory]
    else:
        paths = [os.path.join(directory or ".", "FlameTV.apk")]
    existing = []
    for path in paths:
        try:
            existing.append((os.stat(path).st_mtime, path))
        except OSError:
            pass
    if not existing:
        return None
    return max(existing, key=lambda item: item[0])[1]


def _mirrored_apk_info(directory):
    """Version/size/SHA-256 of the FlameTV.apk mirrored in [directory].

    Cached by (mtime, size) so repeat checks cost one stat. Returns None
    when no readable APK is mirrored.
    """
    path = _mirrored_apk_path(directory)
    if path is None:
        return None
    try:
        st = os.stat(path)
    except OSError:
        return None
    key = (st.st_mtime_ns, st.st_size)
    cached = _APK_INFO_CACHE.get(key)
    if cached is not None:
        return cached
    try:
        version_name, version_code = _apk_version_fields(path)
        if version_name is None:
            return None
        digest = hashlib.sha256()
        with open(path, "rb") as fh:
            for chunk in iter(lambda: fh.read(1024 * 1024), b""):
                digest.update(chunk)
    except (OSError, zipfile.BadZipFile, struct.error, KeyError, IndexError):
        return None
    info = {
        "versionName": version_name,
        "versionCode": version_code,
        "sha256": digest.hexdigest(),
        "size": st.st_size,
    }
    _APK_INFO_CACHE.clear()
    _APK_INFO_CACHE[key] = info
    return info


# Client buffer-health telemetry (TV -> server) for split-load catch-up.
# The TV reports buffered/position/duration while playing a torrent /stream;
# the server stores it per sid and can use it to prefetch ahead when the client
# is draining (see _proxy_torrserver_stream).
_STREAM_HEALTH: dict = {}
_STREAM_HEALTH_LOCK = threading.Lock()
_STREAM_KICK_TS: dict = {}
_STREAM_KICK_LOCK = threading.Lock()


def _record_stream_health(sid: str, payload: dict) -> dict:
    try:
        with _STREAM_HEALTH_LOCK:
            merged = {**( _STREAM_HEALTH.get(sid) or {}), **payload, "ts": time.time()}
            _STREAM_HEALTH[sid] = merged
        return merged
    except Exception:
        return {}


def _get_stream_health(sid: str) -> dict:
    with _STREAM_HEALTH_LOCK:
        return dict(_STREAM_HEALTH.get(sid) or {})


def _kick_stream_ahead(target: dict, start: int, ahead: int = 16 * 1024 * 1024) -> None:
    """Background prefetch kick: ask TorrServer to also fetch a chunk ahead of the
    client's read cursor when the TV reports its buffer draining. Doesn't alter
    the streamed body; just advances the torrent download frontier."""
    try:
        ts_url = os.environ.get("FLAMETV_TORRSERVER_URL") or "http://127.0.0.1:8090"
        hp = ts_url.split("://", 1)[-1].rstrip("/")
        thost, _, tport = hp.partition(":")
        try:
            tport = int(tport or 8090)
        except ValueError:
            tport = 8090
        upstream_path = "/stream/%s?link=%s&index=%s&play" % (
            urllib.parse.quote(str(target["name"])),
            urllib.parse.quote(str(target["hash"])),
            target["fileId"],
        )
        end = max(start + 1, start + ahead)
        def _run():
            try:
                conn = http.client.HTTPConnection(thost, tport, timeout=30)
                conn.request("GET", upstream_path, headers={"Range": f"bytes={start}-{end}"})
                resp = conn.getresponse()
                # Read and discard a bounded amount so TorrServer fetches ahead.
                total = 0
                while total < ahead:
                    chunk = resp.read(256 * 1024)
                    if not chunk:
                        break
                    total += len(chunk)
                conn.close()
            except Exception:
                pass
        threading.Thread(target=_run, daemon=True).start()
    except Exception:
        pass


class RangeRequestHandler(SimpleHTTPRequestHandler):
    server_version = "FlameTV/1.0"
    sys_version = ""
    # HTTP/1.1 keep-alive: ExoPlayer reuses one connection for its many
    # Range requests instead of a fresh TCP handshake per request. Every
    # response path sets Content-Length, except the intentionally
    # close-delimited transcode / growing-stream bodies, which set
    # close_connection explicitly.
    protocol_version = "HTTP/1.1"

    # Correct MIME types for every container FlameTV plays, so Media3/ExoPlayer
    # (and browsers) receive the right type even for extensions Python's
    # mimetypes database does not know (mkv/divx/rmvb/...).
    extensions_map = {
        **SimpleHTTPRequestHandler.extensions_map,
        ".mkv": "video/x-matroska",
        ".m4v": "video/mp4",
        ".avi": "video/x-msvideo",
        ".divx": "video/x-msvideo",
        ".mov": "video/quicktime",
        ".webm": "video/webm",
        ".ts": "video/mp2t",
        ".mts": "video/mp2t",
        ".m2ts": "video/mp2t",
        ".vob": "video/mp2t",
        ".mpg": "video/mpeg",
        ".mpeg": "video/mpeg",
        ".m2v": "video/mpeg",
        ".wmv": "video/x-ms-wmv",
        ".asf": "video/x-ms-asf",
        ".flv": "video/x-flv",
        ".f4v": "video/x-flv",
        ".3gp": "video/3gpp",
        ".3g2": "video/3gpp2",
        ".ogv": "video/ogg",
        ".rmvb": "application/vnd.rn-realmedia-vbr",
        ".srt": "text/plain; charset=utf-8",
        ".vtt": "text/vtt",
        ".ass": "text/plain; charset=utf-8",
        ".ssa": "text/plain; charset=utf-8",
        ".sub": "text/plain; charset=utf-8",
    }

    # Set from env/file in main(); (user, password) or None = open server.
    credentials = None

    def __init__(self, *args, directories=None, **kwargs):
        if directories:
            self.directories = list(directories)
        super().__init__(*args, **kwargs)

    def _root_dirs(self):
        dirs = getattr(self, "directories", None)
        if dirs:
            return dirs
        return [getattr(self, "directory", None) or "."]

    def _relative_under_root(self, path):
        real = os.path.realpath(path)
        for root in self._root_dirs():
            base = os.path.realpath(root)
            if real == base:
                return ""
            if real.startswith(base + os.sep):
                return os.path.relpath(real, base)
        return ""

    def translate_path(self, path):
        # Resolve against every configured library folder (first match wins)
        # without allowing traversal outside any root.
        raw = path.split("?", 1)[0].split("#", 1)[0]
        rel = unquote(raw, errors="surrogatepass")
        parts = []
        for seg in rel.split("/"):
            if not seg or seg in (".", ".."):
                continue
            parts.append(seg)
        fallback = None
        for root in self._root_dirs():
            base = os.path.realpath(root)
            cand = os.path.realpath(os.path.join(base, *parts)) if parts else base
            if cand != base and not cand.startswith(base + os.sep):
                continue
            if fallback is None:
                fallback = cand
            if os.path.exists(cand):
                return cand
        if fallback is not None:
            return fallback
        return os.path.join(self._root_dirs()[0], *parts)

    # -- auth -------------------------------------------------------------
    def _is_local_client(self):
        # Return True if the connecting IP is a private/LAN subnet that should
        # be auto-authorized without needing a token. We trust devices on the
        # same hotspot/LAN; remote/internet clients must present a valid token.
        remote = self.client_address[0] if self.client_address else ""
        # Hotspot/ LAN ranges
        local_ranges = [
            "127.0.0.1", "::1",
            "192.168.", "169.254.",   # link-local
            "10.", "10.0.0.0/8",
            "172.16.", "172.31.",   # 172.16.0.0/12
            "100.64.", "100.127.",  # CGNAT
        ]
        for r in local_ranges:
            if remote.startswith(r):
                return True
        return False

    def _server_token(self):
        # Token can come from env var or a file written by the phone (auto-push).
        t = os.environ.get("FLAMETV_AUTH_TOKEN", "").strip()
        if t:
            return t
        try:
            with open(os.path.expanduser("~/.flametv_auth_token")) as f:
                return f.read().strip()
        except Exception:
            return ""

    def _authorized(self):
        # If FLAMETV_AUTH_TOKEN is set: local/LAN clients are auto-authorized
        # (any device that joins the hotspot works out of the box); remote/
        # internet clients must present the token (Bearer header or ?token=
        # query param for stream URLs that cannot carry headers).
        token = self._server_token()
        if token:
            if self._is_local_client():
                return True  # auto-authorized on hotspot/LAN
            header = self.headers.get("Authorization", "")
            if header.startswith("Bearer ") and hmac.compare_digest(header[7:].strip(), token):
                return True
            qs = self.path.split("?", 1)[1] if "?" in self.path else ""
            for part in qs.split("&"):
                if "=" in part:
                    k, v = part.split("=", 1)
                    if k.strip().lower() == "token" and hmac.compare_digest(urllib.parse.unquote(v).strip(), token):
                        return True
            return False  # remote without token
        # No token configured: fall back to Basic auth if set.
        if self.credentials is None:
            return True
        header = self.headers.get("Authorization", "")
        if not header.startswith("Basic "):
            return False
        try:
            decoded = base64.b64decode(header[6:].strip()).decode("utf-8", "replace")
        except Exception:
            return False
        expected = f"{self.credentials[0]}:{self.credentials[1]}"
        return hmac.compare_digest(decoded, expected)

    def _is_apk_path(self):
        # The FlameTV installer is a public file (also on GitHub Releases):
        # TVs can download it without a password prompt. Videos stay gated.
        p = self.path.split("?", 1)[0].rstrip("/")
        return p.rsplit("/", 1)[-1].lower() == "flametv.apk"

    def _is_hidden_path(self):
        # The download queue lives in a dot-folder (.requests) and can contain
        # magnet links. Never serve it, even when the server is unauthenticated.
        path = unquote(self.path.split("?", 1)[0])
        return any(part.startswith(".") for part in path.split("/") if part)

    def _require_token(self):
        """Require the shared token even from the LAN.

        Used for endpoints that hand out credentials or change server
        state; any device on the hotspot must present the token rather than
        being trusted just by its subnet.
        """
        if self._is_apk_path():
            return True
        token = self._server_token()
        if token:
            header = self.headers.get("Authorization", "")
            if header.startswith("Bearer ") and hmac.compare_digest(
                    header[7:].strip(), token):
                return True
            qs = self.path.split("?", 1)[1] if "?" in self.path else ""
            for part in qs.split("&"):
                if "=" in part:
                    k, v = part.split("=", 1)
                    if k.strip().lower() == "token" and hmac.compare_digest(
                            urllib.parse.unquote(v).strip(), token):
                        return True
            self.send_response(401)
            self.send_header("WWW-Authenticate", 'Bearer realm="FlameTV"')
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", "12")
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(b"Unauthorized")
            return False
        # No token configured: fall back to the normal (basic/no) auth.
        return self._authorized()

    def _require_auth(self):
        if self._is_apk_path():
            return True
        if self._authorized():
            return True
        self.send_response(401)
        self.send_header("WWW-Authenticate", 'Basic realm="FlameTV library"')
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", "12")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(b"Unauthorized")
        return False

    # -- Range support --------------------------------------------------------
    def send_head(self):
        """Like SimpleHTTPRequestHandler.send_head, plus single-Range."""
        self._range_remaining = None
        path = self.translate_path(self.path.split("?", 1)[0])
        if os.path.isdir(path):
            return super().send_head()
        if not os.path.isfile(path):
            return super().send_head()

        range_header = self.headers.get("Range", "")
        f = open(path, "rb")
        size = os.fstat(f.fileno()).st_size
        start, end, partial = 0, size - 1, False
        if range_header.startswith("bytes="):
            spec = range_header[len("bytes="):].split(",", 1)[0].strip()
            a, _, b = spec.partition("-")
            try:
                if a == "":
                    n = int(b)
                    if 1 <= n <= size:
                        start, partial = size - n, True
                else:
                    start = int(a)
                    if b:
                        end = int(b)
                    partial = True
            except ValueError:
                partial = False
        if partial and (start < 0 or start >= size or end < start):
            f.close()
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{size}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return None
        if partial:
            end = min(end, size - 1)
            self._range_remaining = end - start + 1
            f.seek(start)
        self.send_response(206 if partial else 200)
        self.send_header(
            "Content-Type",
            "application/vnd.android.package-archive"
            if self._is_apk_path() else self.guess_type(path))
        if self._is_apk_path():
            # Force a download (not an inline view) so TV browsers save
            # the installer instead of choking on / trying to play it.
            self.send_header(
                "Content-Disposition", 'attachment; filename="FlameTV.apk"')
        self.send_header("Accept-Ranges", "bytes")
        if partial:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.send_header("Content-Length", str(end - start + 1))
        self.send_header("Last-Modified", self.date_time_string(os.path.getmtime(path)))
        self.end_headers()
        if self.command == "HEAD":
            f.close()
            return None
        return f

    def copyfile(self, source, outputfile, length=None):
        # Self-contained copy (stdlib copyfile signature differs between
        # Python versions). Limits output to the negotiated Range when
        # one is active; otherwise copies the whole source.
        # Fast path: os.sendfile() straight from file to socket (zero
        # copy, no Python-level looping) when both are real FDs; falls
        # back to 1 MiB chunked reads on any error. The shared file
        # offset means a mid-copy fallback continues seamlessly.
        remaining = getattr(self, "_range_remaining", None)
        if remaining is None:
            remaining = length
        use_sendfile = hasattr(os, "sendfile")
        out_fd = src_fd = None
        if use_sendfile:
            try:
                out_fd = self.request.fileno()
                src_fd = source.fileno()
                outputfile.flush()  # headers must hit the wire first
            except (AttributeError, OSError, ValueError):
                use_sendfile = False
        while remaining is None or remaining > 0:
            if use_sendfile:
                try:
                    want = remaining if remaining is not None else 1 << 30
                    n = os.sendfile(out_fd, src_fd, None, want)
                except (BrokenPipeError, ConnectionResetError):
                    break
                except (OSError, ValueError):
                    use_sendfile = False
                    continue
                if n == 0:
                    break
                if remaining is not None:
                    remaining -= n
                continue
            to_read = 1024 * 1024 if remaining is None else min(1024 * 1024, remaining)
            chunk = source.read(to_read)
            if not chunk:
                break
            try:
                outputfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                break
            if remaining is not None:
                remaining -= len(chunk)
        if getattr(self, "_range_remaining", None) is not None:
            self._range_remaining = remaining or 0

    # -- verbs: GET/HEAD only ---------------------------------------------------
    def _download_page(self, with_body=True):
        # First-install bootstrap for a device that has NO FlameTV yet:
        # it joins the Wi-Fi Direct group (SSID DIRECT-FlameTV, password
        # flametv-direct - shown on the phone's Server Setup screen) or
        # the home LAN, opens this page in any browser, and downloads
        # /FlameTV.apk - deliberately auth-exempt (see _is_apk_path).
        # No pre-existing app or typed server credentials needed; after
        # install the app finds the library by itself (prewired
        # auto-discovery over this same link).
        info = None
        try:
            info = _mirrored_apk_info(self._root_dirs())
        except Exception:
            info = None
        ver = ""
        if info:
            ver = ("<p>Version %s (%s MB) - the latest release, served "
                   "directly by the phone.</p>"
                   % (info.get("versionName", "?"),
                      "%.1f" % (info.get("size", 0) / 1048576.0)))
        host = self.headers.get("Host", "192.168.49.1:8000")
        # NB: named "page", not "html" - the local would shadow the html
        # module used by html.escape(host) below (UnboundLocalError).
        page = (
            "<!DOCTYPE html><html><head><title>FlameTV for your TV</title>"
            '<meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">'
            "<style>body{background:#111;color:#fff;font-family:sans-serif;text-align:center;padding:32px 16px}"
            "h1{font-size:32px}a.btn{display:inline-block;background:#E50914;color:#fff;font-size:24px;"
            "padding:18px 32px;border-radius:10px;text-decoration:none;margin:18px 0}"
            "p{font-size:17px;line-height:1.5;color:#ccc}"
            ".url{font-family:monospace;color:#8ab4f8}</style></head><body>"
            "<h1>Install FlameTV</h1>"
            "<p>No app needed first - this page IS the installer, served by "
            "the phone over your direct link.</p>"
            + ver +
            '<p><a class="btn" href="/FlameTV.apk">Download FlameTV.apk</a></p>'
            "<p><b>How to install on this device:</b><br>"
            "1. Join Wi-Fi Direct network <b>DIRECT-FlameTV</b> "
            "(password <b>flametv-direct</b>) - or stay on home Wi-Fi.<br>"
            "2. Tap Download above and wait for the file.<br>"
            "3. Open the downloaded file (Downloads folder) and tap <b>Install</b>.<br>"
            "4. If asked, allow installs from this browser in Settings<br>"
            "&nbsp;&nbsp;&nbsp;(Android: Settings &gt; Apps &gt; Special app access<br>"
            "&nbsp;&nbsp;&nbsp;&gt; Install unknown apps &gt; your browser &gt; Allow).<br>"
            "5. Open FlameTV - it finds this library automatically. No setup, no typing.</p>"
            "<p>Direct download address (type it in any browser):<br>"
            '<span class="url">http://' + html.escape(host) + '/FlameTV.apk</span></p>'
            "<p>After this one install, future versions update automatically "
            "over the same direct link.</p></body></html>"
        ).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(page)))
        self.end_headers()
        if with_body:
            self.wfile.write(page)

    # -- Direct install endpoint for new users ------------------------------
    def _serve_install_apk(self):
        # First-install bootstrap: any device that has NO FlameTV yet can
        # open http://<phone>:8000/install in a browser, get served the
        # APK directly (auth-exempt), and sideload it. No pre-existing
        # app, no typed server URL - just join DIRECT-FlameTV (or the
        # same LAN) and tap Install.
        apk_path = _mirrored_apk_path(self._root_dirs())
        if not apk_path or not os.path.isfile(apk_path):
            self.send_response(404)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            body = b"FlameTV.apk not installed on this phone yet."
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)
            return
        size = os.path.getsize(apk_path)
        if self.command == "HEAD":
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Disposition", 'attachment; filename="FlameTV.apk"')
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(size))
            self.send_header("Last-Modified", self.date_time_string(os.path.getmtime(apk_path)))
            self.end_headers()
            return
        f = open(apk_path, "rb")
        self.send_response(200)
        self.send_header("Content-Type", "application/vnd.android.package-archive")
        # Force a download (not an inline view) so TV browsers save the
        # installer instead of choking on / trying to play it.
        self.send_header("Content-Disposition", 'attachment; filename="FlameTV.apk"')
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(size))
        self.send_header("Last-Modified", self.date_time_string(os.path.getmtime(apk_path)))
        self.end_headers()
        try:
            while True:
                chunk = f.read(65536)
                if not chunk:
                    break
                self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            f.close()

    # -- Liveness probe -----------------------------------------------------
    def _health(self):
        # Tiny unauthenticated endpoint used by the in-process watchdog and
        # by external monitors to prove the server is actually accepting
        # connections (a hung process can still look "alive" in ps).
        body = b"ok"
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    # -- Compatible-stream transcoding (phone decoder fallback) -------------
    def setup(self):
        super().setup()
        try:
            # Disable Nagle: segment/fragment writes go out immediately
            # instead of waiting ~40ms coalescing delays.
            self.request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass

    def _query_params(self):
        return urllib.parse.parse_qs(
            urllib.parse.urlparse(self.path).query
        )

    def _serve_transcode(self, forced_path=None):
        """Stream an H.264/AAC re-encode for devices whose MediaCodec
        cannot decode the source (e.g. HEVC Main10 on some phones).
        Requested with ?tr=1[&start=<ms>][&w=<max width>]; live stream,
        no Range/seek (start offset is baked into ffmpeg).

        Smoothness measures (the old version capped everything at 720p,
        kept only the first - often non-English - audio track, and
        re-encoded in software at below-realtime speed):
          * ALL audio tracks are mapped and re-encoded to stereo AAC
            with their language tags preserved, plus text subtitles as
            mov_text (bitmap subs are skipped, they cannot convert).
          * Software decode (MediaCodec HW decode is broken for Main10
            in this ffmpeg build - it refuses or spins without output;
            both seen live). libx264 ultrafast/zerolatency encodes
            fastest here (measured 2.2x realtime vs 1.5x for the
            MediaCodec encoder, whose pipeline also skewed A/V sync),
            so it goes first; MediaCodec is only a fallback attempt
            if libx264 fails to produce output.
          * Output is fragmented MP4 with a forced 2s GOP and VBV
            rate control, so the player gets steady, seek-friendly
            segments instead of bursts.
          * Width is capped per device (?w=1280 phone / 1920 TV).
        """
        if forced_path:
            path = forced_path
            if _streams is None or not _streams.is_allowed_path(path):
                self.send_error(403, "transcode source outside allowed directories")
                return
            probe_roots = self._root_dirs() + _streams.allowed_roots()
        else:
            raw_path = self.path.split("?", 1)[0]
            path = self.translate_path(raw_path)
            probe_roots = self._root_dirs()
            # translate_path already drops "..", but re-check the resolved
            # path (symlinks included) against the served roots.
            if not _path_under(path, probe_roots):
                self.send_error(403, "path outside served directories")
                return
        if not os.path.isfile(path):
            self.send_error(404)
            return
        ffmpeg = _find_binary("ffmpeg")
        if not ffmpeg:
            body = (
                b"Transcoding unavailable: install ffmpeg on the phone "
                b"(pkg install ffmpeg), then restart the server."
            )
            self.send_response(503)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)
            return
        params = self._query_params()
        start_ms = 0
        raw_start = (params.get("start") or ["0"])[0]
        if str(raw_start).isdigit():
            start_ms = min(int(raw_start), 24 * 3600 * 1000)
        try:
            max_w = int((params.get("w") or ["1280"])[0])
        except ValueError:
            max_w = 1280
        max_w = max(640, min(1920, max_w))
        max_h = 1080 if max_w >= 1920 else 720

        # --- Stream selection from the probe (all audio + text subs) ---
        streams = _probe_media(path, probe_roots)
        video_index = None
        video_codec = ""
        src_w = 0
        audio_indexes = []
        audio_langs = []
        sub_indexes = []
        sub_langs = []
        if streams:
            for st in streams:
                ctype = st.get("codec_type")
                if ctype == "video":
                    disp = st.get("disposition") or {}
                    if disp.get("attached_pic"):
                        continue
                    if video_index is None:
                        video_index = st.get("index")
                        video_codec = st.get("codec_name") or ""
                        src_w = int(st.get("width") or 0)
                elif ctype == "audio":
                    audio_indexes.append(st.get("index"))
                    audio_langs.append(
                        (st.get("tags") or {}).get("language") or ""
                    )
                elif ctype == "subtitle" and st.get("codec_name") in _TEXT_SUB_CODECS:
                    sub_indexes.append(st.get("index"))
                    sub_langs.append(
                        (st.get("tags") or {}).get("language") or ""
                    )
        target_w = min(src_w, max_w) if src_w else max_w
        # Best format for this setup: >1080p sources re-encode at 720p.
        # Decoding 4K HEVC + encoding 1080p on the phone CPU runs below
        # realtime and stalls playback; 720p H.264 plays smoothly and
        # still looks right on a TV fed over Wi-Fi Direct/LAN. Sources
        # at <=1080p keep the requested width (TV 1920 / phone 1280).
        if src_w > 1920:
            target_w = min(target_w, 1280)
        eff_h = 1080 if target_w >= 1920 else 720
        bitrate, maxrate, bufsize = _transcode_ladder(target_w)

        maps = []
        if video_index is not None:
            maps += ["-map", "0:%d" % video_index]
        else:
            maps += ["-map", "0:v:0"]
        if streams:
            for idx in audio_indexes:
                maps += ["-map", "0:%d" % idx]
            for idx in sub_indexes:
                maps += ["-map", "0:%d" % idx]
        else:
            maps += ["-map", "0:a?"]

        def build(decoder, encoder):
            cmd = [ffmpeg, "-hide_banner", "-loglevel", "error"]
            if start_ms > 0:
                cmd += ["-ss", "%.3f" % (start_ms / 1000.0)]
            if decoder:
                cmd += ["-c:v", decoder]
            # genpts: synthesise timestamps where the container lacks
            # them (some MKV audio starts without PTS) - keeps audio
            # and video locked instead of drifting apart.
            # discardcorrupt/ignore_err: skip damaged frames instead of
            # emitting ghost/gray frames at scene boundaries.
            cmd += ["-fflags", "+genpts+discardcorrupt+sortdts", "-err_detect", "ignore_err", "-i", path]
            cmd += ["-max_muxing_queue_size", "1024", "-vsync", "0"]
            cmd += maps
            cmd += [
                "-vf",
                "scale=w='min(%d,iw)':h='min(%d,ih)':"
                "force_original_aspect_ratio=decrease:"
                "force_divisible_by=2,format=yuv420p" % (target_w, eff_h),
            ]
            if encoder == "mediacodec":
                cmd += [
                    "-c:v", "h264_mediacodec",
                    "-b:v", "%dk" % bitrate,
                    "-maxrate", "%dk" % maxrate,
                    "-bufsize", "%dk" % bufsize,
                    "-profile:v", "100", "-level", "42",
                    "-g", "48", "-keyint_min", "48", "-sc_threshold", "0",
                ]
            else:
                cmd += [
                    "-c:v", "libx264",
                    "-preset", "ultrafast", "-tune", "zerolatency",
                    "-crf", "21",
                    "-maxrate", "%dk" % maxrate,
                    "-bufsize", "%dk" % bufsize,
                    "-force_key_frames", "expr:gte(t,n_forced*2)",
                    "-g", "48", "-keyint_min", "48", "-sc_threshold", "0",
                ]
            if audio_indexes or not streams:
                cmd += [
                    "-c:a", "aac", "-b:a", "128k", "-ac", "2", "-ar", "48000",
                    "-af", "aresample=async=1:first_pts=0",
                ]
                for pos, lang in enumerate(audio_langs):
                    if lang:
                        cmd += [
                            "-metadata:s:a:%d" % pos,
                            "language=%s" % lang,
                        ]
            if sub_indexes:
                cmd += ["-c:s", "mov_text"]
                for pos, lang in enumerate(sub_langs):
                    if lang:
                        cmd += [
                            "-metadata:s:%d" % pos,
                            "language=%s" % lang,
                        ]
            cmd += [
                "-avoid_negative_ts", "1",
                "-f", "mp4",
                "-movflags", "frag_keyframe+empty_moov+default_base_moof",
                "-frag_duration", "2000000",
                "-min_frag_duration", "1000000",
                "pipe:1",
            ]
            return cmd

        # Attempt ladder: libx264 first (fastest + A/V sync), MediaCodec
        # encoder only if libx264 somehow produces nothing. No hardware
        # decode - see docstring (Main10 MediaCodec decode is broken in
        # this ffmpeg build: refuses or spins forever).
        attempts = [(None, "libx264"), (None, "mediacodec")]
        seen = set()
        ladder = []
        for attempt in attempts:
            if attempt not in seen:
                seen.add(attempt)
                ladder.append(attempt)

        if self.command == "HEAD":
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.close_connection = True
            self.end_headers()
            return

        proc = None
        first = b""
        for decoder, encoder in ladder:
            try:
                # stderr inherits the server log (loglevel=error only) so
                # transcode failures stay diagnosable, not silent.
                proc = subprocess.Popen(build(decoder, encoder),
                                        stdout=subprocess.PIPE)
            except OSError:
                proc = None
                continue
            first = b""
            try:
                # Bounded wait: a wedged encoder must trigger the next
                # attempt, not hang the request forever. Raw os.read on
                # the fd keeps select() meaningful (no buffered data).
                ready, _w, _x = select.select(
                    [proc.stdout.fileno()], [], [], 15.0
                )
                if ready:
                    first = os.read(proc.stdout.fileno(), 256 * 1024)
            except (OSError, ValueError):
                first = b""
            if first:
                break
            # This attempt produced nothing (e.g. decoder refused to
            # open): clean up and try the next one.
            try:
                proc.stdout.close()
            except Exception:
                pass
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except Exception:
                proc.kill()
            proc = None
        if proc is None:
            self.send_error(503, "transcoding failed to start")
            return
        try:
            # A vanished client must not pin the encoder forever (this
            # caused a 25-minute runaway transcode): bound writes so a
            # dead socket raises and ffmpeg is reaped in finally below.
            # Fragments arrive every couple of seconds even when the
            # phone encodes slower than realtime, so 30s is generous.
            self.connection.settimeout(30)
        except OSError:
            pass
        # Register with the transcode reaper: if this encoder stops
        # producing output (wedged decoder spinning at 100% CPU), the
        # reaper kills it even if this handler thread is stuck.
        _active_transcodes[proc.pid] = {
            "proc": proc, "last_out": time.time(), "started": time.time(),
        }
        try:
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Cache-Control", "no-store")
            # Close-delimited body (no Content-Length): with HTTP/1.1
            # keep-alive the client must be told the connection ends.
            self.send_header("Connection", "close")
            self.close_connection = True
            self.end_headers()
            try:
                if first:
                    self.wfile.write(first)
                    self.wfile.flush()
                while True:
                    ready, _w, _x = select.select(
                        [proc.stdout.fileno()], [], [], 60.0
                    )
                    if not ready:
                        break  # encoder stalled; finally reaps it
                    chunk = os.read(proc.stdout.fileno(), 256 * 1024)
                    if not chunk:
                        break
                    info = _active_transcodes.get(proc.pid)
                    if info is not None:
                        info["last_out"] = time.time()
                    self.wfile.write(chunk)
                    self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError):
                pass  # client went away - normal for channel surfing
        finally:
            _active_transcodes.pop(proc.pid, None)
            try:
                proc.stdout.close()
            except Exception:
                pass
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except Exception:
                proc.kill()

    # -- "Play now" torrent streaming --------------------------------------
    def _apk_version(self):
        info = _mirrored_apk_info(self._root_dirs())
        if info is None:
            self._send_json({"ok": False, "detail": "no mirrored APK"}, 404)
            return
        payload = {"ok": True}
        payload.update(info)
        self._send_json(payload)

    def _send_json(self, payload, code=200):
        body = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _send_text(self, text, code=200):
        body = text.encode("utf-8", "replace")
        self.send_response(code)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _proxy_log_path(self):
        # direct_proxy.py (started by media_binds_watcher.py) logs next
        # to this script; the TV's Internet page tails + clears it here.
        return os.path.join(
            os.path.dirname(os.path.abspath(__file__)), "direct_proxy.log"
        )

    def _proxy_log(self, clear):
        path = self._proxy_log_path()
        if clear:
            try:
                open(path, "w").close()
            except OSError as error:
                self._send_text("could not clear proxy log: %s\n" % error, 500)
                return
            self._send_text("proxy log cleared\n")
            return
        try:
            with open(path, "rb") as fh:
                fh.seek(0, os.SEEK_END)
                size = fh.tell()
                fh.seek(max(0, size - 262144))
                text = fh.read().decode("utf-8", "replace")
            lines = text.splitlines()[-300:]
            body = ("\n".join(lines) + "\n") if lines else "(proxy log is empty)\n"
        except OSError:
            body = "(no direct_proxy.log yet - the phone-side proxy has not run)\n"
        self._send_text(body)

    def _ffprobe_av_probe(self, url):
        """Measure audio/video start_time delta with ffprobe (best-effort).

        Only private/loopback hosts and the known TorBox stream host are
        allowed, so this local-only endpoint cannot be used as an SSRF probe.
        """
        if not shutil.which("ffprobe"):
            return None
        try:
            parsed = urllib.parse.urlparse(url)
            # Reject option/control injection: the URL is a single argv
            # element and must be a plain absolute http(s) URL.
            if url.startswith("-") or any(ch in url for ch in "\r\n\x00"):
                return None
            host = (parsed.hostname or "").lower()
            allowed = (
                host in ("127.0.0.1", "localhost", "::1", "api.torbox.app")
                or host.startswith("192.168.")
                or host.startswith("10.")
                or host.startswith("172.16.")
                or host.startswith("172.31.")
            )
            if parsed.scheme not in ("http", "https") or not allowed:
                return None
            cmd = [
                "ffprobe", "-v", "error", "-protocol_whitelist", "file,http,https,tcp,tls",
                "-show_entries", "stream=codec_type,codec_name,start_time,duration",
                "-of", "json", url,
            ]
            out = subprocess.check_output(
                cmd, timeout=8, stderr=subprocess.DEVNULL, text=True
            )
            return json.loads(out)
        except Exception:  # noqa: BLE001 - ffprobe is strictly best-effort
            return None

    def _read_json_body(self):
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = 0
        if length <= 0 or length > 64 * 1024:
            return {}
        try:
            value = json.loads(self.rfile.read(length) or b"{}")
        except (ValueError, OSError):
            return {}
        return value if isinstance(value, dict) else {}

    def _stream_not_ready(self):
        body = b"buffering: waiting for the torrent to download this part\n"
        self.send_response(503)
        self.send_header("Retry-After", "3")
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _proxy_torrserver_stream(self, target, sid):
        """Proxy one stream request to TorrServer on loopback.

        TorrServer (127.0.0.1:8090, never LAN-facing) serves the file with
        full Range support and holds the response open until the requested
        pieces arrive, prioritising whatever the player is reading - this
        replaces the old sequential-download frontier serving entirely.
        Status/headers pass through; the body streams chunk by chunk.
        """
        ts_url = os.environ.get("FLAMETV_TORRSERVER_URL") or "http://127.0.0.1:8090"
        hostport = ts_url.split("://", 1)[-1].rstrip("/")
        ts_host, _, ts_port = hostport.partition(":")
        try:
            ts_port = int(ts_port or 8090)
        except ValueError:
            ts_port = 8090
        upstream_path = "/stream/%s?link=%s&index=%s&play" % (
            urllib.parse.quote(target["name"]),
            urllib.parse.quote(str(target["hash"])),
            target["fileId"],
        )
        headers = {}
        range_header = self.headers.get("Range", "")
        if range_header:
            headers["Range"] = range_header
        # Split-load catch-up: if the TV reported its buffer draining, also pull
        # an ahead chunk in the background so TorrServer fetches the frontier.
        try:
            import re as _re
            health = _get_stream_health(sid)
            low = health.get("bufferedMs")
            if health.get("draining") or (low is not None and low < 15_000):
                m = _re.match(r"bytes=(\d+)", range_header or "")
                if m:
                    start = int(m.group(1))
                    with _STREAM_KICK_LOCK:
                        last = _STREAM_KICK_TS.get(sid, 0.0)
                        if time.time() - last > 3:
                            _STREAM_KICK_TS[sid] = time.time()
                            threading.Thread(
                                target=_kick_stream_ahead, args=(target, start), daemon=True
                            ).start()
        except Exception:
            pass
        conn = http.client.HTTPConnection(ts_host, ts_port, timeout=120)
        try:
            conn.request(self.command, upstream_path, headers=headers)
            resp = conn.getresponse()
        except (OSError, http.client.HTTPException):
            self._stream_not_ready()
            conn.close()
            return
        self.send_response(resp.status)
        for name in ("Content-Type", "Content-Length", "Content-Range",
                     "Accept-Ranges", "Etag", "Last-Modified"):
            value = resp.getheader(name)
            if value is not None:
                self.send_header(name, value)
        self.send_header("Cache-Control", "no-store")
        if resp.getheader("Content-Length") is None:
            # Chunked/close-delimited upstream: mirror that downstream.
            self.send_header("Connection", "close")
            self.close_connection = True
        self.end_headers()
        if self.command == "HEAD":
            conn.close()
            return
        try:
            while True:
                chunk = resp.read(256 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError, OSError,
                http.client.HTTPException):
            pass
        finally:
            conn.close()
            _streams.status(sid, touch=True)

    def _serve_stream(self):
        raw = unquote(self.path.split("?", 1)[0])
        parts = raw.split("/")
        if len(parts) < 4 or parts[1] != "stream":
            self.send_error(404)
            return
        sid = parts[2]
        target = _streams.stream_target(sid, touch=True)
        if not target:
            self.send_error(404, "stream is not ready")
            return
        if (self._query_params().get("tr") or [""])[0] == "1":
            # Device cannot decode the source: transcode the TorrServer
            # cache copy in place when it exists on disk.
            cache_file = _streams.local_cache_file(sid)
            if cache_file and _streams.is_allowed_path(cache_file):
                self._serve_transcode(forced_path=cache_file)
                return
        self._proxy_torrserver_stream(target, sid)

    def _privacy_status(self):
        path = os.path.join(
            os.environ.get("FLAMETV_HOME") or "/data/data/com.termux/files/home",
            "flametv-privacy-status.json",
        )
        try:
            with open(path, encoding="utf-8") as fh:
                payload = json.load(fh)
        except (OSError, ValueError):
            payload = {
                "mode": "unknown",
                "protected": False,
                "detail": "torrent privacy guard is not running yet",
                "updated": 0,
            }
        self._send_json(payload)

    def _do_stream_get(self):
        if _streams is None:
            self._send_json(
                {"ok": False, "state": "error",
                 "detail": "streaming module (flametv_streams.py) is missing"},
                503,
            )
            return
        clean = self.path.split("?", 1)[0].rstrip("/")
        if clean == "/stream/status":
            sid = (self._query_params().get("id") or [""])[0]
            self._send_json(_streams.status(sid))
            return
        self._serve_stream()

    def _do_stream_post(self):
        clean = self.path.split("?", 1)[0].rstrip("/")
        if _streams is None:
            self._send_json(
                {"ok": False, "state": "error",
                 "detail": "streaming module (flametv_streams.py) is missing"},
                503,
            )
            return
        payload = self._read_json_body()
        if clean == "/stream/candidates":
            self._send_json(_streams.search_candidates(payload))
        elif clean == "/stream/start":
            self._send_json(_streams.start(payload))
        elif clean == "/stream/stop":
            self._send_json(_streams.stop(str(payload.get("id") or "")))
        else:
            self.send_error(404)

    # --- HTTP forward proxy -------------------------------------------
    # The TV's system HTTP proxy is configured as this server
    # (192.168.49.1:8000): its OS sends absolute-URI requests and
    # CONNECT tunnels here for ALL internet traffic. Answering those
    # here (origin-form library paths are unaffected) gives the TV
    # internet over the direct link with zero TV-side configuration.
    # Restricted to clients on the same /24 as the bind address, so
    # the proxy is never reachable from beyond the local link.
    def _proxy_allowed(self):
        client = self.client_address[0]
        bind = self.server.server_address[0]
        if bind in ("127.0.0.1", "::1", "localhost"):
            return client in ("127.0.0.1", "::1")
        return client.rsplit(".", 1)[0] == bind.rsplit(".", 1)[0]

    def _is_absolute_uri(self):
        return self.path.startswith(("http://", "https://"))

    def _proxy_http(self):
        if not self._proxy_allowed():
            self.send_error(403, "proxy restricted to the local network")
            return
        parts = urllib.parse.urlsplit(self.path)
        if parts.scheme != "http" or not parts.hostname:
            self.send_error(400, "only http absolute URIs (use CONNECT for https)")
            return
        body = None
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = 0
        if length:
            if length > 16 * 1024 * 1024:
                self.send_error(413, "proxy request too large")
                return
            body = self.rfile.read(length)
        path = parts.path or "/"
        if parts.query:
            path += "?" + parts.query
        headers = {
            k: v for k, v in self.headers.items()
            if k.lower() not in ("proxy-authorization", "proxy-connection",
                                 "connection", "host", "content-length")
        }
        host, port = parts.hostname, parts.port or 80
        # Library traffic that arrives proxied (a TV system proxy sends
        # even :8000 requests here as absolute URIs) must stay local:
        # dialling 172.29.x.x/192.168.49.1 via the default route hairpins
        # into the VPN/WAN whenever that address is not assigned to a
        # phone interface right now, so playback died with the internet.
        # This phone's own :8000 addresses are served identically by the
        # loopback instance - fetch from 127.0.0.1 instead, no WAN path.
        if port == self.server.server_address[1] and (
                host == self.server.server_address[0]
                or host.startswith("172.29.")
                or host in ("192.168.49.1", "192.168.254.211", "127.0.0.1")):
            host = "127.0.0.1"
        if host == "127.0.0.1" and port == self.server.server_address[1]:
            pass  # local hairpin: this server's own library
        elif not self._proxy_target_allowed(host, port):
            self.send_error(403, "proxy target must be a public host")
            return
        try:
            conn = http.client.HTTPConnection(host, port, timeout=30)
            conn.request(self.command, path, body=body, headers=headers)
            resp = conn.getresponse()
        except OSError as e:
            self.send_error(502, f"proxy upstream failed: {e}")
            return
        self.send_response(resp.status, _safe_header_value(resp.reason or ""))
        resp_len = resp.getheader("Content-Length")
        for k, v in resp.getheaders():
            if k.lower() in ("transfer-encoding", "connection",
                             "keep-alive", "content-length",
                             "server", "date"):  # send_response adds ours
                continue
            # CR/LF are stripped: an upstream header must never be able to
            # split this response (HTTP response splitting).
            self.send_header(k, _safe_header_value(v))
        if resp_len is not None:
            self.send_header("Content-Length", resp_len)
        else:
            self.close_connection = True  # close-delimited body
        self.end_headers()
        if self.command != "HEAD":
            try:
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError, OSError):
                pass
        conn.close()

    def do_CONNECT(self):
        self.close_connection = True  # a tunnel never returns to HTTP
        if not self._proxy_allowed():
            self.send_error(403, "proxy restricted to the local network")
            return
        host, _, port_s = self.path.rpartition(":")
        try:
            port = int(port_s or 443)
        except ValueError:
            self.send_error(400, "bad CONNECT authority")
            return
        host = host.strip("[]")
        if not self._proxy_target_allowed(host, port):
            self.send_error(403, "proxy target must be a public host")
            return
        try:
            remote = socket.create_connection((host, port), timeout=15)
        except OSError as e:
            self.send_error(502, f"proxy upstream failed: {e}")
            return
        self.send_response(200, "Connection Established")
        self.end_headers()
        self.wfile.flush()
        client = self.connection
        client.settimeout(None)
        remote.settimeout(None)
        try:
            while True:
                ready, _, _ = select.select([client, remote], [], [], 600)
                if not ready:
                    break  # idle 10 min: drop the tunnel
                for sock in ready:
                    data = sock.recv(65536)
                    if not data:
                        raise ConnectionAbortedError
                    (remote if sock is client else client).sendall(data)
        except (OSError, ValueError):
            pass
        finally:
            try:
                remote.close()
            except OSError:
                pass

    def do_POST(self):
        try:
            self._do_post_body()
        except Exception as error:  # noqa: BLE001
            try:
                self._send_json({"ok": False, "error": str(error)}, 500)
            except Exception:  # noqa: BLE001
                pass

    def _do_post_body(self):
        if self._is_absolute_uri():
            self._proxy_http()
            return
        clean = self.path.split("?", 1)[0].rstrip("/")
        if clean == "/api/stream/health":
            # TV -> server buffer telemetry (LAN-only, no sensitive data).
            try:
                body = self._read_json_body() or {}
            except Exception:
                body = {}
            sid = str(body.get("sid") or "")
            if not sid:
                from urllib.parse import urlparse as _up, parse_qs as _pq
                q = _pq(_up(self.path).query)
                sid = str((q.get("sid") or [""])[0])
            if sid:
                _record_stream_health(sid, {
                    k: body.get(k) for k in
                    ("bufferedMs", "positionMs", "durationMs", "level", "draining")
                })
            self._send_json({"ok": True})
            return
        if clean == "/proxy-log/clear":
            if self._require_auth():
                self._proxy_log(True)
            return
        if clean == "/api/auth/token":
            # Local-only: phone pushes its generated token so the host
            # picks it up without manual env-var editing.
            if not self._is_local_client():
                self._send_json({"ok": False, "detail": "local only"}, 403)
                return
            try:
                body = self._read_json_body()
                token = str(body.get("token") or "").strip()
                if not token:
                    self._send_json({"ok": False, "detail": "missing token"}, 400)
                    return
                path = os.path.expanduser("~/.flametv_auth_token")
                with open(path, "w") as f:
                    f.write(token)
                os.environ["FLAMETV_AUTH_TOKEN"] = token
                self._send_json({"ok": True})
            except Exception as error:  # noqa: BLE001
                self._send_json({"ok": False, "detail": str(error)}, 500)
            return
        if clean == "/api/remote/send":
            # Phone app pushes a remote-control command; TV polls /api/remote/poll.
            # Local-only / token-gated; strict command allowlist.
            if not self._authorized():
                self._send_json({"ok": False, "detail": "unauthorized"}, 401)
                return
            try:
                body = self._read_json_body()
                cmd = str(body.get("cmd") or "ctl").strip()
                op = str(body.get("op") or "").strip()
                ms = body.get("ms")
                if cmd not in ("cast", "ctl") or (cmd == "ctl" and not _remote_allow(op)):
                    self._send_json({"ok": False, "detail": "bad command"}, 400)
                    return
                _remote_push(cmd, op=op, ms=ms)
                self._send_json({"ok": True, "seq": _remote_seq})
            except Exception as error:  # noqa: BLE001
                self._send_json({"ok": False, "detail": str(error)}, 500)
            return
        if clean == "/api/torbox/key":
            # Local-only: phone pushes its TorBox API key; TV fetches it.
            if not self._is_local_client():
                self._send_json({"ok": False, "detail": "local only"}, 403)
                return
            try:
                body = self._read_json_body()
                key = str(body.get("key") or "").strip()
                if not key:
                    self._send_json({"ok": False, "detail": "missing key"}, 400)
                    return
                path = os.path.expanduser("~/.flametv_torbox_key")
                with open(path, "w") as f:
                    f.write(key)
                self._send_json({"ok": True})
            except Exception as error:  # noqa: BLE001
                self._send_json({"ok": False, "detail": str(error)}, 500)
            return
        if clean == "/api/torbox/device/token":
            if self._require_token():
                try:
                    body = self._read_json_body()
                    dc = str(body.get("device_code") or "").strip()
                    if _torbox_torrents is None:
                        self._send_json({"ok": False, "detail": "torbox module unavailable"}, 503)
                    else:
                        token = _torbox_torrents.poll_device_token(dc)
                        if token:
                            self._send_json({"ok": True, "token": token})
                        else:
                            self._send_json({"ok": True, "pending": True})
                except Exception as error:  # noqa: BLE001
                    self._send_json({"ok": False, "detail": str(error)}, 500)
            return
        if clean == "/api/addons/toggle":
            if self._require_auth():
                try:
                    body = self._read_json_body()
                    if _stremio_addons is None:
                        self._send_json({"ok": False, "detail": "addon module unavailable"}, 503)
                    else:
                        reg = _stremio_addons.get_registry()
                        aid = str(body.get("id") or "").strip()
                        enabled = bool(body.get("enabled", True))
                        ok = reg.toggle(aid, enabled)
                        reg.save()
                        self._send_json({"ok": ok, "id": aid, "enabled": enabled})
                except Exception as error:  # noqa: BLE001
                    self._send_json({"ok": False, "detail": str(error)}, 500)
            return
        if clean == "/api/addons/reset":
            if self._require_auth():
                try:
                    body = self._read_json_body()
                    if _stremio_addons is None:
                        self._send_json({"ok": False, "detail": "addon module unavailable"}, 503)
                    else:
                        reg = _stremio_addons.get_registry()
                        aid = str(body.get("id") or "").strip() or None
                        count = reg.reset(aid)
                        reg.save()
                        self._send_json({"ok": True, "reset": count})
                except Exception as error:  # noqa: BLE001
                    self._send_json({"ok": False, "detail": str(error)}, 500)
            return
        if not clean.startswith("/stream/"):
            self.send_error(404)
            return
        if self._require_auth():
            self._do_stream_post()

    def do_GET(self):
        try:
            self._do_get_body()
        except Exception as error:  # noqa: BLE001
            try:
                self._send_json({"ok": False, "error": str(error)}, 500)
            except Exception:  # noqa: BLE001
                pass

    def _library_version(self):
        """Cheap fingerprint of all library folders so clients detect changes."""
        import os as _os
        roots = [p for p in _os.environ.get("SERVE_DIRS", "").split("\n") if p]
        if not roots:
            root = os.environ.get("FLAMETV_MEDIA_DIR", "/media/filth/MOVIES2")
            roots = [_os.environ.get("SERVE_DIR", root)]
        count = 0
        newest = 0.0
        for root in roots:
            try:
                for dirpath, _, files in _os.walk(root):
                    for fn in files:
                        try:
                            st = _os.stat(_os.path.join(dirpath, fn))
                            count += 1
                            if st.st_mtime > newest:
                                newest = st.st_mtime
                        except Exception:
                            pass
            except Exception:
                pass
        return f"{count}:{int(newest)}"

    def _do_get_body(self):
        global _streams
        if self._is_absolute_uri():
            self._proxy_http()
            return
        # Captive portal detection endpoints - Android/iOS hit these
        # when joining a network with no internet. We redirect to /install
        # so the browser opens and auto-downloads the APK.
        clean = self.path.split("?", 1)[0].rstrip("/")
        if clean == "/api/stream/health":
            from urllib.parse import urlparse as _up, parse_qs as _pq
            q = _pq(_up(self.path).query)
            sid = str((q.get("sid") or [""])[0])
            if sid:
                self._send_json({"ok": True, "health": _get_stream_health(sid)})
            else:
                with _STREAM_HEALTH_LOCK:
                    self._send_json({"ok": True, "health": dict(_STREAM_HEALTH)})
            return
        if clean in ("/generate_204", "/gen_204", "/hotspot-detect.html",
                     "/ncsi.txt", "/connecttest.txt", "/redirect"):
            self.send_response(302)
            self.send_header("Location", "/install")
            self.end_headers()
            return
        if clean == "/api/torbox/key":
            if not self._is_local_client():
                self._send_json({"ok": False, "detail": "local only"}, 403)
                return
            try:
                with open(os.path.expanduser("~/.flametv_torbox_key")) as f:
                    key = f.read().strip()
                self._send_json({"ok": True, "key": key})
            except Exception:
                self._send_json({"ok": True, "key": ""})
            return
        if clean == "/api/torbox/library":
            # Local-only TorBox cloud list fetched by the host (which always
            # has outbound internet + the valid key) so TVs/phones on the
            # direct hotspot never depend on their own DNS/internet route.
            if not self._is_local_client():
                self._send_json({"ok": False, "detail": "local only"}, 403)
                return
            try:
                import urllib.request
                with open(os.path.expanduser("~/.flametv_torbox_key")) as f:
                    key = f.read().strip()
                if not key:
                    self._send_json({"ok": True, "key": "", "data": []})
                    return
                req = urllib.request.Request(
                    "https://api.torbox.app/v1/api/torrents/mylist",
                    headers={"Authorization": "Bearer " + key,
                             "User-Agent": "FlameTV/1.7"})
                with urllib.request.urlopen(req, timeout=20) as resp:
                    payload = json.load(resp)
                # Include the key so client devices use the same valid key
                # for direct playback permalinks.
                payload["ok"] = True
                payload["key"] = key
                self._send_json(payload)
            except Exception as error:  # noqa: BLE001
                self._send_json({"ok": False, "detail": str(error)}, 502)
            return
        if clean == "/api/library/version":
            # Local-only library fingerprint for instant-change detection.
            if not self._is_local_client():
                self._send_json({"ok": False, "detail": "local only"}, 403)
                return
            self._send_json({"ok": True, "version": self._library_version()})
            return
        if clean == "/api/library/stream":
            # Server-Sent Events: push the current library version immediately
            # and re-push whenever it changes (new/removed/renamed files).
            if not self._is_local_client():
                self._send_json({"ok": False, "detail": "local only"}, 403)
                return
            import json as _json
            import time as _time
            self.close_connection = False
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "keep-alive")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()
            last = self._library_version()
            try:
                self.wfile.write(b"data: " + _json.dumps({"version": last}).encode() + b"\n\n")
                self.wfile.flush()
                while True:
                    _time.sleep(1)
                    v = self._library_version()
                    if v != last:
                        last = v
                        self.wfile.write(b"data: " + _json.dumps({"version": v}).encode() + b"\n\n")
                        self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, OSError):
                pass
            return
        if clean == "/api/ai/title":
            # Local-only AI title cleanup (Kilo Gateway via ai_assistant).
            # Returns clean title/year/media_type for a messy filename.
            if not self._is_local_client():
                self._send_json({"ok": False, "detail": "local only"}, 403)
                return
            from urllib.parse import parse_qs, urlparse
            q = parse_qs(urlparse(self.path).query)
            name = (q.get("name") or q.get("title") or [""])[0].strip()
            if not name:
                self._send_json({"ok": False, "detail": "missing name"}, 400)
                return
            result = {}
            if _ai is not None and _ai.ai_enabled():
                parsed = _ai.ai_parse_search_query(name) or {}
                # ai_parse_search_query extracts natural-language queries;
                # for filenames also ask for an optimized title string.
                rewritten = _ai.ai_rewrite_query(name)
                title = str(parsed.get("title") or rewritten or name).strip()
                result = {
                    "title": title,
                    "year": parsed.get("year"),
                    "media_type": parsed.get("media_type", ""),
                }
            self._send_json({"ok": True, **result})
            return
        if clean == "/api/ai/sync":
            # Local-only AI A/V sync estimate (ffprobe start_time + Kilo AI).
            # Positive offset_ms = delay audio relative to video.
            if not self._is_local_client():
                self._send_json({"ok": False, "detail": "local only"}, 403)
                return
            from urllib.parse import parse_qs, urlparse
            q = parse_qs(urlparse(self.path).query)
            name = (q.get("name") or q.get("title") or [""])[0].strip()
            url = (q.get("url") or [""])[0].strip()
            probe = None
            if url and _ai is not None:
                probe = self._ffprobe_av_probe(url)
            result = {"offset_ms": 0, "source": "none"}
            if _ai is not None and _ai.ai_enabled():
                result = _ai.ai_estimate_av_sync(name, url, probe) or result
            self._send_json({"ok": True, **result})
            return
        if clean in ("/healthz", "/health"):
            self._health()
            return
        if clean == "/api/torbox/device/start":
            if self._require_auth():
                try:
                    if _torbox_torrents is None:
                        self._send_json({"ok": False, "detail": "torbox module unavailable"}, 503)
                    else:
                        info = _torbox_torrents.start_device_code()
                        if info is None:
                            self._send_json({"ok": False, "detail": "failed to start device code flow"}, 500)
                        else:
                            self._send_json({"ok": True, **info})
                except Exception as error:  # noqa: BLE001
                    self._send_json({"ok": False, "detail": str(error)}, 500)
            return
        if clean == "/api/torbox/device/status":
            if self._require_auth():
                try:
                    if _torbox_torrents is None:
                        self._send_json({"ok": False, "detail": "torbox module unavailable"}, 503)
                    else:
                        key = _torbox_torrents.TORBOX_API_KEY
                        self._send_json({"ok": True, "authenticated": bool(key), "key_prefix": (key[:8] + "...") if key else ""})
                except Exception as error:  # noqa: BLE001
                    self._send_json({"ok": False, "detail": str(error)}, 500)
            return
        if clean in ("/download",):
            self._download_page(True)
            return
        if clean in ("/install", "/install.apk"):
            # APK bootstrap is LOCAL-ONLY: a device must join the hotspot
            # (or LAN) to install. Remote/internet clients get 403 - the
            # public install path is deliberately closed so tokens are
            # never handed to uncontrolled installs.
            if not self._is_local_client():
                self.send_response(403)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                body = b"Install is only available on the local network. Join the FlameServer-Direct hotspot."
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(body)
                return
            self._serve_install_apk()
            return
        if self.path.split("?", 1)[0].rstrip("/") == "/flametv-version.json":
            self._apk_version()
            return
        if self.path.split("?", 1)[0].rstrip("/") == "/privacy/status":
            if self._require_auth():
                self._privacy_status()
            return
        if self.path.split("?", 1)[0].rstrip("/") == "/proxy-log":
            if self._require_auth():
                self._proxy_log(False)
            return
        if self.path.split("?", 1)[0].rstrip("/") == "/api/resolve":
            if self._require_auth():
                _client_ip = self.client_address[0]
                qp = self._query_params()
                media_type = (qp.get("mediaType") or ["movie"])[0].lower()
                imdb_id = (qp.get("imdbId") or [""])[0].strip()
                season = (qp.get("season") or [""])[0].strip()
                episode = (qp.get("episode") or [""])[0].strip()
                # AI query tracking: initialized before the no-imdbId branch so
                # they're defined regardless of whether imdbId was provided.
                _title_for_ai = (qp.get("title") or [""])[0].strip()
                _title = _title_for_ai
                _query_raw = _title_for_ai
                _query_normalized = _title_for_ai
                _ai_used = False
                if not imdb_id:
                    if _title and _ai is not None:
                        try:
                            _query_normalized = _ai.ai_rewrite_query(_title) or _title
                            if _query_normalized != _title:
                                _ai_used = True
                        except Exception:  # noqa: BLE001
                            _query_normalized = _title
                    if _title:
                        try:
                            import urllib.request as _ur, urllib.parse as _up
                            _ctype = "series" if media_type in ("tv", "series") else "movie"
                            _c_url = f"https://v3-cinemeta.strem.io/catalog/{_ctype}/top/search={_up.quote(_query_normalized)}.json"
                            with _ur.urlopen(_c_url, timeout=10) as _cr:
                                _metas = (json.loads(_cr.read().decode("utf-8", errors="replace")).get("metas") or [])
                            if _metas:
                                imdb_id = str(_metas[0].get("imdb_id") or _metas[0].get("id") or "").strip()
                        except Exception:
                            pass
                # Archive.org public-domain torrents: searched by title alone
                # (no imdbId needed). Fail-fast: never blocks other sources.
                _arch_candidates = []
                _arch_query = (locals().get('_query_normalized') or locals().get('_title') or locals().get('title') or (qs.get('title', [''])[0] if 'qs' in locals() else '')).strip()
                if _arch_query and _arch_torrents is not None:
                    try:
                        _arch = _arch_torrents.search_archive_org_torrents(
                            title=_arch_query, max_results=8
                        )
                        _arch_candidates = [
                            {
                                "url": _c.get("torrent_url") or "",
                                "provider": "archive.org",
                                "quality": (_c.get("label") or "") + (
                                    f" [{_c.get('size')} bytes]" if _c.get("size") else ""
                                ),
                                "archive_org": True,
                            }
                            for _c in _arch
                        ]
                    except Exception:  # noqa: BLE001
                        _arch_candidates = []

                # YTS (Yify) movie torrents: searched by title alone (no imdbId
                # needed). Fail-fast: never blocks other sources.
                _yts_candidates = []
                if _arch_query and _yts_torrents is not None:
                    try:
                        _yts = _yts_torrents.search_yts_torrents(
                            title=_arch_query, max_results=8
                        )
                        for _c in _yts:
                            _link = _c.get("magnet") or ""
                            if not _link:
                                continue
                            _yts_candidates.append({
                                "url": _link,
                                "provider": "YTS",
                                "quality": (_c.get("label") or "") + (
                                    f" [{_c.get('size') // (1024*1024)} MB]"
                                    if _c.get("size") else ""
                                ),
                                "yts": True,
                            })
                    except Exception:  # noqa: BLE001
                        _yts_candidates = []
                # Merge YTS into arch candidates for the no-imdbId path.
                _arch_candidates = _arch_candidates + _yts_candidates

                # TorrentClaw: searched by title (no imdbId needed).
                # Fail-fast: never blocks other sources.
                _tc_candidates = []
                if _arch_query and _torrentclaw_torrents is not None:
                    try:
                        _tc = _torrentclaw_torrents.search_torrentclaw(
                            title=_arch_query, max_results=8
                        )
                        for _c in _tc:
                            _link = _c.get("magnet") or ""
                            if not _link:
                                continue
                            _tc_candidates.append({
                                "url": _link,
                                "provider": "TorrentClaw",
                                "quality": (_c.get("label") or "") + (
                                    f" [{_c.get('size') // (1024*1024)} MB]"
                                    if _c.get("size") else ""
                                ),
                                "torrentclaw": True,
                            })
                    except Exception:  # noqa: BLE001
                        _tc_candidates = []
                _arch_candidates = _arch_candidates + _tc_candidates

                # The Pirate Bay: search.php?q=<title>&cat=0 via apibay.org JSON.
                _tpb_candidates = []
                if _arch_query and _tpb_torrents is not None:
                    try:
                        _tpb_season = int(season) if season.isdigit() else None
                        _tpb_episode = int(episode) if episode.isdigit() else None
                        for _c in _tpb_torrents.search_thepiratebay(
                            title=_arch_query, season=_tpb_season,
                            episode=_tpb_episode, max_results=10,
                        ):
                            _tpb_candidates.append({
                                "url": _c["magnet"],
                                "provider": "ThePirateBay",
                                "quality": _c["label"],
                                "size": _c.get("size") or 0,
                                "thepiratebay": True,
                            })
                    except Exception:  # noqa: BLE001
                        _tpb_candidates = []
                _arch_candidates = _arch_candidates + _tpb_candidates

                # TorBox: upgrade magnet links to fresh direct download links
                # (file_id-selected, user_ip-pinned CDN) at play time.
                try:
                    if _streams is not None:
                        _arch_candidates[:] = [
                            _c for _c in _arch_candidates
                            if _streams._is_compatible_source(
                                _c.get("title", ""), _c.get("url", ""))
                        ]
                    _torbox_upgrade_candidates(_arch_candidates, _client_ip)
                except Exception:  # noqa: BLE001
                    pass
                # Sort: TorBox-cached direct sources first, then magnets, then others
                _arch_candidates.sort(key=lambda c: (
                    0 if c.get("torbox") else 1,
                    0 if not str(c.get("url", "")).startswith("magnet:") else 1,
                    -c.get("torbox_score", _stream_compat_bonus(c)),
                ))

                # AI re-ranking: ask Kilo Gateway to order candidates by likely
                # playback quality. Falls back to heuristic ranking if AI is
                # disabled/unreachable.
                if _ai is not None and _ai.ai_enabled() and _arch_candidates:
                    try:
                        _ranked = _ai.ai_rank_streams(_arch_candidates, _title)
                        if _ranked:
                            _arch_candidates = _ranked
                            _ai_used = True
                    except Exception:  # noqa: BLE001
                        pass

                if not imdb_id:
                    if _arch_candidates:
                        _client_host = (self.headers.get("Host") or "192.168.50.1").split(":")[0]
                        self._send_json({
                            "streamUrl": _arch_candidates[0]["url"],
                            "provider": _arch_candidates[0]["provider"],
                            "quality": _arch_candidates[0]["quality"],
                            "streams": _arch_candidates,
                            "query_raw": _query_raw,
                            "query_normalized": _query_normalized,
                            "ai_used": _ai_used,
                        })
                    else:
                        self._send_json({"error": "missing imdbId"}, 400)
                    return

                # Stremio addon fan-out: query all enabled addons in parallel,
                # deduplicate, cap, and rank. Never blocks /api/resolve on a
                # single broken addon.
                _client_host = (self.headers.get("Host") or "192.168.50.1").split(":")[0]
                try:
                    if _stremio_addons is None:
                        self._send_json({"error": "addon module unavailable"}, 503)
                    else:
                        req = {
                            "imdbId": imdb_id,
                            "mediaType": media_type,
                            "tmdbId": str(qp.get("tmdbId") or [""])[0].strip() or "",
                            "season": season,
                            "episode": episode,
                        }
                        _addon_streams = _stremio_addons.fetch_streams_cached(req)
                        # TorBox: upgrade magnet links to fresh direct links.
                        try:
                            if _streams is not None:
                                _addon_streams[:] = [
                                    _c for _c in _addon_streams
                                    if _streams._is_compatible_source(
                                        _c.get("title", ""), _c.get("url", ""))
                                ]
                            _torbox_upgrade_candidates(_addon_streams, _client_ip)
                        except Exception:  # noqa: BLE001
                            pass
                        # Sort cached/direct first, then hardware-decodable quality
                        _addon_streams.sort(key=lambda c: (
                            0 if c.get("torbox") else 1,
                            0 if not str(c.get("url", "")).startswith("magnet:") else 1,
                            -c.get("torbox_score", _stream_compat_bonus(c)),
                        ))
                        if not _addon_streams:
                            # Fallback: try YTS (Yify) movie torrents by title
                            # when no Stremio addon returned results.
                            _yts_fallback = []
                            if _yts_torrents is not None and _title:
                                try:
                                    _yts = _yts_torrents.search_yts_torrents(
                                        title=_title, max_results=8
                                    )
                                    for _c in _yts:
                                        _link = _c.get("magnet") or ""
                                        if not _link:
                                            continue
                                        _yts_fallback.append({
                                            "url": _link,
                                            "provider": "YTS",
                                            "quality": (_c.get("label") or "") + (
                                                f" [{_c.get('size') // (1024*1024)} MB]"
                                                if _c.get("size") else ""
                                            ),
                                            "yts": True,
                                        })
                                except Exception:  # noqa: BLE001
                                    _yts_fallback = []
                            # TorBox: upgrade YTS magnets to fresh direct links.
                            try:
                                if _streams is not None:
                                    _yts_fallback[:] = [
                                        _c for _c in _yts_fallback
                                        if _streams._is_compatible_source(
                                            _c.get("title", ""), _c.get("url", ""))
                                    ]
                                _torbox_upgrade_candidates(_yts_fallback, _client_ip)
                            except Exception:  # noqa: BLE001
                                pass
                            # The Pirate Bay (search.php?q=<title>&cat=0) is
                            # always included alongside any YTS fallback.
                            if _title and _tpb_torrents is not None:
                                try:
                                    _tpb_season = int(season) if season.isdigit() else None
                                    _tpb_episode = int(episode) if episode.isdigit() else None
                                    for _c in _tpb_torrents.search_thepiratebay(
                                        title=_title, season=_tpb_season,
                                        episode=_tpb_episode, max_results=10,
                                    ):
                                        _yts_fallback.append({
                                            "url": _c["magnet"],
                                            "provider": "ThePirateBay",
                                            "quality": _c["label"],
                                            "thepiratebay": True,
                                        })
                                except Exception:  # noqa: BLE001
                                    pass
                            _yts_fallback.sort(key=lambda c: (
                                0 if c.get("torbox") else 1,
                                0 if not str(c.get("url", "")).startswith("magnet:") else 1,
                                -c.get("torbox_score", _stream_compat_bonus(c)),
                            ))
                            if _yts_fallback:
                                self._send_json({
                                    "streamUrl": _yts_fallback[0]["url"],
                                    "provider": _yts_fallback[0]["provider"],
                                    "quality": _yts_fallback[0]["quality"],
                                    "streams": _yts_fallback,
                                    "query_raw": _query_raw,
                                    "query_normalized": _query_normalized,
                                    "ai_used": _ai_used,
                                })
                            else:
                                    # Fallback: try TorrentClaw by title
                                    _tc_fallback = []
                                    if _torrentclaw_torrents is not None and _title:
                                        try:
                                            _tc = _torrentclaw_torrents.search_torrentclaw(
                                                title=_title, max_results=8
                                            )
                                            for _c in _tc:
                                                _link = _c.get("magnet") or ""
                                                if not _link:
                                                    continue
                                                _tc_fallback.append({
                                                    "url": _link,
                                                    "provider": "TorrentClaw",
                                                    "quality": (_c.get("label") or "") + (
                                                        f" [{_c.get('size') // (1024*1024)} MB]"
                                                        if _c.get("size") else ""
                                                    ),
                                                    "torrentclaw": True,
                                                })
                                        except Exception:  # noqa: BLE001
                                            _tc_fallback = []
                                    if _title and _tpb_torrents is not None:
                                        try:
                                            _tpb_season = int(season) if season.isdigit() else None
                                            _tpb_episode = int(episode) if episode.isdigit() else None
                                            for _c in _tpb_torrents.search_thepiratebay(
                                                title=_title, season=_tpb_season,
                                                episode=_tpb_episode, max_results=10,
                                            ):
                                                _tc_fallback.append({
                                                    "url": _c["magnet"],
                                                    "provider": "ThePirateBay",
                                                    "quality": _c["label"],
                                                    "thepiratebay": True,
                                                })
                                        except Exception:  # noqa: BLE001
                                            pass
                                    if _tc_fallback:
                                        self._send_json({
                                            "streamUrl": _tc_fallback[0]["url"],
                                            "provider": _tc_fallback[0]["provider"],
                                            "quality": _tc_fallback[0]["quality"],
                                            "streams": _tc_fallback,
                                            "query_raw": _query_raw,
                                            "query_normalized": _query_normalized,
                                            "ai_used": _ai_used,
                                        })
                                    else:
                                        _tpb_fallback = []
                                        if _tpb_torrents is not None and _title:
                                            try:
                                                _tpb_season = int(season) if season.isdigit() else None
                                                _tpb_episode = int(episode) if episode.isdigit() else None
                                                for _c in _tpb_torrents.search_thepiratebay(
                                                    title=_title, season=_tpb_season,
                                                    episode=_tpb_episode, max_results=10,
                                                ):
                                                    _tpb_fallback.append({
                                                        "url": _c["magnet"],
                                                        "provider": "ThePirateBay",
                                                        "quality": _c["label"],
                                                        "thepiratebay": True,
                                                    })
                                            except Exception:  # noqa: BLE001
                                                _tpb_fallback = []
                                        if _tpb_fallback:
                                            self._send_json({
                                                "streamUrl": _tpb_fallback[0]["url"],
                                                "provider": _tpb_fallback[0]["provider"],
                                                "quality": _tpb_fallback[0]["quality"],
                                                "streams": _tpb_fallback,
                                                "query_raw": _query_raw,
                                                "query_normalized": _query_normalized,
                                                "ai_used": _ai_used,
                                            })
                                        else:
                                            self._send_json({"error": "no stream found"}, 404)
                        else:
                            def _rewrite_addon_host(_url):
                                try:
                                    _p = urllib.parse.urlsplit(_url)
                                except Exception:
                                    return _url
                                if _p.hostname in ("127.0.0.1", "localhost"):
                                    return urllib.parse.urlunsplit(
                                        (_p.scheme or "http",
                                         "%s:8000" % _client_host,
                                         _p.path, _p.query, _p.fragment)
                                    )
                                return _url

                            _candidates = []
                            for _s in _addon_streams:
                                _link = _s.get("magnet") or _s.get("httpUrl") or ""
                                if not _link:
                                    continue
                                _candidates.append({
                                    "url": _rewrite_addon_host(_link),
                                    "provider": _s.get("addon", "addon"),
                                    "quality": _s.get("title", ""),
                                    "addon": _s.get("addon", ""),
                                    "score": _s.get("score", 0),
                                })
                            # The Pirate Bay (search.php?q=<title>&cat=0) as an
                            # additional source alongside the Stremio addons.
                            if _title and _tpb_torrents is not None:
                                try:
                                    _tpb_season = int(season) if season.isdigit() else None
                                    _tpb_episode = int(episode) if episode.isdigit() else None
                                    for _t in _tpb_torrents.search_thepiratebay(
                                        title=_title, season=_tpb_season,
                                        episode=_tpb_episode, max_results=10,
                                    ):
                                        _candidates.append({
                                            "url": _t["magnet"],
                                            "provider": "ThePirateBay",
                                            "quality": _t["label"],
                                            "thepiratebay": True,
                                        })
                                except Exception:  # noqa: BLE001
                                    pass
                            # AI re-ranking: ask Kilo Gateway to order candidates
                            # by likely playback quality. Falls back to heuristic
                            # ranking if AI is disabled/unreachable.
                            if _ai is not None and _ai.ai_enabled():
                                try:
                                    _ranked = _ai.ai_rank_streams(_candidates, _title)
                                    if _ranked:
                                        _candidates = _ranked
                                        _ai_used = True
                                except Exception:  # noqa: BLE001
                                    pass
                            self._send_json({
                                "streamUrl": _candidates[0]["url"],
                                "provider": _candidates[0]["provider"],
                                "quality": _candidates[0]["quality"],
                                "streams": _candidates,
                                "query_raw": _query_raw,
                                "query_normalized": _query_normalized,
                                "ai_used": _ai_used,
                            })
                except Exception as error:  # noqa: BLE001
                    self._send_json({"error": str(error)}, 502)
            return
        if self.path.split("?", 1)[0].rstrip("/") == "/api/addons":
            if self._require_auth():
                try:
                    if _stremio_addons is None:
                        self._send_json({"ok": False, "addons": [], "detail": "addon module unavailable"}, 503)
                    else:
                        reg = _stremio_addons.get_registry()
                        self._send_json({
                            "ok": True,
                            "addons": [asdict(h) for h in reg.list_addons()],
                        })
                except Exception as error:  # noqa: BLE001
                    self._send_json({"ok": False, "addons": [], "detail": str(error)}, 500)
            return
        if self.path.split("?", 1)[0].rstrip("/") == "/api/ai/status":
            if self._require_auth():
                try:
                    if _ai is None:
                        self._send_json({"ok": False, "provider": "local-only", "detail": "AI module unavailable"}, 503)
                    else:
                        self._send_json({"ok": True, **_ai.ai_status()})
                except Exception as error:  # noqa: BLE001
                    self._send_json({"ok": False, "provider": "local-only", "detail": str(error)}, 500)
            return
        if clean == "/api/remote/poll":
            # TV long-polls for remote-control commands from the phone.
            # Local-only / token-gated.
            if not self._authorized():
                self._send_json({"ok": False, "detail": "unauthorized"}, 401)
                return
            from urllib.parse import parse_qs, urlparse
            q = parse_qs(urlparse(self.path).query)
            since = int((q.get("since") or ["0"])[0])
            # Long-poll up to 25s for a new command.
            deadline = time.time() + 25
            last_seq = since
            while time.time() < deadline:
                cmds, current_seq = _remote_pop(since)
                if cmds:
                    break
                time.sleep(0.5)
                cmds, current_seq = _remote_pop(since)
                if cmds:
                    break
            cmds, current_seq = _remote_pop(since)
            self._send_json({"ok": True, "since": since, "seq": current_seq, "cmds": cmds})
            return
        if self.path.split("?", 1)[0].rstrip("/") == "/api/subtitles/search":
            if self._require_auth():
                try:
                    from urllib.parse import parse_qs, urlparse
                    import urllib.request, json as _json
                    q = parse_qs(urlparse(self.path).query)
                    query = (q.get("q") or [""])[0]
                    lang = (q.get("lang") or ["en"])[0]
                    key = os.environ.get("OPENSUBTITLES_API_KEY", "").strip()
                    if not key:
                        self._send_json({"ok": False, "detail": "OPENSUBTITLES_API_KEY unset"}, 503)
                        return
                    url = "https://api.opensubtitles.com/api/v1/subtitles?query=" + urllib.parse.quote(query) + "&languages=" + urllib.parse.quote(lang)
                    req = urllib.request.Request(url, headers={"Api-Key": key, "Content-Type": "application/json", "User-Agent": "FlameTV/1.0"})
                    with urllib.request.urlopen(req, timeout=15) as r:
                        data = _json.loads(r.read().decode("utf-8", "replace"))
                    results = []
                    for item in (data.get("data") or [])[:5]:
                        attrs = item.get("attributes") or {}
                        files = attrs.get("files") or []
                        for f in files[:1]:
                            fid = f.get("file_id")
                            link = None
                            if fid is not None:
                                try:
                                    # login to get bearer token
                                    pw = os.environ.get("OPENSUBTITLES_PASSWORD", "").strip()
                                    user = os.environ.get("OPENSUBTITLES_USER", "ycbl9cqty").strip()
                                    token = None
                                    if pw:
                                        lreq = urllib.request.Request(
                                            "https://api.opensubtitles.com/api/v1/login",
                                            data=_json.dumps({"username": user, "password": pw}).encode(),
                                            headers={"Api-Key": key, "Content-Type": "application/json", "User-Agent": "FlameTV/1.0"},
                                            method="POST",
                                        )
                                        with urllib.request.urlopen(lreq, timeout=15) as lr:
                                            token = _json.loads(lr.read().decode("utf-8", "replace")).get("token")
                                    headers = {"Api-Key": key, "Content-Type": "application/json", "User-Agent": "FlameTV/1.0"}
                                    if token:
                                        headers["Authorization"] = "Bearer " + token
                                    dlreq = urllib.request.Request(
                                        "https://api.opensubtitles.com/api/v1/download",
                                        data=_json.dumps({"file_id": fid}).encode(),
                                        headers=headers,
                                        method="POST",
                                    )
                                    with urllib.request.urlopen(dlreq, timeout=15) as dr:
                                        dl = _json.loads(dr.read().decode("utf-8", "replace"))
                                    link = dl.get("link")
                                except Exception:
                                    link = None
                            results.append({
                                "language": attrs.get("language"),
                                "release": attrs.get("release"),
                                "file_name": f.get("file_name"),
                                "download_url": link,
                            })
                    self._send_json({"ok": True, "results": results})
                except Exception as error:  # noqa: BLE001
                    self._send_json({"ok": False, "detail": str(error)}, 500)
            return
        if self.path.split("?", 1)[0].rstrip("/") == "/library/torrents":
            if self._require_auth():
                if _streams is None:
                    self._send_json(
                        {"ok": False, "torrents": [],
                         "detail": "streaming module (flametv_streams.py) is missing"},
                        503,
                    )
                else:
                    try:
                        self._send_json(_streams.library_torrents())
                    except Exception as error:  # noqa: BLE001
                        self._send_json(
                            {"ok": False, "torrents": [], "detail": str(error)}, 500
                        )
            return
        if self.path.split("?", 1)[0].startswith("/stream/"):
            if self._require_auth():
                self._do_stream_get()
            return
        if self._is_hidden_path():
            self.send_error(404)
            return
        if self._require_auth():
            if (self._query_params().get("tr") or [""])[0] == "1":
                self._serve_transcode()
            else:
                super().do_GET()

    def do_HEAD(self):
        if self._is_absolute_uri():
            self._proxy_http()
            return
        if self.path.split("?", 1)[0].rstrip("/") in ("/healthz", "/health"):
            self._health()
            return
        if self.path.split("?", 1)[0].rstrip("/") in ("/download",):
            self._download_page(False)
            return
        if self.path.split("?", 1)[0].startswith("/stream/"):
            if self._require_auth():
                self._do_stream_get()
            return
        if self._is_hidden_path():
            self.send_error(404)
            return
        if self._require_auth():
            # APK: same send_head as GET so HEAD probes see the real
            # package MIME/disposition too (stdlib guesses octet-stream).
            if self._is_apk_path():
                self.send_head()
            else:
                super().do_HEAD()

    def list_directory(self, path):
        # Same relative-href listing as stdlib, but dot entries (the private
        # .requests queue) are never shown. Files are still denied by
        # _is_hidden_path even if a client guesses the name. When several
        # library roots are configured, their entries are merged here.
        roots = self._root_dirs()
        rel = self._relative_under_root(path)
        entries = {}
        dir_flags = {}
        for root in roots:
            directory = os.path.join(root, rel) if rel else root
            try:
                root_names = os.listdir(directory)
            except OSError:
                continue
            for name in root_names:
                if name.startswith("."):
                    continue
                full = os.path.join(directory, name)
                entries.setdefault(name, full)
                if os.path.isdir(full):
                    dir_flags[name] = True
        if not entries and not any(os.path.isdir(os.path.join(r, rel) if rel else r) for r in roots):
            self.send_error(404, "No permission to list directory")
            return None
        names = sorted(entries, key=str.lower)
        display = html.escape(unquote(self.path.split("?", 1)[0]))
        rows = [
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\">",
            f"<title>Directory listing for {display}</title>",
            "<style>body{background:#111;color:#eee;font-family:sans-serif}"
            "a{color:#8ab4f8}</style></head><body>",
            f"<h2>Directory listing for {display}</h2><hr><ul>",
        ]
        if display == "/":
            # First-install bootstrap: a browser on a device WITHOUT
            # FlameTV lands here after typing the server address. The
            # sync crawler treats /download as a pseudo-directory and
            # ignores its single .apk link - one harmless extra fetch.
            rows.append(
                '<li><a href="/download"><b>New device? Install '
                "FlameTV.apk here</b></a></li>")
        for name in names:
            is_dir = dir_flags.get(name, False)
            href = urllib.parse.quote(name) + ("/" if is_dir else "")
            label = html.escape(name) + ("/" if is_dir else "")
            rows.append(f'<li><a href="{href}">{label}</a></li>')
        rows.append("</ul><hr></body></html>")
        body = "\n".join(rows).encode("utf-8", "surrogateescape")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)
        return None


def load_password(args):
    if args.password_file and os.path.isfile(args.password_file):
        with open(args.password_file, encoding="utf-8") as fh:
            pw = fh.read().strip()
        if pw:
            return pw
    if args.password:
        return args.password
    return os.environ.get("FLAMETV_PASSWORD") or None


class FastThreadingHTTPServer(ThreadingHTTPServer):
    """Threaded server that never blocks on reverse DNS at bind time.

    ``http.server.HTTPServer.server_bind`` calls ``socket.getfqdn(host)`` to
    fill ``server_name``. On Termux with flaky/unreachable DNS that lookup
    can hang for a long time (or spin) AFTER the socket is bound but BEFORE
    ``server_activate()`` calls ``listen()``. The process then looks alive
    while the port silently refuses connections - which is what made the
    library server "keep stopping". Skipping the lookup makes startup
    instant and deterministic.
    """

    daemon_threads = True
    # ExoPlayer opens bursts of parallel Range connections; the stdlib
    # listen backlog of 5 drops SYNs under load. 128 costs nothing.
    request_queue_size = 128

    def server_bind(self):
        socketserver.TCPServer.server_bind(self)
        host, port = self.server_address[:2]
        self.server_name = host
        self.server_port = port


def start_health_watchdog(host, port):
    """Exit the process if the server stops accepting connections, so runsv
    (or any parent supervisor) restarts it with a fresh bind. Guards against
    a socket that dies when the Wi-Fi interface/IP changes."""
    probe_host = "127.0.0.1" if host in ("", "0.0.0.0", "::") else host

    def _run():
        failures = 0
        while True:
            time.sleep(15)
            try:
                with socket.create_connection((probe_host, port), timeout=5) as s:
                    s.sendall(b"HEAD /healthz HTTP/1.0\r\nHost: localhost\r\n\r\n")
                    first = s.recv(128).split(b"\r\n", 1)[0]
                    if b" 200 " not in first:
                        raise OSError("unhealthy status")
                failures = 0
            except OSError:
                failures += 1
                if failures >= 3:
                    sys.stderr.write(
                        "[serve_library] health check failed %d times; "
                        "exiting for supervisor restart\n" % failures
                    )
                    sys.stderr.flush()
                    os._exit(1)

    threading.Thread(target=_run, name="health-watchdog", daemon=True).start()


def start_stream_gc():
    """Delete abandoned "Play now" copies so temporary storage never grows."""
    if _streams is None:
        return

    def _run():
        while True:
            time.sleep(60)
            try:
                _streams.gc()
            except Exception:  # noqa: BLE001 - never kill the server over GC
                pass

    threading.Thread(target=_run, name="stream-gc", daemon=True).start()


def main():
    ap = argparse.ArgumentParser(description="FlameTV library server")
    ap.add_argument("--port", type=int, default=8000)
    ap.add_argument("--bind", default="127.0.0.1",
                    help="interface to bind (default 127.0.0.1 = loopback only; pass the LAN/private IP explicitly to serve LAN)")
    ap.add_argument(
        "--directory", action="append", default=None,
        help="folder to serve (repeat or comma-separate for multiple folders)")
    ap.add_argument("--user", default=os.environ.get("FLAMETV_USER", "flametv"))
    ap.add_argument("--password", default=None)
    ap.add_argument("--password-file", default=None)
    args = ap.parse_args()

    if args.bind in ("0.0.0.0", "::", "") and \
            os.environ.get("FLAMETV_ALLOW_WILDCARD_BIND") != "1":
        # CWE-1327: never listen on all interfaces by default. Pass the
        # LAN/private IP explicitly (or opt in with the env var above).
        print("FlameTV server: refusing to bind the wildcard address; "
              "pass the LAN/private IP explicitly (or set "
              "FLAMETV_ALLOW_WILDCARD_BIND=1 to override)", file=sys.stderr)
        return 1

    directories = []
    for item in (args.directory or ["."]):
        for part in str(item).split(","):
            part = part.strip()
            if not part:
                continue
            resolved = os.path.abspath(os.path.expanduser(part))
            if resolved not in directories:
                directories.append(resolved)
    if not directories:
        directories = [os.path.abspath(".")]

    password = load_password(args)
    if password:
        RangeRequestHandler.credentials = (args.user, password)

    handler = partial(
        RangeRequestHandler, directory=directories[0],
        directories=directories)
    try:
        os.environ["SERVE_DIR"] = directories[0]
        os.environ["SERVE_DIRS"] = "\n".join(directories)
        httpd = FastThreadingHTTPServer((args.bind, args.port), handler)
    except OSError as e:
        # Usually an orphaned previous instance (Termux kill) still holds
        # the bind; the maintenance bot reaps it within a minute and
        # runsv retries. One quiet line, not a traceback, in the log.
        print(f"FlameTV server: cannot bind {args.bind}:{args.port}: {e} "
              f"(orphan holding it? maintenance bot will reap)", flush=True)
        return 1
    httpd.daemon_threads = True
    auth = "Basic auth ON" if password else "NO AUTH (trusted-LAN only!)"
    print(f"FlameTV library server on http://{args.bind}:{args.port} "
          f"serving {', '.join(directories)} - {auth}", flush=True)
    start_health_watchdog(args.bind, args.port)
    start_stream_gc()
    start_transcode_reaper()
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
