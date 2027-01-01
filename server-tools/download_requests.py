#!/usr/bin/env python3
"""FlameTV download-request worker (phone/Termux side).

The FlameTV APK on the phone writes one JSON request per line to
``<virtual folder>/.requests/queue.jsonl`` when the user taps a TMDB title in
Discover or pastes a magnet link. This worker turns those requests into real
downloads:

  1. A request that already carries a magnet/torrent URL is used directly.
  2. Otherwise the title is matched against the RSS feeds configured in
     ``~/flametv-automation.json`` (any feed the user is allowed to use).
     There is deliberately NO built-in scraper or hard-coded indexer.
  3. The chosen magnet/torrent is handed to Transmission over its loopback
     JSON-RPC (127.0.0.1:9091 by default).
  4. Transmission downloads straight into the virtual folder
     (``FLAMETV_MEDIA_DIR``, default /storage/emulated/0/FlameTV), so a
     finished video is immediately visible to FlameTV and never needs a
     second copy on the device. Set FLAMETV_MEDIA_DIR to an SD card or a
     network mount to keep internal storage free.

The TV APK never writes this queue: only the phone install can create
requests, so a TV cannot start downloads.

Config (~/flametv-automation.json, all keys optional):
  {
    "media_dir": "/storage/emulated/0/FlameTV",
    "transmission_url": "http://127.0.0.1:9091/transmission/rpc",
    "transmission_user": "",
    "transmission_pass": "",
    "rss_feeds": ["https://example.test/feed.xml"],
    "min_score": 60
  }

Environment overrides: FLAMETV_MEDIA_DIR, FLAMETV_QUEUE,
FLAMETV_AUTOMATION_CONFIG, TRANSMISSION_URL, TRANSMISSION_USER,
TRANSMISSION_PASS.

Usage:
  python3 download_requests.py                 # watch forever (default)
  python3 download_requests.py --once          # one pass (ideal for cron)
  python3 download_requests.py --add-magnet 'magnet:?xt=...' --title 'Movie'
  python3 download_requests.py --print-config

Requires (Termux): pkg install transmission
Only loopback RPC is contacted; this worker opens no network ports.
"""
import base64
import html
import ipaddress
import json
import os
import re
import signal
import sys
import time
import socket
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from datetime import datetime

# TorBox debrid (lazy-tolerant import).
try:
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    import torbox_torrents as _torbox_torrents
except Exception:  # noqa: BLE001
    _torbox_torrents = None

HOME = "/data/data/com.termux/files/home"
DEFAULT_MEDIA = os.environ.get("FLAMETV_MEDIA_DIR", "/storage/emulated/0/FlameTV")
DEFAULT_CONFIG_PATH = os.path.join(HOME, "flametv-automation.json")
PIDFILE = os.path.join(HOME, "download_requests.pid")
POLL_SECONDS = 20
# no-source (no match yet / waiting for a <=cap source / transient empty
# API result) is retried after an hour, not indefinitely blocked.
RETRY_SECONDS = 60 * 60
MAX_FEED_BYTES = 4 * 1024 * 1024
MAGNET_RE = re.compile(r"magnet:\?[^\"'<>\s]+", re.I)

# Public tracker defaults appended to magnets that carry none (or only dead
# ones). Search APIs such as apibay return bare info-hashes; without trackers
# - and with DHT/PEX disabled by the privacy guard - such torrents can never
# find peers again once the cached swarm expires. Trackers are only ever
# contacted over the VPN-bound Transmission session, so this does not expose
# the home IP.
DEFAULT_TRACKERS = ['udp://tracker.opentrackr.org:1337/announce', 'udp://open.stealth.si:80/announce', 'udp://tracker.openbittorrent.com:6969/announce', 'udp://tracker.torrent.eu.org:451/announce', 'udp://47.ip-51-68-199.eu:6969/announce', 'udp://9.rarbg.me:2780/announce', 'udp://9.rarbg.to:2710/announce', 'udp://tracker.cyberia.is:6969/announce', 'udp://tracker.dler.org:6969/announce', 'udp://tracker.internetwarriors.net:1337/announce', 'udp://tracker.leechers-paradise.org:6969/announce', 'udp://tracker.pirateparty.gr:6969/announce', 'udp://tracker.tiny-vps.com:6969/announce', 'http://p4p.arenabg.com:1337/announce', 'udp://opentracker.i2p.rocks:6969/announce', 'udp://tracker.coppersurfer.tk:6969/announce']


def with_default_trackers(link):
    """Append DEFAULT_TRACKERS to a magnet link (missing ones only)."""
    if not link or not link.lower().startswith("magnet:"):
        return link
    try:
        query = urllib.parse.urlparse(link).query
        have = {
            value for key, value in urllib.parse.parse_qsl(query)
            if key == "tr"
        }
    except Exception:  # noqa: BLE001 - fall through and append all
        have = set()
    extra = "".join(
        "&tr=" + urllib.parse.quote(url, safe="")
        for url in DEFAULT_TRACKERS
        if url not in have
    )
    return link + extra if extra else link

YEAR_RE = re.compile(r"(?<![0-9])(19\d{2}|20\d{2})(?![0-9])")
EPISODE_RE = re.compile(r"s(\d{1,2})e(\d{1,3})", re.I)

_stop = False


def _handle(signum, _frame):
    global _stop
    _stop = True


def log(msg):
    print(f"[{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}] {msg}", flush=True)


def load_json(path, default):
    try:
        with open(path, encoding="utf-8") as fh:
            value = json.load(fh)
        return value if isinstance(value, dict) else default
    except (OSError, ValueError):
        return default


def save_json_atomic(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False, indent=2, sort_keys=True)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def load_config():
    config_path = os.environ.get("FLAMETV_AUTOMATION_CONFIG", DEFAULT_CONFIG_PATH)
    cfg = {
        "media_dir": DEFAULT_MEDIA,
        "transmission_url": "http://127.0.0.1:9091/transmission/rpc",
        "transmission_user": "",
        "transmission_pass": "",
        "rss_feeds": [],
        "json_api_sources": [],
        "min_score": 60,
        # Never auto-download a torrent larger than this (4 GiB default).
        # If only oversized sources exist the request stays "no-source"
        # (waiting) and is retried later, when a smaller source may appear.
        # User-pasted magnets/torrent URLs are exempt: explicit choice.
        "max_torrent_bytes": 4 * 1024 * 1024 * 1024,
        # Titles never to auto-download (matched on the normalized title).
        "excluded_titles": [],
        "use_incomplete_dir": True,
        "incomplete_dir": None,
    }
    cfg.update(load_json(config_path, {}))
    cfg["media_dir"] = os.environ.get("FLAMETV_MEDIA_DIR") or cfg["media_dir"]
    # The queue stays where the FlameTV app writes it (shared storage
    # FlameTV/.requests) even when media_dir points at an SD card, so
    # torrent bytes live on the SD while only this tiny JSONL is internal.
    queue = (
        os.environ.get("FLAMETV_QUEUE")
        or cfg.get("queue")
        or os.path.join(cfg["media_dir"], ".requests", "queue.jsonl")
    )
    cfg["queue"] = queue
    cfg["status"] = os.path.join(os.path.dirname(queue), "status.json")
    cfg["transmission_url"] = (
        os.environ.get("TRANSMISSION_URL") or cfg["transmission_url"]
    )
    cfg["transmission_user"] = (
        os.environ.get("TRANSMISSION_USER") or cfg.get("transmission_user") or ""
    )
    cfg["transmission_pass"] = (
        os.environ.get("TRANSMISSION_PASS") or cfg.get("transmission_pass") or ""
    )
    if os.environ.get("FLAMETV_INCOMPLETE_DIR"):
        cfg["incomplete_dir"] = os.environ["FLAMETV_INCOMPLETE_DIR"]
    if cfg.get("use_incomplete_dir", True) and not cfg.get("incomplete_dir"):
        # Partial downloads go to a dot-folder so the library (and both HTTP
        # servers) never see half-written video files.
        cfg["incomplete_dir"] = os.path.join(cfg["media_dir"], ".incoming")
    feeds = cfg.get("rss_feeds") or []
    if isinstance(feeds, str):
        feeds = [feeds]
    cfg["rss_feeds"] = [f for f in feeds if isinstance(f, str) and f.strip()]
    api_sources = cfg.get("json_api_sources") or []
    if isinstance(api_sources, str):
        api_sources = [api_sources]
    cfg["json_api_sources"] = [
        f for f in api_sources if isinstance(f, str) and f.strip()
    ]
    try:
        cfg["min_score"] = int(cfg.get("min_score", 60))
    except (TypeError, ValueError):
        cfg["min_score"] = 60
    try:
        cap = int(os.environ.get("FLAMETV_MAX_TORRENT_BYTES") or cfg.get("max_torrent_bytes"))
        cfg["max_torrent_bytes"] = cap if cap > 0 else 4 * 1024 * 1024 * 1024
    except (TypeError, ValueError):
        cfg["max_torrent_bytes"] = 4 * 1024 * 1024 * 1024
    excluded = cfg.get("excluded_titles") or []
    if isinstance(excluded, str):
        excluded = [excluded]
    cfg["excluded_titles"] = [
        e for e in excluded if isinstance(e, str) and e.strip()
    ]
    return cfg, config_path


def read_queue(path):
    if not os.path.isfile(path):
        return []
    out = []
    with open(path, encoding="utf-8", errors="replace") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except ValueError:
                continue  # a partially-written append: ignore that line
            if isinstance(obj, dict) and obj.get("key") and obj.get("title"):
                out.append(obj)
    return out


def should_process(status_entry, now):
    if not status_entry:
        return True
    state = status_entry.get("state")
    if state in ("downloading", "downloaded", "duplicate"):
        return False
    attempted = status_entry.get("at", 0)
    try:
        attempted = float(attempted)
    except (TypeError, ValueError):
        attempted = 0
    return now - attempted >= RETRY_SECONDS


def update_status(cfg, key, state, detail="", extra=None):
    status = load_json(cfg["status"], {})
    entry = dict(extra or {})
    entry.update({"state": state, "detail": detail, "at": int(time.time())})
    status[key] = entry
    save_json_atomic(cfg["status"], status)


# --------------------------------------------------------------------------
# RSS / Atom parsing + title matching (no scraping, only user-supplied feeds)
# --------------------------------------------------------------------------

def _safe_feed_url(url):
    """Validate configured RSS/API URLs before DNS or network access."""
    parts = urllib.parse.urlsplit(str(url or "").strip())
    if parts.scheme not in ("http", "https") or not parts.hostname:
        raise ValueError("feed URL must use http or https")
    if parts.username or parts.password:
        raise ValueError("feed URL must not contain credentials")
    try:
        addresses = {
            entry[4][0]
            for entry in socket.getaddrinfo(parts.hostname, parts.port or None,
                                            type=socket.SOCK_STREAM)
        }
    except socket.gaierror as error:
        raise ValueError("feed hostname could not be resolved") from error
    if not addresses:
        raise ValueError("feed hostname has no addresses")

    for address in addresses:
        try:
            ip = ipaddress.ip_address(address.split("%", 1)[0])
        except ValueError as error:
            raise ValueError("feed hostname resolved to an invalid address") from error
        if ip.is_unspecified or ip.is_loopback or ip.is_link_local or ip.is_multicast:
            raise ValueError("feed URL resolves to a non-routed address")
        if parts.scheme == "http" and not ip.is_private:
            raise ValueError("plain HTTP feeds must resolve to private hosts")
    return parts.geturl()


def fetch_bytes(url):
    url = _safe_feed_url(url)
    req = urllib.request.Request(
        url, headers={"User-Agent": "FlameTV-Requests/1.0 (+LAN media library)"}
    )
    with urllib.request.urlopen(req, timeout=30) as response:
        return response.read(MAX_FEED_BYTES)


def _child_text(node, names):
    for child in node:
        tag = child.tag.rsplit("}", 1)[-1].lower()
        if tag in names and (child.text or "").strip():
            return (child.text or "").strip()
    return ""


def parse_feed(data):
    """Returns [{title, magnets, torrents}] from RSS 2.0 or Atom."""
    try:
        root = ET.fromstring(data)
    except ET.ParseError:
        return []
    entries = []
    for node in root.iter():
        tag = node.tag.rsplit("}", 1)[-1].lower()
        if tag not in ("item", "entry"):
            continue
        title = _child_text(node, ("title",))
        if not title:
            continue
        links, enclosures, texts = [], [], []
        for child in node.iter():
            ctag = child.tag.rsplit("}", 1)[-1].lower()
            if ctag == "link":
                href = (child.attrib.get("href") or "").strip()
                text = (child.text or "").strip()
                links.extend([x for x in (href, text) if x])
                if text:
                    texts.append(text)
            elif ctag == "enclosure":
                url = (child.attrib.get("url") or "").strip()
                if url:
                    enclosures.append(html.unescape(url))
            elif ctag in ("description", "summary", "content", "encoded"):
                if child.text:
                    texts.append(child.text)
        magnets, torrents = [], []
        for value in links + enclosures + texts:
            clean = html.unescape(value)
            magnets.extend(MAGNET_RE.findall(clean))
            low = clean.lower()
            if low.startswith("magnet:"):
                magnets.append(clean)
            elif low.startswith(("http://", "https://")) and (
                ".torrent" in low or "type=application/x-bittorrent" in low
            ):
                torrents.append(clean)
        # de-duplicate while preserving order
        magnets = list(dict.fromkeys(magnets))
        torrents = list(dict.fromkeys(torrents))
        size_text = _child_text(node, ("size",))
        size = int(size_text) if size_text.isdigit() else None
        if magnets or torrents:
            entries.append(
                {"title": title, "magnets": magnets, "torrents": torrents, "size": size}
            )
    return entries


def normalize(text):
    return " ".join(re.sub(r"[^a-z0-9]+", " ", (text or "").lower()).split())


def score_entry(entry, request):
    """Higher is better; -1 means definitely not this title."""
    haystack = normalize(entry.get("title", ""))
    wanted = normalize(request.get("title", ""))
    if not wanted or not haystack:
        return -1
    if wanted in haystack:
        base = 100
    else:
        words = wanted.split()
        present = set(haystack.split())
        ratio = sum(1 for w in words if w in present) / max(1, len(words))
        if ratio < 0.7:
            return -1
        base = int(60 * ratio)

    # Quality + language gates (tokens exclude the wanted title itself so a
    # film literally named e.g. "Cam" is not rejected):
    # - CAM/TS rips are never acceptable: reject outright so the caller
    #   keeps waiting for a real source instead of storing a cam.
    # - English only: a release that advertises only non-English audio
    #   (ITA/FRE/...) with no ENG track is rejected; MULTI releases that
    #   include ENG are boosted. Releases with no language token pass.
    release_tokens = set(haystack.split()) - set(wanted.split())
    if release_tokens & {"camrip", "hdcam", "hdts", "telesync", "telecine"} or "cam rip" in haystack:
        return -1
    _english = {"eng", "english"}
    _non_english = {
        "ita", "italian", "fre", "french", "ger", "german", "rus", "russian",
        "spa", "spanish", "kor", "korean", "hin", "hindi", "jpn", "japanese",
        "chi", "chinese", "dut", "dutch", "por", "portuguese", "ara", "arabic",
        "tur", "turkish", "pol", "polish",
    }
    if release_tokens & _english:
        base += 15 if release_tokens & _non_english else 10
    elif release_tokens & _non_english:
        return -1

    media_type = (request.get("mediaType") or "movie").lower()
    year = request.get("year")
    if isinstance(year, int):
        if str(year) in haystack:
            base += 20
        else:
            found = YEAR_RE.search(haystack)
            if media_type == "movie" and found and abs(int(found.group(1)) - year) > 1:
                return -1

    if media_type == "tv":
        season = request.get("season")
        episode = request.get("episode")
        found = EPISODE_RE.search(haystack)
        if season is not None and episode is not None:
            if found:
                if int(found.group(1)) == int(season) and int(found.group(2)) == int(episode):
                    base += 80
                else:
                    return -1
            else:
                season_pack = re.search(rf"s{int(season):02d}(?!e\d)", haystack)
                if season_pack:
                    base += 30
                else:
                    base += 5
        elif season is not None:
            if re.search(rf"s{int(season):02d}(?!e\d)", haystack) or (
                f"season {int(season)}" in haystack
            ):
                base += 40
            else:
                base += 5

    for bonus, token in enumerate(("2160p", "1080p", "720p", "480p")):
        if token in haystack:
            base += (4 - bonus) * 2
            break
    return base


def format_bytes(size):
    if size is None:
        return "unknown size"
    return f"{size / (1024 ** 3):.2f} GiB"


MULTI_SEASON_RES = [
    re.compile(r"\bs\d{1,2}\s+s\d{1,2}\b"),
    re.compile(r"\bseasons?\s+\d{1,2}\s+(?:to\s+)?\d{1,2}\b"),
]


def _is_multi_season_pack(title):
    hay = normalize(title)
    return any(p.search(hay) for p in MULTI_SEASON_RES)


def _season_of(title):
    hay = normalize(title)
    m = re.search(r"\bseason\s+(\d{1,2})\b", hay) or re.search(
        r"(?<![a-z0-9])s(\d{1,2})(?:e\d{1,3})?\b", hay
    )
    return int(m.group(1)) if m else None


def _looks_like_show_entry(title, wanted_tokens):
    """True when the wanted title appears with a year/season marker right
    after it ("FROM 2022 S03E08...", "www site - FROM 2022 S01E04...").
    Titles that merely contain the words somewhere ("In from the Side",
    another show's episode mentioning "from") return False, so they can
    neither poison the latest-season math nor win the pick."""
    if not wanted_tokens:
        return False
    hay = normalize(title).split()
    n = len(wanted_tokens)
    for i in range(len(hay) - n + 1):
        if hay[i:i + n] == wanted_tokens:
            following = hay[i + n:i + n + 3]
            for tok in following:
                if (
                    re.fullmatch(r"(?:19|20)\d{2}", tok)
                    or tok == "season"
                    or re.fullmatch(r"s\d{1,2}(?:e\d{1,3})?", tok)
                ):
                    return True
            return False
    return False


def pick_link(entries, request, min_score, max_bytes=None):
    """Pick the best-scoring link within the size cap.

    Returns (candidate, oversized): candidate is the best tuple
    (score, is_magnet, title, link, size_bytes) whose known size is at
    most max_bytes (unknown size counts as within cap - RSS magnets
    carry no size), oversized the best over-cap match when nothing
    within cap exists, so the caller can wait instead of downloading
    something too large.
    """
    scored = []
    for entry in entries:
        value = score_entry(entry, request)
        if value < min_score:
            continue
        link = (entry.get("magnets") or entry.get("torrents") or [""])[0]
        if not link:
            continue
        size = entry.get("size")
        scored.append(
            (
                value,
                1 if entry.get("magnets") else 0,
                entry.get("title", ""),
                link,
                size if isinstance(size, int) and size > 0 else None,
            )
        )
    if not scored:
        return None, None
    scored.sort(key=lambda s: (s[0], s[1]), reverse=True)
    # Multi-season shows: never take a torrent spanning several seasons.
    # For a whole-title TV request (no specific season/episode), only the
    # latest season OF THIS SHOW present in these results is eligible.
    # "Of this show" matters: only entries that look like episodes of the
    # wanted show (title + year/season marker) count - unrelated titles
    # containing the same words, or other shows' episodes, must not set
    # the latest season or slip in through the no-season-marker gap.
    scored = [s for s in scored if not _is_multi_season_pack(s[2])]
    if (
        (request.get("mediaType") or "").lower() == "tv"
        and request.get("season") is None
        and request.get("episode") is None
    ):
        wanted_tokens = normalize(request.get("title", "")).split()
        show_like = [
            s for s in scored if _looks_like_show_entry(s[2], wanted_tokens)
        ]
        show_seasons = [_season_of(s[2]) for s in show_like]
        known = [x for x in show_seasons if x is not None]
        if known:
            latest = max(known)
            kept = [
                s
                for s, season in zip(show_like, show_seasons)
                if season == latest
            ]
            if kept:
                scored = kept
    capped = [
        s for s in scored if not max_bytes or s[4] is None or s[4] <= max_bytes
    ]
    oversized = [
        s for s in scored if max_bytes and s[4] is not None and s[4] > max_bytes
    ]
    return (capped[0] if capped else None, oversized[0] if oversized else None)


def best_link(entries, request, min_score, max_bytes=None):
    return pick_link(entries, request, min_score, max_bytes)[0]


# --------------------------------------------------------------------------
# JSON API sources (user-configured, title-targeted; e.g. a TPB search API)
# --------------------------------------------------------------------------

def api_query_for(request):
    """Search text for a title-targeted API source."""
    parts = []
    title = (request.get("title") or "").strip()
    if title:
        # Search APIs choke on punctuation (e.g. the colon in
        # "Dexter: Resurrection" returns zero hits) - send clean words.
        cleaned = " ".join(re.sub(r"[^A-Za-z0-9]+", " ", title).split())
        if cleaned:
            parts.append(cleaned)
    media_type = (request.get("mediaType") or "movie").lower()
    season, episode = request.get("season"), request.get("episode")
    if media_type == "tv" and season is not None:
        if episode is not None:
            parts.append(f"S{int(season):02d}E{int(episode):02d}")
        else:
            parts.append(f"S{int(season):02d}")
    elif isinstance(request.get("year"), int):
        parts.append(str(request["year"]))
    return " ".join(parts).strip()


def parse_api_entries(data):
    """Normalise a JSON search response to [{title, magnets, torrents}].

    Accepts the common shapes: a bare list, or an object wrapping one under
    results/items/data. Each hit may carry info_hash/hash/infoHash (turned
    into a magnet), a magnet field, or a direct torrent URL.
    """
    try:
        obj = json.loads(data)
    except (ValueError, TypeError):
        return []
    if isinstance(obj, dict):
        items = obj.get("results") or obj.get("items") or obj.get("data") or []
    elif isinstance(obj, list):
        items = obj
    else:
        return []
    entries = []
    for item in items if isinstance(items, list) else []:
        if not isinstance(item, dict):
            continue
        name = str(item.get("name") or item.get("title") or "").strip()
        if not name:
            continue
        magnets, torrents = [], []
        magnet_field = str(item.get("magnet") or "").strip()
        if magnet_field.lower().startswith("magnet:"):
            magnets.append(magnet_field)
        info_hash = str(
            item.get("info_hash") or item.get("infoHash")
            or item.get("hash") or item.get("hashString") or ""
        ).strip().lower()
        # Skip the all-zero placeholder row search APIs return for no hits.
        if info_hash and len(info_hash) >= 32 and set(info_hash) != {"0"}:
            magnets.append(f"magnet:?xt=urn:btih:{info_hash}")
        for key in ("torrent_url", "torrentUrl", "download_url"):
            value = str(item.get(key) or "").strip()
            if value.lower().startswith(("http://", "https://")):
                torrents.append(value)
        size = None
        raw_size = item.get("size")
        if isinstance(raw_size, int) and raw_size > 0:
            size = raw_size
        elif isinstance(raw_size, str) and raw_size.strip().isdigit():
            size = int(raw_size.strip())
        if magnets or torrents:
            entries.append(
                {"title": name, "magnets": magnets, "torrents": torrents, "size": size}
            )
    return entries


def fetch_api_entries(template, request):
    query = urllib.parse.quote_plus(api_query_for(request))
    if "{q}" in template:
        url = template.replace("{q}", query)
    else:
        sep = "&" if "?" in template else "?"
        url = template + sep + "q=" + query
    return parse_api_entries(fetch_bytes(url))


# --------------------------------------------------------------------------
# Transmission RPC (loopback only by default)
# --------------------------------------------------------------------------

class TransmissionError(RuntimeError):
    pass


class Transmission:
    def __init__(self, url, user="", password=""):
        self.url = url
        self.user = user
        self.password = password
        self.session = ""

    def _post(self, payload, retries=2):
        headers = {
            "Content-Type": "application/json",
            "User-Agent": "FlameTV-Requests/1.0",
        }
        if self.session:
            headers["X-Transmission-Session-Id"] = self.session
        if self.user or self.password:
            token = base64.b64encode(
                f"{self.user}:{self.password}".encode("utf-8")
            ).decode("ascii")
            headers["Authorization"] = "Basic " + token
        body = json.dumps(payload).encode("utf-8")
        request = urllib.request.Request(
            self.url, data=body, headers=headers, method="POST"
        )
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return json.loads(response.read())
        except urllib.error.HTTPError as error:
            if error.code == 409 and retries > 0:
                session = error.headers.get("X-Transmission-Session-Id")
                if session:
                    self.session = session
                    return self._post(payload, retries - 1)
            raise

    def session_get(self):
        return self._post({"method": "session-get", "arguments": {}})

    def session_set(self, arguments):
        return self._post({"method": "session-set", "arguments": arguments})

    def add(self, link, download_dir):
        if not link.lower().startswith(("magnet:", "http://", "https://")):
            raise TransmissionError("refusing unsupported link scheme")
        link = with_default_trackers(link)
        response = self._post(
            {
                "method": "torrent-add",
                "arguments": {
                    "filename": link,
                    "download-dir": download_dir,
                    "paused": False,
                },
            }
        )
        result = response.get("result")
        arguments = response.get("arguments") or {}
        if "torrent-duplicate" in arguments:
            return "duplicate", arguments.get("torrent-duplicate") or {}
        if "torrent-added" in arguments:
            return "added", arguments.get("torrent-added") or {}
        if result != "success":
            raise TransmissionError(result or "unknown Transmission error")
        return "added", {}

    def torrents(self, hashes):
        """Look up torrents by hash (used to mark finished requests Ready)."""
        if not hashes:
            return []
        response = self._post(
            {
                "method": "torrent-get",
                "arguments": {
                    "fields": ["hashString", "percentDone", "status", "name"],
                    "ids": sorted(hashes),
                },
            }
        )
        return (response.get("arguments") or {}).get("torrents") or []


# --------------------------------------------------------------------------
# Worker
# --------------------------------------------------------------------------

def resolve_request(request, cfg, feed_cache, transmission):
    wanted_norm = normalize(request.get("title", ""))
    for excluded in cfg.get("excluded_titles") or []:
        ex_norm = normalize(excluded)
        if ex_norm and (ex_norm in wanted_norm or wanted_norm in ex_norm):
            update_status(
                cfg, request["key"], "no-source",
                f"excluded by user configuration ({excluded})",
            )
            return "no-source"
    if request.get("magnet"):
        link = request["magnet"].strip()
        detail = "magnet supplied with the request"
    elif request.get("torrentUrl"):
        link = request["torrentUrl"].strip()
        detail = "torrent URL supplied with the request"
    else:
        link = ""
        detail = ""
        cap = cfg.get("max_torrent_bytes")
        capped = None
        capped_label = ""
        oversized = None
        # Title-targeted API sources first (e.g. a TPB search API the user
        # configured in json_api_sources); RSS feeds are the fallback.
        # Only matches within the size cap are downloaded: if every match
        # is oversized, the request waits (no-source, retried later) in
        # case a smaller source appears, instead of filling the device.
        for source in cfg.get("json_api_sources") or []:
            cache_key = ("api", source, api_query_for(request).lower())
            if cache_key not in feed_cache:
                try:
                    feed_cache[cache_key] = fetch_api_entries(source, request)
                    log(
                        f"api source loaded: {source} "
                        f"({len(feed_cache[cache_key])} item(s))"
                    )
                except Exception as error:  # noqa: BLE001 - one bad source must not stop the rest
                    log(f"api source failed: {source}: {error}")
                    feed_cache[cache_key] = []
            cand, over = pick_link(
                feed_cache[cache_key], request, cfg["min_score"], cap
            )
            if cand and (capped is None or cand[0] > capped[0]):
                capped, capped_label = cand, "API"
            if over and (oversized is None or over[0] > oversized[0]):
                oversized = over
        feeds = cfg.get("rss_feeds") or []
        entries = []
        if capped is None and feeds:
            for feed in feeds:
                if feed not in feed_cache:
                    try:
                        feed_cache[feed] = parse_feed(fetch_bytes(feed))
                        log(f"feed loaded: {feed} ({len(feed_cache[feed])} item(s))")
                    except Exception as error:  # noqa: BLE001 - one bad feed must not stop the rest
                        log(f"feed failed: {feed}: {error}")
                        feed_cache[feed] = []
                entries.extend(feed_cache[feed])
            if entries:
                cand, over = pick_link(entries, request, cfg["min_score"], cap)
                if cand:
                    capped, capped_label = cand, "RSS"
                if over and (oversized is None or over[0] > oversized[0]):
                    oversized = over
        if capped:
            value, _is_magnet, title, link, size = capped
            detail = f"{capped_label} match score {value}"
            if size:
                detail += f" ({format_bytes(size)})"
            detail += f": {title}"
        elif oversized:
            value, _is_magnet, title, _link, size = oversized
            update_status(
                cfg, request["key"], "no-source",
                f"waiting for a source <= {format_bytes(cap)} (best available "
                f"{format_bytes(size)}: {title}) - will retry automatically",
            )
            return "no-source"
        elif not (cfg.get("json_api_sources") or feeds):
            update_status(
                cfg, request["key"], "no-source",
                "add feeds to rss_feeds or a search API to "
                "json_api_sources in ~/flametv-automation.json, "
                "or paste a magnet in Discover",
            )
            return "no-source"
        elif feeds and not entries and not (cfg.get("json_api_sources") or []):
            update_status(cfg, request["key"], "no-source", "no usable RSS items")
            return "no-source"
        else:
            update_status(
                cfg, request["key"], "no-source",
                "no source matched the title closely enough (or within the size cap)",
            )
            return "no-source"

    # TorBox: if the magnet is cached, use the direct download link
    # instead of Transmission (faster, no torrent seeding needed).
    if _torbox_torrents is not None and _torbox_torrents.TORBOX_API_KEY and link.startswith("magnet:"):
        try:
            dl = _torbox_torrents.get_download_link(link)
            if dl:
                link = dl
                detail += " (TorBox cached)"
        except Exception:  # noqa: BLE001
            pass

    result, info = transmission.add(link, cfg["media_dir"])
    state = "duplicate" if result == "duplicate" else "downloading"
    entry = {
        "state": state,
        "detail": detail,
        "at": int(time.time()),
    }
    torrent_hash = (info or {}).get("hashString")
    if torrent_hash:
        entry["hashString"] = torrent_hash
    update_status(cfg, request["key"], state, detail, extra=entry)
    return state


def refresh_finished(cfg, transmission):
    """Mark requests Ready once Transmission reports 100% (or seeding).

    Without this the badge would stay on ``downloading`` forever even after
    the finished file appears in the virtual folder.
    """
    status = load_json(cfg["status"], {})
    tracked = {
        key: entry.get("hashString")
        for key, entry in status.items()
        if entry.get("state") in ("downloading", "duplicate") and entry.get("hashString")
    }
    if not tracked:
        return
    found = {
        torrent.get("hashString"): torrent
        for torrent in transmission.torrents(set(tracked.values()))
    }
    changed = False
    for key, torrent_hash in tracked.items():
        torrent = found.get(torrent_hash)
        if not torrent:
            continue
        try:
            percent = float(torrent.get("percentDone") or 0.0)
        except (TypeError, ValueError):
            percent = 0.0
        # 6 == TR_STATUS_SEED (complete and sharing); percentDone covers
        # clients that stop seeding immediately.
        if percent >= 1.0 or torrent.get("status") == 6:
            entry = status.get(key) or {}
            entry["state"] = "downloaded"
            entry["detail"] = "finished: " + str(torrent.get("name") or "")
            entry["at"] = int(time.time())
            status[key] = entry
            changed = True
    if changed:
        save_json_atomic(cfg["status"], status)


def configure_session(transmission, cfg):
    """Point Transmission at the virtual folder and keep partial files in a
    hidden dot-folder instead of inside the library that FlameTV serves."""
    if not cfg.get("use_incomplete_dir", True):
        return
    incomplete = cfg["incomplete_dir"]
    try:
        os.makedirs(incomplete, exist_ok=True)
        current = transmission.session_get()
        args = current.get("arguments") or {}
        want = {
            "incomplete-dir": incomplete,
            "incomplete-dir-enabled": True,
            "download-dir": cfg["media_dir"],
        }
        if any(args.get(key) != value for key, value in want.items()):
            transmission.session_set(want)
            log(
                f"transmission session: download-dir={cfg['media_dir']} "
                f"incomplete-dir={incomplete}"
            )
    except Exception as error:  # noqa: BLE001 - optional convenience
        log(f"could not configure transmission session: {error}")


def run_once(cfg):
    os.makedirs(os.path.dirname(cfg["queue"]), exist_ok=True)
    status = load_json(cfg["status"], {})
    now = time.time()
    requests = read_queue(cfg["queue"])
    pending = [r for r in requests if should_process(status.get(r["key"]), now)]
    if not pending and not requests:
        return 0
    transmission = Transmission(
        cfg["transmission_url"],
        cfg.get("transmission_user", ""),
        cfg.get("transmission_pass", ""),
    )
    try:
        configure_session(transmission, cfg)
    except Exception as error:  # noqa: BLE001 - never block new requests
        log(f"session configuration failed: {error}")
    try:
        refresh_finished(cfg, transmission)
    except Exception as error:  # noqa: BLE001 - never block new requests
        log(f"status refresh failed: {error}")
    if not pending:
        return 0
    feed_cache = {}
    handled = 0
    for request in pending:
        label = request.get("title", "?")
        if request.get("mediaType") == "tv" and request.get("season") is not None:
            label += f" S{int(request['season']):02d}"
            if request.get("episode") is not None:
                label += f"E{int(request['episode']):02d}"
        try:
            state = resolve_request(request, cfg, feed_cache, transmission)
            log(f"{state:11s} {label}")
            handled += 1
        except Exception as error:  # noqa: BLE001 - report and continue the queue
            update_status(cfg, request["key"], "error", str(error))
            log(f"ERROR       {label}: {error}")
            handled += 1
    return handled


def acquire_pidfile():
    if os.path.exists(PIDFILE):
        try:
            with open(PIDFILE, encoding="utf-8") as fh:
                old = int(fh.read().strip())
            os.kill(old, 0)
            log(f"already running (pid {old})")
            return False
        except (OSError, ValueError):
            pass
    with open(PIDFILE, "w", encoding="utf-8") as fh:
        fh.write(str(os.getpid()))
    return True


def release_pidfile():
    try:
        with open(PIDFILE, encoding="utf-8") as fh:
            if int(fh.read().strip()) == os.getpid():
                os.remove(PIDFILE)
    except (OSError, ValueError):
        pass


def add_manual_magnet(cfg, link, title):
    transmission = Transmission(
        cfg["transmission_url"],
        cfg.get("transmission_user", ""),
        cfg.get("transmission_pass", ""),
    )
    result, info = transmission.add(link, cfg["media_dir"])
    log(f"{result}: {title or 'manual download'} -> {cfg['media_dir']}")
    return 0


def main():
    cfg, config_path = load_config()
    args = sys.argv[1:]

    if "--print-config" in args:
        printable = dict(cfg)
        printable["config_path"] = config_path
        print(json.dumps(printable, indent=2))
        return 0

    if "--add-magnet" in args:
        try:
            link = args[args.index("--add-magnet") + 1]
        except IndexError:
            print("--add-magnet needs a magnet: or http(s) link", file=sys.stderr)
            return 2
        title = ""
        if "--title" in args:
            try:
                title = args[args.index("--title") + 1]
            except IndexError:
                pass
        return add_manual_magnet(cfg, link, title)

    os.makedirs(cfg["media_dir"], exist_ok=True)
    os.makedirs(os.path.dirname(cfg["queue"]), exist_ok=True)

    if "--once" in args:
        handled = run_once(cfg)
        log(f"one-shot pass done ({handled} request(s) processed)")
        return 0

    signal.signal(signal.SIGTERM, _handle)
    signal.signal(signal.SIGINT, _handle)
    if not acquire_pidfile():
        return 1
    log(
        f"download-request worker started (pid {os.getpid()}); "
        f"queue={cfg['queue']} media_dir={cfg['media_dir']}"
    )
    try:
        while not _stop:
            try:
                run_once(cfg)
            except Exception as error:  # noqa: BLE001 - keep the worker alive
                log(f"pass failed: {error}")
            for _ in range(POLL_SECONDS):
                if _stop:
                    break
                time.sleep(1)
    finally:
        release_pidfile()
    log("download-request worker stopped")
    return 0


if __name__ == "__main__":
    sys.exit(main())
