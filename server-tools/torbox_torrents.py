#!/usr/bin/env python3
"""TorBox debrid integration for FlameTV.

TorBox is a debrid service (not a search engine). It takes magnet links from
other sources (Torrentio, YTS, etc.) and provides cached direct-download links
for instant playback without downloading the full torrent.

API key is read from environment variable:
  TORBOX_API_KEY  - API key from https://torbox.app/settings

TorBox API: https://api.torbox.app
- Check cache: POST /v1/api/torrents/checkcached
- Add torrent: POST /v1/api/torrents/createtorrent
- Get download link: GET /v1/api/torrents/requestdl

This module provides helper functions to check if a magnet is cached on
TorBox and get a direct download link. It does NOT search for torrents.

Only the Python standard library is used (urllib, json). Failures and
timeouts never raise - they return None so callers can fail fast.
"""

import json
import os
import re
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Optional

TORBOX_API = "https://api.torbox.app"
REQUEST_TIMEOUT = 10  # seconds
# TorBox Standard guardrail: never offer files larger than 200 GiB.
MAX_FILE_SIZE_BYTES = 200 * 1024 * 1024 * 1024
# Cap requestdl calls per /api/resolve so one title cannot burn API quota.
MAX_UPGRADES_PER_RESOLVE = 12

# API key from environment (set via repo secret / env var on the host)
TORBOX_API_KEY = (os.environ.get("TORBOX_API_KEY") or os.environ.get("TOR_BOX_KEY") or "").strip()

# In-memory cache: infoHash -> (expiry_epoch, cached_bool, torrent_id_or_None)
_cache: dict = {}
_cache_lock = threading.Lock()
CACHE_TTL_SECONDS = 300  # 5 minutes
# Short-lived caches so one /api/resolve does not repeat mylist/files calls.
_mylist_cache: dict = {"expires": 0.0, "map": {}}
_files_cache: dict = {}
_files_cache_lock = threading.Lock()


def _api_request(method: str, path: str, data: Optional[dict] = None) -> Optional[dict]:
    """Make an authenticated request to the TorBox API."""
    if not TORBOX_API_KEY:
        return None

    url = TORBOX_API + path
    try:
        if method == "GET":
            req = urllib.request.Request(
                url,
                headers={
                    "Authorization": f"Bearer {TORBOX_API_KEY}",
                    "User-Agent": "FlameTV/1.6 (TorBox client)",
                },
            )
        else:
            body = json.dumps(data).encode("utf-8") if data else b""
            req = urllib.request.Request(
                url,
                data=body,
                headers={
                    "Authorization": f"Bearer {TORBOX_API_KEY}",
                    "Content-Type": "application/json",
                    "User-Agent": "FlameTV/1.6 (TorBox client)",
                },
                method=method,
            )

        with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT) as resp:
            return json.loads(resp.read().decode("utf-8", errors="replace"))
    except Exception:  # noqa: BLE001
        return None


def extract_info_hash(magnet_or_hash: str) -> str:
    """Return the lowercase 40-char info hash from a magnet or bare hash."""
    text = str(magnet_or_hash or "").strip()
    if text.lower().startswith("magnet:"):
        import re
        m = re.search(r"btih:([a-fA-F0-9]+)", text)
        if m:
            return m.group(1).lower()
    return text.lower()


def batch_check_cached(hashes: list) -> dict:
    """Batch-verify cache status with one POST /torrents/checkcached per chunk.

    Returns {info_hash_lower: {"cached": bool, ...}}. On API failure returns
    {} so callers can fall back without falsely marking anything cached.
    """
    clean = []
    for h in (hashes or []):
        h = extract_info_hash(h)
        if len(h) == 40 and all(c in "0123456789abcdef" for c in h):
            if h not in clean:
                clean.append(h)
    if not TORBOX_API_KEY or not clean:
        return {}
    out = {}
    now = time.time()
    with _cache_lock:
        for h in clean:
            hit = _cache.get(h)
            if hit and hit[0] > now and hit[1]:
                out[h] = {"cached": True}
    remaining = [h for h in clean if h not in out]
    for i in range(0, len(remaining), 50):
        chunk = remaining[i:i + 50]
        result = _api_request("POST", "/v1/api/torrents/checkcached", {
            "hashes": chunk,
        })
        if not result or not result.get("success"):
            continue
        data = result.get("data") or {}
        if not isinstance(data, dict):
            continue
        for h in chunk:
            entry = data.get(h) or data.get(h.upper()) or {}
            cached = bool(entry.get("cached", False))
            out[h] = dict(entry) if isinstance(entry, dict) else {"cached": cached}
            with _cache_lock:
                _cache[h] = (now + CACHE_TTL_SECONDS, cached, None)
    return out


def is_cached(magnet_or_hash: str) -> bool:
    """Check if a torrent is cached on TorBox.

    Returns True if cached, False otherwise. Returns False on any error.
    """
    if not TORBOX_API_KEY:
        return False

    info_hash = extract_info_hash(magnet_or_hash)

    # Check cache
    now = time.time()
    with _cache_lock:
        cached = _cache.get(info_hash)
    if cached and cached[0] > now:
        return cached[1]

    # TorBox checkcached endpoint expects a list of hashes
    result = _api_request("POST", "/v1/api/torrents/checkcached", {
        "hashes": [info_hash],
    })

    is_cached_result = False
    if result and result.get("success"):
        data = result.get("data") or {}
        # Response format: {hash: {cached: bool, ...}}
        entry = data.get(info_hash) or data.get(info_hash.upper()) or {}
        is_cached_result = bool(entry.get("cached", False))

    with _cache_lock:
        _cache[info_hash] = (now + CACHE_TTL_SECONDS, is_cached_result, None)

    return is_cached_result


def get_cached_torrent_id(magnet_or_hash: str) -> Optional[int]:
    """Get the TorBox torrent_id for a cached hash.

    Returns the integer torrent_id if found, None otherwise.
    May require an API key.
    """
    if not TORBOX_API_KEY:
        return None

    info_hash = magnet_or_hash
    if magnet_or_hash.startswith("magnet:"):
        import re
        m = re.search(r"btih:([a-fA-F0-9]+)", magnet_or_hash)
        if m:
            info_hash = m.group(1).lower()

    # Check in-memory cache first
    now = time.time()
    with _cache_lock:
        cached = _cache.get(info_hash)
    if cached and cached[0] > now and cached[2] is not None:
        return cached[2]

    now = time.time()
    if _mylist_cache["expires"] > now:
        return _mylist_cache["map"].get(info_hash.lower())

    # Fetch torrent list once and match by hash across the batch.
    result = _api_request("GET", "/v1/api/torrents/mylist")
    if not result or not result.get("success"):
        return None

    torrents = result.get("data") or []
    if isinstance(torrents, dict):
        # Some responses wrap in a list under a key
        torrents = [torrents]

    by_hash = {}
    for t in torrents:
        if not isinstance(t, dict):
            continue
        t_id = t.get("id")
        if t_id is None:
            continue
        t_hash = str(t.get("hash", "")).lower()
        if len(t_hash) == 40:
            by_hash[t_hash] = int(t_id)
        t_magnet = str(t.get("magnet", "")).lower()
        if t_magnet:
            mm = re.search(r"btih:([a-fA-F0-9]+)", t_magnet)
            if mm:
                by_hash[mm.group(1).lower()] = int(t_id)

    _mylist_cache["expires"] = now + 120
    _mylist_cache["map"] = by_hash
    return by_hash.get(info_hash.lower())


VIDEO_EXTENSIONS = (
    ".mkv", ".mp4", ".m4v", ".mov", ".webm", ".avi", ".ts", ".mts", ".m2ts",
    ".mpg", ".mpeg", ".wmv", ".flv", ".f4v", ".3gp", ".ogv", ".vob", ".rmvb",
)


def _is_video_name(name: str) -> bool:
    low = (name or "").lower()
    return any(low.endswith(ext) for ext in VIDEO_EXTENSIONS)


def _api_request_status(method: str, path: str, data: Optional[dict] = None):
    """Like _api_request but returns (http_status, body).

    http_status is None on transport error; body is the parsed JSON or None.
    This lets callers distinguish 404 DOWNLOAD_NOT_CACHED / 429 bandwidth /
    503 link_offline from generic failures instead of collapsing to None.
    """
    if not TORBOX_API_KEY:
        return None, None
    url = TORBOX_API + path
    try:
        if method == "GET":
            req = urllib.request.Request(
                url,
                headers={
                    "Authorization": f"Bearer {TORBOX_API_KEY}",
                    "User-Agent": "FlameTV/1.6 (TorBox client)",
                },
            )
        else:
            body = json.dumps(data).encode("utf-8") if data else b""
            req = urllib.request.Request(
                url,
                data=body,
                headers={
                    "Authorization": f"Bearer {TORBOX_API_KEY}",
                    "Content-Type": "application/json",
                    "User-Agent": "FlameTV/1.6 (TorBox client)",
                },
                method=method,
            )
        with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            try:
                return resp.status, json.loads(raw)
            except Exception:  # noqa: BLE001
                return resp.status, None
    except urllib.error.HTTPError as exc:
        # Capture the error body so callers can see error.type / message.
        try:
            raw = exc.read().decode("utf-8", errors="replace")
            body = json.loads(raw)
        except Exception:  # noqa: BLE001
            body = None
        return exc.code, body
    except Exception:  # noqa: BLE001
        return None, None


def _torrent_files(torrent_id: int) -> list:
    """Best-effort fetch of a torrent's file list.

    TorBox torrent detail can expose files under different keys depending on
    API version. Returns a list of dicts with at least id/name/size, or [].
    """
    now = time.time()
    with _files_cache_lock:
        hit = _files_cache.get(torrent_id)
    if hit and hit[0] > now:
        return hit[1]
    for path in (
        f"/v1/api/torrents/{torrent_id}",
        f"/v1/api/torrents/{torrent_id}/files",
    ):
        status, body = _api_request_status("GET", path)
        if not body:
            continue
        data = body.get("data") if isinstance(body.get("data"), dict) else body
        files = None
        if isinstance(data, dict):
            files = data.get("files") or data.get("file_list") or data.get("fileList")
        if files is None and isinstance(body, dict):
            files = body.get("files")
        if isinstance(files, list) and files:
            out = []
            for f in files:
                if not isinstance(f, dict):
                    continue
                fid = f.get("id") or f.get("file_id") or f.get("fileId")
                if fid is None:
                    continue
                out.append({
                    "id": int(fid),
                    "name": str(f.get("name") or f.get("path") or ""),
                    "size": int(f.get("size") or f.get("bytes") or 0),
                })
            if out:
                with _files_cache_lock:
                    _files_cache[torrent_id] = (now + 300, out)
                return out
    return []


def _video_file_score(name: str, size: int) -> int:
    """Prefer hardware-decodable 10-35 Mbps encodes over raw remuxes.

    With no duration metadata, a 10-35 Mbps 2h movie is ~9-31 GiB (an episode
    ~3-12 GiB), so the size band is a practical proxy. HEVC/H.264/AV1 plus
    AAC/AC3/EAC3 score highest; 200 GiB+ files are excluded by the caller.
    """
    low = str(name or "").lower()
    gib = (int(size or 0) / float(1024 ** 3))
    score = 0
    if 1.5 <= gib <= 40.0:
        score += 6
    elif 40.0 < gib <= 80.0:
        score += 1
    if any(tok in low for tok in ("hevc", "x265", "h265", "h.265", "x264", "h264", "h.264", "av1")):
        score += 4
    if any(tok in low for tok in ("aac", "ac3", "eac3", "ddp", "dd5", "atmos")):
        score += 2
    if any(tok in low for tok in ("remux", "bd50", "bd25", "untouched", "dolby vision", "dv.", "truehd", "dts-hd")):
        score -= 5
    if gib > 80.0:
        score -= 4
    return score


def _best_video_file_id(files: list) -> Optional[int]:
    """Pick a playable video file under the 200 GiB Standard cap, preferring
    hardware-decodable mid-bitrate encodes over raw remuxes."""
    if not files:
        return None
    allowed = [f for f in files if int(f.get("size", 0) or 0) <= MAX_FILE_SIZE_BYTES]
    if not allowed:
        return None
    videos = [f for f in allowed if _is_video_name(f.get("name", ""))]
    pool = videos or allowed
    return max(
        pool,
        key=lambda f: (
            _video_file_score(f.get("name", ""), int(f.get("size", 0) or 0)),
            int(f.get("size", 0) or 0),
            int(f.get("id", 0) or 0),
        ),
    ).get("id")


def get_download_link_ex(magnet_or_hash: str, user_ip: Optional[str] = None) -> dict:
    """Resolve a fresh TorBox direct stream URL for a cached torrent.

    Returns a dict:
      {"ok": bool, "url": str|None, "status": str, "detail": str, "file_id": int|None}
    status is one of:
      ok | not_cached (404 DOWNLOAD_NOT_CACHED) |
      bandwidth_limit (429 DAILY/MONTHLY) | link_offline (503 LINK_OFFLINE) | error

    Selects the largest video file's id (multi-file items otherwise return a
    zip ExoPlayer cannot range-stream) and passes user_ip so TorBox picks the
    CDN region nearest the viewer instead of this host.
    """
    if not TORBOX_API_KEY:
        return {"ok": False, "url": None, "status": "error",
                "detail": "no torbox api key", "file_id": None}

    info_hash = magnet_or_hash
    if magnet_or_hash.startswith("magnet:"):
        import re
        m = re.search(r"btih:([a-fA-F0-9]+)", magnet_or_hash)
        if m:
            info_hash = m.group(1).lower()

    if not is_cached(info_hash):
        return {"ok": False, "url": None, "status": "not_cached",
                "detail": "not cached", "file_id": None}

    torrent_id = get_cached_torrent_id(magnet_or_hash)
    if torrent_id is None:
        return {"ok": False, "url": None, "status": "not_cached",
                "detail": "no torrent_id", "file_id": None}

    # Pick the video file id so multi-item releases stream the video, not a zip.
    files = _torrent_files(torrent_id)
    file_id = _best_video_file_id(files)
    chosen = next((f for f in files if f.get("id") == file_id), {}) if file_id is not None else {}
    file_size = int(chosen.get("size", 0) or 0)
    if file_size > MAX_FILE_SIZE_BYTES:
        return {"ok": False, "url": None, "status": "oversized",
                "detail": "file exceeds 200 GiB TorBox cap", "file_id": file_id,
                "file_size": file_size}

    params = {
        "token": TORBOX_API_KEY,
        "torrent_id": torrent_id,
    }
    if file_id is not None:
        params["file_id"] = file_id
    if user_ip:
        # TorBox requestdl accepts user_ip to pin the CDN to the viewer's region.
        params["user_ip"] = user_ip

    query = urllib.parse.urlencode(params)
    status, body = _api_request_status(
        "GET", f"/v1/api/torrents/requestdl?{query}"
    )

    if status == 404:
        # DOWNLOAD_NOT_CACHED: expired/cleaned up since last sync.
        return {"ok": False, "url": None, "status": "not_cached",
                "detail": "DOWNLOAD_NOT_CACHED", "file_id": file_id}
    if status == 429:
        return {"ok": False, "url": None, "status": "bandwidth_limit",
                "detail": "DAILY/MONTHLY bandwidth limit", "file_id": file_id}
    if status == 503:
        return {"ok": False, "url": None, "status": "link_offline",
                "detail": "LINK_OFFLINE", "file_id": file_id}
    if status is None:
        return {"ok": False, "url": None, "status": "error",
                "detail": "transport error", "file_id": file_id}

    if body and body.get("success"):
        data = body.get("data") or {}
        url = data.get("download_link") or data.get("url")
        if url:
            return {"ok": True, "url": url, "status": "ok",
                    "detail": "", "file_id": file_id, "file_size": file_size}
        return {"ok": False, "url": None, "status": "error",
                "detail": "no download_link in response", "file_id": file_id}

    err_type = ""
    if isinstance(body, dict):
        err = body.get("error") or {}
        if isinstance(err, dict):
            err_type = str(err.get("type") or err.get("code") or "")
    return {"ok": False, "url": None, "status": "error",
            "detail": f"HTTP {status} {err_type}".strip(), "file_id": file_id}


def get_download_link(magnet_or_hash: str, user_ip: Optional[str] = None) -> Optional[str]:
    """Backwards-compatible wrapper: returns the URL or None."""
    res = get_download_link_ex(magnet_or_hash, user_ip=user_ip)
    return res.get("url") if res.get("ok") else None


def clear_cache() -> None:
    """Clear the in-memory cache."""
    with _cache_lock:
        _cache.clear()
    with _files_cache_lock:
        _files_cache.clear()
    _mylist_cache["expires"] = 0.0
    _mylist_cache["map"] = {}


# ---------------------------------------------------------------------------
# CLI entrypoint for manual testing
# ---------------------------------------------------------------------------
def _main() -> None:
    import sys

    if not TORBOX_API_KEY:
        print("WARNING: TORBOX_API_KEY not set")
        print("Get your key from https://torbox.app/settings")
        return

    magnet = sys.argv[1] if len(sys.argv) > 1 else ""
    if not magnet:
        print("Usage: python3 torbox_torrents.py <magnet_or_hash>")
        return

    print(f"Checking TorBox cache for: {magnet[:60]}...")
    cached = is_cached(magnet)
    print(f"Cached: {cached}")
    if cached:
        link = get_download_link(magnet)
        print(f"Download link: <masked, {len(link or '')} chars>")


if __name__ == "__main__":
    _main()


# ---------------------------------------------------------------------------
# Device code flow (for TV / headless authentication)
# ---------------------------------------------------------------------------

def set_api_key(key: str) -> None:
    """Update the in-memory API key at runtime (e.g. after device-code auth)."""
    global TORBOX_API_KEY
    TORBOX_API_KEY = (key or "").strip()
    # Also update env so child processes inherit it.
    if TORBOX_API_KEY:
        os.environ["TORBOX_API_KEY"] = TORBOX_API_KEY
        os.environ["TOR_BOX_KEY"] = TORBOX_API_KEY


def start_device_code() -> Optional[dict]:
    """Start TorBox device-code authorization.

    Returns dict with:
      device_code, user_code, verification_url, expires_in, interval
    or None on failure.
    """
    url = TORBOX_API + "/v1/api/user/auth/device/start"
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "FlameTV/1.6"})
        with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT) as resp:
            data = json.loads(resp.read().decode("utf-8", errors="replace"))
        if not isinstance(data, dict):
            return None
        # TorBox wraps results in "data" key sometimes.
        payload = data.get("data") if isinstance(data.get("data"), dict) else data
        if not isinstance(payload, dict):
            return None
        return {
            "device_code": payload.get("device_code") or payload.get("deviceCode") or "",
            "user_code": payload.get("code") or payload.get("user_code") or payload.get("userCode") or "",
            "verification_url": payload.get("verification_url") or payload.get("verificationUrl") or "https://torbox.app/oauth/device",
            "verification_url_complete": payload.get("verification_url_complete") or payload.get("verificationUrlComplete") or "",
            "expires_in": payload.get("expires_in") or payload.get("expiresIn") or 900,
            "interval": payload.get("interval") or 5,
        }
    except Exception as exc:  # noqa: BLE001
        print("[torbox] start_device_code failed: %r" % (exc,), flush=True)
        return None


def poll_device_token(device_code: str) -> Optional[str]:
    """Poll TorBox for the device-code token.

    Returns the API key (access token) when ready, None if still pending,
    or raises on fatal error (caller should stop polling).
    """
    if not device_code:
        return None
    url = TORBOX_API + "/v1/api/user/auth/device/token"
    body = json.dumps({"device_code": device_code}).encode("utf-8")
    try:
        req = urllib.request.Request(
            url,
            data=body,
            headers={
                "Content-Type": "application/json",
                "User-Agent": "FlameTV/1.6",
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT) as resp:
            data = json.loads(resp.read().decode("utf-8", errors="replace"))
        payload = data.get("data") if isinstance(data.get("data"), dict) else data
        if not isinstance(payload, dict):
            return None
        # Token may be in "access_token" or "token" or "api_key".
        token = (
            payload.get("access_token")
            or payload.get("accessToken")
            or payload.get("token")
            or payload.get("api_key")
            or payload.get("apiKey")
        )
        if token:
            set_api_key(str(token))
            return str(token)
        # Still pending.
        return None
    except urllib.error.HTTPError as exc:
        # 400/428 = still pending; 403/410 = expired/denied
        if exc.code in (400, 428):
            return None
        print("[torbox] poll_device_token HTTP %d" % (exc.code,), flush=True)
        return None
    except Exception as exc:  # noqa: BLE001
        print("[torbox] poll_device_token failed: %r" % (exc,), flush=True)
        return None
