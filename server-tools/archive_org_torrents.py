#!/usr/bin/env python3
"""Archive.org public-domain movie torrents for FlameTV.

Queries archive.org advancedsearch for mediatype:movies results, fetches each
item's metadata to find .torrent files, and returns structured candidate
dicts that FlameTV's stream pipeline can play directly via TorrServer.

Only the Python standard library is used (urllib, json). Failures and
timeouts never raise - they return [] so callers can fail fast and continue.

Candidates are keyed by archive.org identifier and cached in memory with a
~10 minute TTL so repeated title searches don't hammer archive.org.
"""

import json
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Optional

ADVANCED_SEARCH = "https://archive.org/advancedsearch.php"
METADATA_URL = "https://archive.org/metadata/{identifier}"
REQUEST_TIMEOUT = 8  # seconds per request
CACHE_TTL_SECONDS = 600  # ~10 minutes

# In-memory cache: identifier -> (expiry_epoch, candidate_dict or None)
_cache: dict = {}
_cache_lock = threading.Lock()


def _fetch_json(url: str, timeout: int = REQUEST_TIMEOUT) -> Optional[dict]:
    """Fetch and JSON-decode a URL, returning None on any failure."""
    try:
        req = urllib.request.Request(
            url,
            headers={"User-Agent": "FlameTV/1.6 (archive.org torrent client)"},
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            return json.loads(body)
    except Exception:  # noqa: BLE001 - fail fast, return None
        return None


def _size_for_file(files: list, name_suffix: str) -> Optional[int]:
    """Return the size (bytes) of a metadata file entry matching a suffix."""
    for f in files or []:
        name = str(f.get("name", ""))
        if name.endswith(name_suffix):
            size = f.get("size")
            try:
                return int(size)
            except (TypeError, ValueError):
                return None
    return None


def _item_to_candidate(identifier: str, meta: dict) -> Optional[dict]:
    """Convert one archive.org item's metadata into a stream candidate."""
    files = meta.get("files") or []
    # Find any .torrent file in the item's file list.
    torrent_name = None
    for f in files or []:
        name = str(f.get("name", ""))
        if name.lower().endswith(".torrent"):
            torrent_name = name
            break
    if not torrent_name:
        return None

    title = str(meta.get("title") or identifier)
    year = meta.get("year")
    try:
        year = int(year) if year else None
    except (TypeError, ValueError):
        year = None

    size = _size_for_file(files, ".torrent")
    # If no .torrent size, try the corresponding _files.xml or item size.
    if size is None:
        size = _size_for_file(files, "_files.xml")
    if size is None:
        # Fall back to the first video file's size if available.
        for f in files or []:
            name = str(f.get("name", ""))
            if any(name.lower().endswith(ext) for ext in (".mp4", ".mkv", ".avi", ".mov")):
                try:
                    size = int(f.get("size"))
                except (TypeError, ValueError):
                    pass
                break

    return {
        "identifier": identifier,
        "label": f"{title}" + (f" ({year})" if year else ""),
        "kind": "LOCAL_TORRSERVER",
        "torrent_url": f"https://archive.org/download/{identifier}/{urllib.parse.quote(torrent_name)}",
        "size": size or 0,
        "source": "archive.org",
        "year": year,
        "title": title,
    }


def search_archive_org_torrents(
    title: str,
    max_results: int = 8,
    mediatype: str = "movies",
) -> list:
    """Search archive.org for public-domain movie torrents matching a title.

    Returns a list of candidate dicts (see _item_to_candidate). Empty list on
    any network/JSON error - never raises.
    """
    if not title or not title.strip():
        return []

    query = f'mediatype:{mediatype} AND title:"{title.strip()}"'
    params = {
        "q": query,
        "fl[]": ["identifier", "title", "year"],
        "rows": str(max_results * 3),  # fetch extra to filter by torrent presence
        "sort": "downloads desc",
        "output": "json",
    }
    search_url = ADVANCED_SEARCH + "?" + urllib.parse.urlencode(params, doseq=True)

    data = _fetch_json(search_url)
    if not data:
        return []

    docs = ((data.get("response") or {}).get("docs")) or []
    results = []
    seen = set()

    for doc in docs:
        identifier = str(doc.get("identifier") or "")
        if not identifier or identifier in seen:
            continue
        seen.add(identifier)

        # Check cache first.
        now = time.time()
        with _cache_lock:
            cached = _cache.get(identifier)
        if cached and cached[0] > now:
            cand = cached[1]
        else:
            meta = _fetch_json(METADATA_URL.format(identifier=identifier))
            cand = _item_to_candidate(identifier, meta) if meta else None
            with _cache_lock:
                _cache[identifier] = (now + CACHE_TTL_SECONDS, cand)

        if cand:
            results.append(cand)
            if len(results) >= max_results:
                break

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

    title = sys.argv[1] if len(sys.argv) > 1 else "Night of the Living Dead"
    max_results = int(sys.argv[2]) if len(sys.argv) > 2 else 5

    print(f"Searching archive.org for: {title!r}")
    cands = search_archive_org_torrents(title, max_results=max_results)
    print(f"Found {len(cands)} candidate(s):")
    for c in cands:
        print(
            f"  - {c['label']} | source={c['source']} | "
            f"size={c['size']} bytes | year={c['year']} | "
            f"torrent_url={c['torrent_url']}"
        )


if __name__ == "__main__":
    _main()
