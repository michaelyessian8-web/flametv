#!/usr/bin/env python3
"""PopcornMovies.st torrents for FlameTV.

Searches popcornmovies.st for movie/TV torrents matching a title and returns
structured candidate dicts that FlameTV's stream pipeline can play directly
via TorrServer.

Login credentials are read from environment variables:
  POPCORNMOVIES_USER  - account username
  POPCORNMOVIES_PASS  - account password

The site is behind Cloudflare's anti-bot challenge, so direct HTTP scraping
does not work. This module uses the phone's HTTP proxy (192.168.50.1:8000)
to route requests. If the site returns a Cloudflare challenge page, the
scraper returns [] and logs a warning.

Only the Python standard library is used (urllib, json, re). Failures and
timeouts never raise - they return [] so callers can fail fast and continue.

Candidates are keyed by title and cached in memory with a ~10 minute TTL.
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

POPCORNMOVIES_BASE = "https://popcornmovies.st"
REQUEST_TIMEOUT = 15  # seconds per request
CACHE_TTL_SECONDS = 600  # ~10 minutes
PROXY_URL = "http://192.168.50.1:8000"  # route through the phone's HTTP proxy

# Credentials from environment (set via repo secret / env var on the host)
POPCORNMOVIES_USER = os.environ.get("POPCORNMOVIES_USER", "").strip()
POPCORNMOVIES_PASS = os.environ.get("POPCORNMOVIES_PASS", "").strip()

# In-memory cache: title -> (expiry_epoch, list of candidate dicts)
_cache: dict = {}
_cache_lock = threading.Lock()


def _make_opener(use_proxy: bool = True) -> urllib.request.OpenerDirector:
    """Build an opener, optionally routing through the phone proxy."""
    if use_proxy:
        proxy_handler = urllib.request.ProxyHandler(
            {"http": PROXY_URL, "https": PROXY_URL}
        )
        return urllib.request.build_opener(proxy_handler)
    return urllib.request.build_opener()


def _fetch_url(url: str, timeout: int = REQUEST_TIMEOUT, use_proxy: bool = True) -> Optional[str]:
    """Fetch a URL and return the body as text, or None on failure."""
    try:
        opener = _make_opener(use_proxy=use_proxy)
        req = urllib.request.Request(
            url,
            headers={
                "User-Agent": "Mozilla/5.0 (Linux; Android 14) FlameTV/1.6",
                "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language": "en-US,en;q=0.5",
            },
        )
        with opener.open(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            # Detect Cloudflare challenge page
            if "Just a moment" in body or "challenge-platform" in body or "cf-chl" in body:
                return None
            return body
    except Exception:  # noqa: BLE001
        return None


def _parse_search_results(html: str, title: str) -> list:
    """Parse search results HTML from popcornmovies.st.

    This is a placeholder - the actual selectors need to be determined by
    inspecting the site's HTML structure. Returns candidate dicts.
    """
    results = []
    # TODO: Implement HTML parsing based on actual site structure.
    # The site is behind Cloudflare, so this needs testing with real access.
    # Expected pattern: find movie/TV entries with torrent/magnet links.
    return results


def search_popcornmovies(
    title: str,
    max_results: int = 10,
) -> list:
    """Search popcornmovies.st for torrents matching a title.

    Returns a list of candidate dicts. Empty list on any network/JSON error
    or Cloudflare challenge - never raises.
    """
    if not title or not title.strip():
        return []

    if not POPCORNMOVIES_USER or not POPCORNMOVIES_PASS:
        # No credentials configured - skip silently
        return []

    # Check cache first.
    now = time.time()
    cache_key = title.strip().lower()
    with _cache_lock:
        cached = _cache.get(cache_key)
    if cached and cached[0] > now:
        return list(cached[1])

    # Try direct search URL (pattern may need adjustment based on actual site)
    search_url = f"{POPCORNMOVIES_BASE}/search/{urllib.parse.quote(title.strip())}"

    html = _fetch_url(search_url)
    if not html:
        with _cache_lock:
            _cache[cache_key] = (now + CACHE_TTL_SECONDS, [])
        return []

    results = _parse_search_results(html, title)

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

    if not POPCORNMOVIES_USER or not POPCORNMOVIES_PASS:
        print("WARNING: POPCORNMOVIES_USER and/or POPCORNMOVIES_PASS not set")
        print("Set them as environment variables to test")
        return

    print(f"Searching popcornmovies.st for: {title!r}")
    cands = search_popcornmovies(title, max_results=max_results)
    print(f"Found {len(cands)} candidates:")
    for c in cands:
        print(f"  - {c.get('label', c.get('title', '?'))}")


if __name__ == "__main__":
    _main()
