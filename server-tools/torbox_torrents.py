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
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Optional

TORBOX_API = "https://api.torbox.app"
REQUEST_TIMEOUT = 10  # seconds per request

# API key from environment (set via repo secret / env var on the host)
TORBOX_API_KEY = (os.environ.get("TORBOX_API_KEY") or os.environ.get("TOR_BOX_KEY") or "").strip()

# In-memory cache: infoHash -> (expiry_epoch, cached_bool, torrent_id_or_None)
_cache: dict = {}
_cache_lock = threading.Lock()
CACHE_TTL_SECONDS = 300  # 5 minutes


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


def is_cached(magnet_or_hash: str) -> bool:
    """Check if a torrent is cached on TorBox.

    Returns True if cached, False otherwise. Returns False on any error.
    """
    if not TORBOX_API_KEY:
        return False

    # Extract infoHash from magnet if needed
    info_hash = magnet_or_hash
    if magnet_or_hash.startswith("magnet:"):
        import re
        m = re.search(r"btih:([a-fA-F0-9]+)", magnet_or_hash)
        if m:
            info_hash = m.group(1).lower()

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

    # Fetch torrent list and match by hash
    result = _api_request("GET", "/v1/api/torrents/mylist")
    if not result or not result.get("success"):
        return None

    torrents = result.get("data") or []
    if isinstance(torrents, dict):
        # Some responses wrap in a list under a key
        torrents = [torrents]

    for t in torrents:
        if not isinstance(t, dict):
            continue
        t_hash = str(t.get("hash", "")).lower()
        t_magnet = str(t.get("magnet", "")).lower()
        t_id = t.get("id")
        if t_hash == info_hash.lower():
            if t_id is not None:
                return int(t_id)
        if t_magnet:
            mm = re.search(r"btih:([a-fA-F0-9]+)", t_magnet)
            if mm and mm.group(1).lower() == info_hash.lower():
                if t_id is not None:
                    return int(t_id)

    return None


def get_download_link(magnet_or_hash: str) -> Optional[str]:
    """Get a direct download link for a cached torrent on TorBox.

    Returns the download URL if cached, None otherwise.

    Uses the TorBox requestdl endpoint which requires `torrent_id` (integer),
    not the infoHash. Falls back to hash if the API accepts it.
    """
    if not TORBOX_API_KEY:
        return None

    info_hash = magnet_or_hash
    if magnet_or_hash.startswith("magnet:"):
        import re
        m = re.search(r"btih:([a-fA-F0-9]+)", magnet_or_hash)
        if m:
            info_hash = m.group(1).lower()

    if not is_cached(info_hash):
        return None

    # Get the torrent_id (required by requestdl endpoint per TorBox API docs)
    torrent_id = get_cached_torrent_id(magnet_or_hash)
    if torrent_id is None:
        return None

    # Get download link using torrent_id
    result = _api_request(
        "GET",
        f"/v1/api/torrents/requestdl?token={TORBOX_API_KEY}&torrent_id={torrent_id}",
    )
    if result and result.get("success"):
        data = result.get("data") or {}
        return data.get("download_link") or data.get("url")

    return None


def clear_cache() -> None:
    """Clear the in-memory cache."""
    with _cache_lock:
        _cache.clear()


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
        print(f"Download link: {link}")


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
