#!/usr/bin/env python3
"""YTS (Yify) movie torrents for FlameTV.

Queries the YTS API (movies-api.accel.li) for movie torrents matching a title
and returns structured candidate dicts that FlameTV's stream pipeline can play
directly via TorrServer.

Only the Python standard library is used (urllib, json). Failures and
timeouts never raise - they return [] so callers can fail fast and continue.

Candidates are keyed by YTS movie id and cached in memory with a ~10 minute
TTL so repeated title searches don't hammer the YTS API.

YTS provides magnets via torrent hashes (infoHash). Each movie may have
multiple quality variants (720p, 1080p, 2160p, 3D).
"""

import json
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Optional

YTS_API = "https://movies-api.accel.li/api/v2/list_movies.json"
REQUEST_TIMEOUT = 10  # seconds per request
CACHE_TTL_SECONDS = 600  # ~10 minutes
PROXY_URL = "http://192.168.50.1:8000"  # route through the phone's HTTP proxy (fallback)

# In-memory cache: title -> (expiry_epoch, list of candidate dicts)
_cache: dict = {}
_cache_lock = threading.Lock()


def _fetch_json(url: str, timeout: int = REQUEST_TIMEOUT) -> Optional[dict]:
    """Fetch and JSON-decode a URL, trying direct first then proxy."""
    # Try direct connection first (works on Debian host with internet)
    try:
        req = urllib.request.Request(
            url,
            headers={"User-Agent": "FlameTV/1.6 (YTS torrent client)"},
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            return json.loads(body)
    except Exception:
        pass
    # Fall back to proxy (needed on phone/Termux without direct internet)
    try:
        proxy_handler = urllib.request.ProxyHandler(
            {"http": PROXY_URL, "https": PROXY_URL}
        )
        opener = urllib.request.build_opener(proxy_handler)
        req = urllib.request.Request(
            url,
            headers={"User-Agent": "FlameTV/1.6 (YTS torrent client)"},
        )
        with opener.open(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            return json.loads(body)
    except Exception:  # noqa: BLE001 - fail fast, return None
        return None


def _item_to_candidates(movie: dict) -> list:
    """Convert one YTS movie entry into a list of stream candidates (one per torrent)."""
    title = str(movie.get("title_english") or movie.get("title") or "")
    year = movie.get("year")
    try:
        year = int(year) if year else None
    except (TypeError, ValueError):
        year = None
    imdb_code = str(movie.get("imdb_code") or "")
    yts_id = movie.get("id", 0)

    results = []
    for torrent in movie.get("torrents") or []:
        t_hash = str(torrent.get("hash") or "")
        if not t_hash:
            continue
        quality = str(torrent.get("quality") or "")
        size_str = str(torrent.get("size") or "")
        size_bytes = torrent.get("size_bytes", 0)
        try:
            size_bytes = int(size_bytes) if size_bytes else 0
        except (TypeError, ValueError):
            size_bytes = 0
        video_codec = str(torrent.get("video_codec") or "")
        seeds = torrent.get("seeds", 0)
        peers = torrent.get("peers", 0)

        magnet = f"magnet:?xt=urn:btih:{t_hash}&dn={urllib.parse.quote(title)}"

        results.append({
            "identifier": f"yts-{yts_id}-{t_hash[:8]}",
            "label": f"{title}" + (f" ({year})" if year else "") + f" [{quality}]",
            "kind": "LOCAL_TORRSERVER",
            "magnet": magnet,
            "hash": t_hash,
            "size": size_bytes,
            "source": "YTS",
            "year": year,
            "title": title,
            "imdb_code": imdb_code,
            "quality": quality,
            "video_codec": video_codec,
            "seeds": seeds,
            "peers": peers,
            "size_str": size_str,
        })

    return results


def search_yts_torrents(
    title: str,
    max_results: int = 10,
) -> list:
    """Search YTS for movie torrents matching a title.

    Returns a list of candidate dicts (see _item_to_candidates). Empty list on
    any network/JSON error - never raises.
    """
    if not title or not title.strip():
        return []

    # Check cache first.
    now = time.time()
    cache_key = title.strip().lower()
    with _cache_lock:
        cached = _cache.get(cache_key)
    if cached and cached[0] > now:
        return list(cached[1])

    params = {
        "query_term": title.strip(),
        "limit": str(max_results * 2),  # fetch extra to filter
        "sort_by": "download_count",
        "order_by": "desc",
    }
    search_url = YTS_API + "?" + urllib.parse.urlencode(params)

    data = _fetch_json(search_url)
    if not data:
        with _cache_lock:
            _cache[cache_key] = (now + CACHE_TTL_SECONDS, [])
        return []

    movies = ((data.get("data") or {}).get("movies")) or []
    results = []
    seen = set()

    for movie in movies:
        yts_id = movie.get("id", 0)
        if yts_id in seen:
            continue
        seen.add(yts_id)

        cands = _item_to_candidates(movie)
        results.extend(cands)
        if len(results) >= max_results * 3:
            break

    # Trim to max_results
    results = results[:max_results]

    with _cache_lock:
        _cache[cache_key] = (now + CACHE_TTL_SECONDS, list(results))

    return results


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

    print(f"Searching YTS for: {title!r}")
    cands = search_yts_torrents(title, max_results=max_results)
    print(f"Found {len(cands)} candidates:")
    for c in cands:
        print(f"  - {c['label']}  [{c['size'] // (1024*1024)} MB]  seeds={c.get('seeds', 0)}")


if __name__ == "__main__":
    _main()
