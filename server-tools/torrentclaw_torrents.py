#!/usr/bin/env python3
"""TorrentClaw torrents for FlameTV.

Searches torrentclaw.com for movie/TV torrents matching a title and returns
structured candidate dicts that FlameTV's stream pipeline can play directly
via TorrServer.

API key is read from environment variable:
  TORRENTCLAW_API_KEY  - free API key from https://torrentclaw.com/register
  TORRENTCLAW_KEY      - alias for TORRENTCLAW_API_KEY

The API returns search results without magnet links unless an API key is
provided. Without a key, this module returns [] (fail-fast).

Only the Python standard library is used (urllib, json). Failures and
timeouts never raise - they return [] so callers can fail fast and continue.

Candidates are keyed by title and cached in memory with a ~10 minute TTL.
"""

import json
import os
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Optional

TORRENTCLAW_API = "https://torrentclaw.com/api/v1/search"
REQUEST_TIMEOUT = 10  # seconds per request
CACHE_TTL_SECONDS = 600  # ~10 minutes

# API key from environment (register free at https://torrentclaw.com/register)
TORRENTCLAW_API_KEY = (os.environ.get("TORRENTCLAW_API_KEY") or os.environ.get("TORRENTCLAW_KEY") or "").strip()

# In-memory cache: title -> (expiry_epoch, list of candidate dicts)
_cache: dict = {}
_cache_lock = threading.Lock()


def _fetch_json(url: str, timeout: int = REQUEST_TIMEOUT) -> Optional[dict]:
    """Fetch and JSON-decode a URL, with optional API key auth."""
    try:
        req = urllib.request.Request(
            url,
            headers={
                "User-Agent": "FlameTV/1.6 (TorrentClaw client)",
                "Accept": "application/json",
            },
        )
        if TORRENTCLAW_API_KEY:
            req.add_header("Authorization", f"Bearer {TORRENTCLAW_API_KEY}")

        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            return json.loads(body)
    except Exception:  # noqa: BLE001
        return None


def _item_to_candidates(item: dict) -> list:
    """Convert one TorrentClaw search result into a candidate dict."""
    title = str(item.get("title") or "")
    year = item.get("year")
    try:
        year = int(year) if year else None
    except (TypeError, ValueError):
        year = None

    info_hash = str(item.get("infoHash") or "")
    magnet = str(item.get("magnet") or "")
    if not magnet and info_hash:
        magnet = f"magnet:?xt=urn:btih:{info_hash}&dn={urllib.parse.quote(title)}"

    if not magnet:
        return []

    quality = str(item.get("quality") or "")
    size = item.get("size", 0)
    try:
        size = int(size) if size else 0
    except (TypeError, ValueError):
        size = 0

    seeders = item.get("seeders", 0)
    try:
        seeders = int(seeders) if seeders else 0
    except (TypeError, ValueError):
        seeders = 0

    imdb_id = str(item.get("imdbId") or "")
    content_type = str(item.get("contentType") or "movie")

    identifier = f"torrentclaw-{info_hash[:8]}" if info_hash else f"torrentclaw-{title[:20]}"

    return [{
        "identifier": identifier,
        "label": f"{title}" + (f" ({year})" if year else "") + (f" [{quality}]" if quality else ""),
        "kind": "LOCAL_TORRSERVER",
        "magnet": magnet,
        "hash": info_hash,
        "size": size,
        "source": "TorrentClaw",
        "year": year,
        "title": title,
        "imdb_id": imdb_id,
        "quality": quality,
        "seeders": seeders,
        "content_type": content_type,
    }]


def search_torrentclaw(
    title: str,
    max_results: int = 10,
    media_type: str = "movie",
) -> list:
    """Search TorrentClaw for torrents matching a title.

    Returns a list of candidate dicts. Empty list on any network/JSON error
    or missing API key - never raises.
    """
    if not title or not title.strip():
        return []

    if not TORRENTCLAW_API_KEY:
        # No API key configured - skip silently
        return []

    # Check cache first.
    now = time.time()
    cache_key = title.strip().lower()
    with _cache_lock:
        cached = _cache.get(cache_key)
    if cached and cached[0] > now:
        return list(cached[1])

    params = {
        "q": title.strip(),
        "limit": str(max_results * 2),
    }
    if media_type in ("movie", "show"):
        params["type"] = media_type

    search_url = TORRENTCLAW_API + "?" + urllib.parse.urlencode(params)

    data = _fetch_json(search_url)
    if not data:
        with _cache_lock:
            _cache[cache_key] = (now + CACHE_TTL_SECONDS, [])
        return []

    results = data.get("results") or []
    candidates = []
    seen = set()

    for item in results:
        info_hash = str(item.get("infoHash") or "")
        if info_hash and info_hash in seen:
            continue
        if info_hash:
            seen.add(info_hash)

        cands = _item_to_candidates(item)
        candidates.extend(cands)
        if len(candidates) >= max_results * 3:
            break

    candidates = candidates[:max_results]

    with _cache_lock:
        _cache[cache_key] = (now + CACHE_TTL_SECONDS, list(candidates))

    return candidates


def clear_cache() -> None:
    """Clear the in-memory cache (mainly for testing)."""
    with _cache_lock:
        _cache.clear()


# ---------------------------------------------------------------------------
# CLI entrypoint for manual testing
# ---------------------------------------------------------------------------
def _main() -> None:
    import sys

    title = sys.argv[1] if len(sys.argv) > 1 else "The Matrix"
    max_results = int(sys.argv[2]) if len(sys.argv) > 2 else 5

    if not TORRENTCLAW_API_KEY:
        print("WARNING: TORRENTCLAW_API_KEY not set")
        print("Register free at https://torrentclaw.com/register")
        return

    print(f"Searching TorrentClaw for: {title!r}")
    cands = search_torrentclaw(title, max_results=max_results)
    print(f"Found {len(cands)} candidates:")
    for c in cands:
        print(f"  - {c['label']}  [{c['size'] // (1024*1024)} MB]  seeds={c.get('seeders', 0)}")


if __name__ == "__main__":
    _main()
