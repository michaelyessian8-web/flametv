#!/usr/bin/env python3
"""The Pirate Bay search source for FlameTV / Stremio-style streams.

The web UI at https://thepiratebay.org/search.php?q=<title>&cat=0 loads its
results from the public JSON endpoint https://apibay.org/q.php?q=<title>&cat=0.
This module queries that endpoint directly, converts info_hash values into
magnet links, and returns structured candidates that FlameTV's /api/resolve
pipeline can hand to TorrServer / TorBox.

Only the Python standard library is used. Network failures and timeouts never
raise - they return [] so other sources keep working.
"""

import json
import re
import threading
import time
import urllib.parse
import urllib.request
from typing import Optional

APIBAY_Q = "https://apibay.org/q.php"
REQUEST_TIMEOUT = 8  # seconds
CACHE_TTL_SECONDS = 600
TRACKERS = [
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://exodus.desync.com:6969/announce",
]

_cache: dict = {}
_cache_lock = threading.Lock()


def query_from_url(url: str) -> str:
    """Extract q= from a thepiratebay.org/search.php?q=... URL (or plain text)."""
    try:
        parsed = urllib.parse.urlsplit(url)
        if parsed.query:
            values = urllib.parse.parse_qs(parsed.query)
            for key in ("q", "query"):
                if values.get(key):
                    return values[key][0].strip()
    except Exception:  # noqa: BLE001
        pass
    return url.strip()


def _fetch(query: str) -> list:
    url = APIBAY_Q + "?" + urllib.parse.urlencode({"q": query, "cat": "0"})
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "FlameTV/1.7 (Stremio catalog source)"},
    )
    with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT) as resp:
        raw = resp.read().decode("utf-8", errors="replace").strip()
    if not raw or raw == "No results found":
        return []
    data = json.loads(raw)
    return data if isinstance(data, list) else []


def _cached(query: str) -> list:
    key = query.strip().lower()
    if not key:
        return []
    now = time.time()
    with _cache_lock:
        entry = _cache.get(key)
        if entry and entry[0] > now:
            return entry[1]
    try:
        results = _fetch(query)
    except Exception:  # noqa: BLE001 - fail fast, never block /api/resolve
        return []
    with _cache_lock:
        _cache[key] = (now + CACHE_TTL_SECONDS, results)
    return results


def _magnet(info_hash: str, name: str) -> str:
    return (
        "magnet:?xt=urn:btih:" + info_hash.lower()
        + "&dn=" + urllib.parse.quote(name)
        + "".join("&tr=" + urllib.parse.quote(t, safe="") for t in TRACKERS)
    )


def search_thepiratebay(
    title: str,
    season: Optional[int] = None,
    episode: Optional[int] = None,
    max_results: int = 10,
) -> list:
    """Return TPB magnet candidates for a title, optionally season/episode.

    Queries both the exact episode/pack term and the plain title, then
    deduplicates by info_hash and orders by seeders so live torrents win.
    """
    clean = re.sub(r"\s+", " ", str(title or "").strip())
    if not clean:
        return []

    queries = [clean]
    if season is not None:
        tag = "S%02d" % int(season)
        if episode is not None:
            tag += "E%02d" % int(episode)
        queries.insert(0, "%s %s" % (clean, tag))

    seen = set()
    rows = []
    for q in queries:
        for row in _cached(q):
            info_hash = str(row.get("info_hash") or "").strip().upper()
            name = str(row.get("name") or "").strip()
            if not re.fullmatch(r"[0-9A-F]{40}", info_hash) or not name:
                continue
            if info_hash in seen:
                continue
            seen.add(info_hash)
            try:
                seeders = int(row.get("seeders") or 0)
            except (TypeError, ValueError):
                seeders = 0
            try:
                size = int(row.get("size") or 0)
            except (TypeError, ValueError):
                size = 0
            rows.append({
                "info_hash": info_hash.lower(),
                "name": name,
                "magnet": _magnet(info_hash, name),
                "size": size,
                "seeders": seeders,
                "label": "%s [%d MB] · %d seeds" % (
                    name, size // (1024 * 1024), seeders
                ),
            })

    # Prefer well-seeded results that also match the requested season/episode.
    if season is not None:
        tag = "S%02d" % int(season)
        ep_tag = tag + ("E%02d" % int(episode) if episode is not None else "")

        def rank(r):
            n = re.sub(r"[^a-z0-9]", "", r["name"].lower())
            exact = 2 if ep_tag.lower() in n else (1 if tag.lower() in n else 0)
            return (exact, min(r["seeders"], 500))

        rows.sort(key=rank, reverse=True)
    else:
        rows.sort(key=lambda r: min(r["seeders"], 500), reverse=True)

    return rows[:max_results]
