#!/usr/bin/env python3
"""FlameTV "Play now" streaming sessions (phone/Termux host side).

Goal: tap a TMDB title on the phone *or the TV* and start watching without a
permanent download and without waiting for the whole file. The host does all
the work; the TV only receives an HTTP stream, so it stores nothing.

How it works
------------
Streaming is handled by TorrServer (a local Torrent-to-HTTP engine bound to
127.0.0.1:8090 only, proxied through serve_library.py's authenticated :8000).
TorrServer prioritises the pieces the player actually reads, so playback
starts after the first pieces land instead of waiting for a sequential
frontier. (The previous Transmission-based sequential-download engine was
removed: filling a file strictly in order is far too slow to stream.)

1. ``start(request)`` resolves a magnet exactly like the download-request
   worker does (user-pasted magnet / configured API source / RSS feed), adds
   it to TorrServer inside its own temporary folder, and keeps only the
   largest/best video file wanted.
2. ``status(id)`` reports TorrServer's torrent state (metadata, peers,
   readiness). A stream is playable as soon as the file list is known:
   TorrServer's /stream endpoint holds the response open and feeds pieces
   as they arrive, prioritising whatever range the player asks for.
3. ``stream_target(id)`` tells ``serve_library.py`` where to proxy to;
   it forwards Range requests to TorrServer so seeking stays instant.
4. ``stop(id)`` drops the torrent *and deletes its temporary data*.
   ``gc()`` does the same for abandoned sessions (no reads for 30 minutes,
   or older than 6 hours), so storage never slowly fills up.

Kill switch: set ``"torrserver_enabled": false`` in
~/flametv-automation.json (or env FLAMETV_TORRSERVER=0) to disable streaming
outright. When TorrServer is unreachable the status payload says so plainly
- there is deliberately no silent fallback to the old slow path.

Library (external) streams attach by torrent hash: a magnet is built from
the hash and TorrServer streams its own temporary copy; the library file
and its Transmission torrent are never modified or deleted.

Only loopback TorrServer/Transmission RPC is used; this module opens no
ports itself. It is imported by ``serve_library.py`` (no extra daemon).
"""
import json
import os
import re
import shutil
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

import download_requests as dr
import stremio_addons
import archive_org_torrents
try:
    import yts_torrents as _yts_torrents
except Exception as _yts_err:  # noqa: BLE001
    _yts_torrents = None
try:
    import torrentclaw_torrents as _torrentclaw_torrents
except Exception as _tc_err:  # noqa: BLE001
    _torrentclaw_torrents = None

HOME = os.environ.get("FLAMETV_HOME") or "/data/data/com.termux/files/home"
if not os.path.isdir(HOME):
    HOME = os.path.expanduser("~")

ROOT = os.environ.get("FLAMETV_STREAM_DIR") or os.path.join(HOME, "flametv-streams")

TORRSERVER_URL = (
    os.environ.get("FLAMETV_TORRSERVER_URL") or "http://127.0.0.1:8090"
).rstrip("/")

IDLE_SECONDS = 30 * 60          # no byte served -> delete the temporary copy
MAX_LIFETIME = 6 * 60 * 60      # hard cap even if something keeps polling

VIDEO_EXT = (
    ".mkv", ".mp4", ".m4v", ".avi", ".mov", ".webm", ".ts", ".m2ts",
    ".mts", ".mpg", ".mpeg", ".wmv", ".flv", ".ogv", ".divx", ".rmvb",
)

_lock = threading.RLock()
_feed_cache = {}
_rate_cache = {}  # sid -> (timestamp, bytes_written)


# --------------------------------------------------------------------------
# State helpers
# --------------------------------------------------------------------------

_SID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")


def _state_path(sid):
    if not _SID_RE.match(sid or ""):
        return None
    return os.path.join(ROOT, sid + ".json")


def _load(sid):
    path = _state_path(sid)
    if path is None:
        return None
    try:
        with open(path, encoding="utf-8") as fh:
            value = json.load(fh)
        return value if isinstance(value, dict) else None
    except (OSError, ValueError):
        return None


def _save(state):
    os.makedirs(ROOT, exist_ok=True)
    path = _state_path(state["id"])
    if path is None:
        raise ValueError("invalid stream id")
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(state, fh, ensure_ascii=False, indent=2)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def _all_states():
    try:
        names = os.listdir(ROOT)
    except OSError:
        return []
    states = []
    for name in names:
        if not name.endswith(".json"):
            continue
        state = _load(name[:-5])
        if state:
            states.append(state)
    return states


def _cfg():
    cfg, _path = dr.load_config()
    return cfg


def _torrserver_enabled(cfg=None):
    if os.environ.get("FLAMETV_TORRSERVER") == "0":
        return False
    cfg = cfg or _cfg()
    return cfg.get("torrserver_enabled", True) is not False


def _transmission(cfg=None):
    cfg = cfg or _cfg()
    return dr.Transmission(
        cfg["transmission_url"],
        cfg.get("transmission_user", ""),
        cfg.get("transmission_pass", ""),
    )


def _sid():
    import base64
    return base64.urlsafe_b64encode(os.urandom(9)).decode("ascii").rstrip("=")


def _fmt(size):
    """Human bytes with sensible units (0.5 MiB, not 0.00 GiB)."""
    try:
        value = float(int(size))
    except (TypeError, ValueError):
        return "unknown size"
    for unit in ("B", "KiB", "MiB", "GiB"):
        if value < 1024:
            return ("%d %s" % (value, unit)) if unit == "B" else (
                "%.1f %s" % (value, unit)
            )
        value /= 1024
    return "%.1f TiB" % value


# --------------------------------------------------------------------------
# Storage budget: a temporary stream may never fill the phone's storage.
# Each new magnet stream is given at most:
#   free space - safety reserve - sizes promised to other live streams
# The reserve (5% of the disk, clamped to 2-10 GiB) keeps room for the OS,
# permanent downloads and other apps. Library (external) streams are
# exempt: their files already occupy space that "free" no longer counts.
# TorrServer's own cache lives inside these same per-session folders, so
# the budget bounds it too; stop()/gc() delete the folders.
# --------------------------------------------------------------------------

def _disk_space(path=None):
    """(free, total) bytes on the filesystem holding the stream folder."""
    target = path or ROOT
    while target and not os.path.exists(target):
        target = os.path.dirname(target)
    try:
        st = os.statvfs(target or "/")
    except OSError:
        return 0, 0
    return int(st.f_bavail * st.f_frsize), int(st.f_blocks * st.f_frsize)


def _reserve_bytes(total):
    if not total:
        return 2 * 1024 * 1024 * 1024
    return max(
        2 * 1024 * 1024 * 1024,
        min(10 * 1024 * 1024 * 1024, total // 20),
    )


def _other_stream_bytes(exclude_id=None):
    total = 0
    for state in _all_states():
        if state.get("id") == exclude_id or state.get("external"):
            continue
        if state.get("state") in ("stopped", "error"):
            continue
        total += int(state.get("size") or 0)
    return total


def _stream_budget(exclude_id=None):
    """(budget, free, reserve): max size for a new temporary stream."""
    free, total = _disk_space()
    reserve = _reserve_bytes(total)
    budget = free - reserve - _other_stream_bytes(exclude_id)
    return max(0, budget), free, reserve


def _space_detail(size, exclude_id=None):
    """Explanation when size exceeds the current stream budget, else ""."""
    budget, free, reserve = _stream_budget(exclude_id)
    if not size or size <= budget:
        return ""
    return (
        "Not enough free space on the phone for this stream: it needs %s, "
        "but only %s is available for streams (%s free, %s kept in "
        "reserve). Free up space, stop another stream, or choose a "
        "smaller source."
        % (_fmt(size), _fmt(budget), _fmt(free), _fmt(reserve))
    )


# --------------------------------------------------------------------------
# Source resolution (same matching rules as the download-request worker)
# --------------------------------------------------------------------------

def _find_link(request, cfg):
    """Reuse download_requests' scoring/matching. Returns (link, detail, state)."""
    wanted_norm = dr.normalize(request.get("title", ""))
    for excluded in cfg.get("excluded_titles") or []:
        ex_norm = dr.normalize(excluded)
        if ex_norm and (ex_norm in wanted_norm or wanted_norm in ex_norm):
            return "", f"excluded by user configuration ({excluded})", False
    # Supplied magnets/.torrent URLs have no known size up front, so they
    # skip the picker cap; start()/status()/gc() enforce the same budget
    # as soon as the file size is known (see _space_detail).
    if request.get("magnet"):
        return request["magnet"].strip(), "magnet supplied with the request", "found"
    if request.get("torrentUrl"):
        return request["torrentUrl"].strip(), "torrent URL supplied with the request", "found"

    # Streaming copies are temporary and deleted after playback, so do not
    # inherit the permanent auto-download size cap. Instead the ceiling is
    # dynamic: whatever the phone can spare right now (free space minus a
    # safety reserve minus other live streams). An explicit
    # "max_stream_bytes" config may still lower it further.
    budget, free, reserve = _stream_budget()
    if budget <= 0:
        return "", (
            "Not enough free space on the phone to start a stream: %s "
            "free, %s kept in reserve. Free up space or stop another "
            "stream first." % (_fmt(free), _fmt(reserve))
        ), False
    cap = budget
    cfg_cap = cfg.get("max_stream_bytes")
    if cfg_cap:
        cap = min(cap, int(cfg_cap))
    best = None
    best_label = ""
    oversized = None
    for source in cfg.get("json_api_sources") or []:
        cache_key = ("api", source, dr.api_query_for(request).lower())
        if cache_key not in _feed_cache:
            try:
                _feed_cache[cache_key] = dr.fetch_api_entries(source, request)
            except Exception:  # noqa: BLE001 - one bad source must not stop the rest
                _feed_cache[cache_key] = []
        cand, over = dr.pick_link(
            _feed_cache[cache_key], request, cfg.get("min_score", 60), cap
        )
        if cand and (best is None or cand[0] > best[0]):
            best, best_label = cand, "API"
        if over and (oversized is None or over[0] > oversized[0]):
            oversized = over
    feeds = cfg.get("rss_feeds") or []
    if best is None and feeds:
        entries = []
        for feed in feeds:
            if feed not in _feed_cache:
                try:
                    _feed_cache[feed] = dr.parse_feed(dr.fetch_bytes(feed))
                except Exception:  # noqa: BLE001
                    _feed_cache[feed] = []
            entries.extend(_feed_cache[feed])
        if entries:
            cand, over = dr.pick_link(
                entries, request, cfg.get("min_score", 60), cap
            )
            if cand:
                best, best_label = cand, "RSS"
            if over and (oversized is None or over[0] > oversized[0]):
                oversized = over
    if best:
        _score, _magnet, title, link, size = best
        detail = f"{best_label} match"
        if size:
            detail += f" ({_fmt(size)})"
        detail += f": {title}"
        return link, detail, "found"
    if oversized:
        _score, _magnet, title, _link, size = oversized
        return "", (
            f"best source is {_fmt(size)}, above the {_fmt(cap)} currently "
            f"available for a stream (phone free space minus reserve) - "
            f"waiting for a smaller source fits better"
        ), False
    if not (cfg.get("json_api_sources") or feeds):
        return "", (
            "no torrent source configured; add rss_feeds or json_api_sources "
            "in ~/flametv-automation.json, or paste a magnet"
        ), False
    return "", (
        "no non-CAM English source matched this title closely enough (yet) "
        "- waiting for a proper release"
    ), False


def _release_meta(title):
    """(resolution, codec, release_type, language, audio) parsed from a name."""
    hay = dr.normalize(title)
    tokens = set(hay.split())
    if "2160p" in tokens or "4k" in tokens:
        resolution = "2160p"
    elif "1080p" in tokens:
        resolution = "1080p"
    elif "720p" in tokens:
        resolution = "720p"
    elif "480p" in tokens:
        resolution = "480p"
    else:
        resolution = ""
    if tokens & {"x265", "h265", "hevc"}:
        codec = "HEVC"
    elif tokens & {"x264", "h264", "avc"}:
        codec = "H.264"
    elif "av1" in tokens:
        codec = "AV1"
    else:
        codec = ""
    if "bluray" in tokens or "blu ray" in hay:
        release = "BluRay"
    elif "remux" in tokens:
        release = "REMUX"
    elif "web dl" in hay or "webdl" in tokens:
        release = "WEB-DL"
    elif "webrip" in tokens:
        release = "WEBRip"
    elif "hdtv" in tokens:
        release = "HDTV"
    elif "dvdrip" in tokens:
        release = "DVDRip"
    else:
        release = ""
    if tokens & {"eng", "english"}:
        language = "ENG"
    elif "multi" in tokens:
        language = "MULTI"
    else:
        language = ""
        for tok in ("ita", "fre", "ger", "rus", "spa", "kor", "hin", "chi"):
            if tok in tokens:
                language = tok.upper()
                break
    audio = ""
    for tok in ("ddp5", "dd5", "eac3", "ac3", "dts", "aac", "atmos"):
        if tok in tokens:
            audio = tok.upper()
            break
    return resolution, codec, release, language, audio



_NON_PLAYABLE_EXTS = (".zip", ".rar", ".7z", ".iso", ".exe", ".txt", ".nfo",
                      ".srt", ".sub", ".ass", ".vob", ".ifo")
_CAM_TOKENS = {"cam", "camrip", "hdcam", "tsrip", "hdts"}


def _is_compatible_source(title, link):
    """Strict source filter: keep only directly-playable video sources.

    Drops CAM rips, non-video containers (archives/subtitles) and obvious
    non-media links so the client never has to switch/search for a compatible
    copy at playback time.
    """
    hay = (str(title or "") + " " + str(link or "")).lower()
    if any(ext in hay for ext in _NON_PLAYABLE_EXTS):
        return False
    try:
        toks = set(dr.normalize(str(title or "")).split())
    except Exception:  # noqa: BLE001
        toks = set(hay.split())
    if toks & _CAM_TOKENS:
        return False
    # A bare trailing "CAM" slips through normalize in some feeds.
    if "cam" in toks:
        return False
    return True


def playback_compat_bonus(*values):
    """Small tie-break bonus for MP4/AAC-named releases.

    Used only after the primary score/health ordering so surround releases
    remain fully ranked and playable via Media3's FFmpeg audio decoder.
    """
    hay = " ".join(str(v or "") for v in values).lower()
    bonus = 0
    if ".mp4" in hay or re.search(r"(?:^|[^a-z0-9])mp4(?:[^a-z0-9]|$)", hay):
        bonus += 2
    if re.search(r"(?:^|[^a-z0-9])(?:aac\d*(?:[._]\d+)?|m4a)(?:[^a-z0-9]|$)", hay):
        bonus += 1
    return bonus


def _candidate(entry_title, link, source, score, size, cap):
    resolution, codec, release, language, audio = _release_meta(entry_title)
    is_magnet = bool(link and link.lower().startswith("magnet:"))
    return {
        "title": entry_title or "",
        "link": link or "",
        "magnet": link if is_magnet else "",
        "torrentUrl": "" if is_magnet else (link or ""),
        "source": source,
        "score": int(score),
        "size": int(size) if isinstance(size, int) and size > 0 else 0,
        "overBudget": bool(cap and isinstance(size, int) and size > cap),
        "resolution": resolution,
        "codec": codec,
        "releaseType": release,
        "language": language,
        "audio": audio,
    }


def _collect_entries(request, cfg):
    """All normalised entries from every configured source: [(label, entry)]."""
    labelled = []
    for source in cfg.get("json_api_sources") or []:
        cache_key = ("api", source, dr.api_query_for(request).lower())
        if cache_key not in _feed_cache:
            try:
                _feed_cache[cache_key] = dr.fetch_api_entries(source, request)
            except Exception:  # noqa: BLE001 - one bad source must not stop the rest
                _feed_cache[cache_key] = []
        labelled.extend(("API", e) for e in _feed_cache[cache_key])
    for feed in cfg.get("rss_feeds") or []:
        if feed not in _feed_cache:
            try:
                _feed_cache[feed] = dr.parse_feed(dr.fetch_bytes(feed))
            except Exception:  # noqa: BLE001
                _feed_cache[feed] = []
        labelled.extend(("RSS", e) for e in _feed_cache[feed])
    return labelled


def search_candidates(request):
    """Ranked stream candidates across ALL configured sources.

    Used by the detail page's Stream flow: the host searches every source
    and returns the top candidates (best score first, same scoring and
    show/season rules as the download worker's picker) so the user can
    choose. Each candidate is directly playable via /stream/start by
    passing its ``magnet`` (or ``torrentUrl``) back. Oversized candidates
    are included with ``overBudget: true`` for the UI to flag.
    """
    with _lock:
        cfg = _cfg()
        title = str(request.get("title") or "Untitled").strip()
        budget, free, _reserve = _stream_budget()
        base = {
            "ok": True, "title": title, "candidates": [], "detail": "",
            "freeBytes": free, "budgetBytes": budget,
        }
        if not _torrserver_enabled(cfg):
            base["detail"] = (
                "Streaming is disabled (\"torrserver_enabled\": false in "
                "~/flametv-automation.json)."
            )
            return base
        wanted_norm = dr.normalize(title)
        for excluded in cfg.get("excluded_titles") or []:
            ex_norm = dr.normalize(excluded)
            if ex_norm and (ex_norm in wanted_norm or wanted_norm in ex_norm):
                base["detail"] = f"excluded by user configuration ({excluded})"
                return base
        # A supplied magnet / torrent URL is its own single candidate and
        # skips the budget cap, exactly like _find_link.
        if request.get("magnet"):
            link = str(request["magnet"]).strip()
            base["candidates"] = [
                _candidate(title, link, "Magnet", 100, None, 0)
            ]
            return base
        if request.get("torrentUrl"):
            link = str(request["torrentUrl"]).strip()
            base["candidates"] = [
                _candidate(title, link, "Torrent URL", 100, None, 0)
            ]
            return base
        addons = cfg.get("stremio_addons") or []
        tmdb_key = cfg.get("tmdb_api_key") or os.environ.get("TMDB_API_KEY", "")
        cap = budget
        cfg_cap = cfg.get("max_stream_bytes")
        if cfg_cap:
            cap = min(cap, int(cfg_cap))
        if addons and not request.get("imdbId") and request.get("tmdbId"):
            request = dict(request, imdbId=stremio_addons.imdb_for(request, tmdb_key))
        # Stremio addon fan-out: query all enabled addons in parallel via the
        # registry, deduplicate, cap, rank. Never blocks on one bad addon.
        if _stremio_addons is not None and request.get("imdbId"):
            _raw = _stremio_addons.fetch_streams_cached(request)
            converted = []
            for _s in _raw:
                link = _s.get("magnet") or _s.get("httpUrl")
                if not link:
                    continue
                if not _is_compatible_source(_s.get("title", ""), link):
                    continue
                c = _candidate(
                    _s["title"], link, _s.get("addon", "addon"),
                    _s.get("score", 90),
                    _s["size"] if isinstance(_s["size"], int) and _s["size"] > 0 else 0,
                    cap,
                )
                c["fileIdx"] = _s["fileIdx"]
                c["httpUrl"] = _s["httpUrl"]
                converted.append(c)
            base["candidates"] = sorted(
                converted,
                key=lambda c: -playback_compat_bonus(
                    c.get("title", ""), c.get("link", ""),
                    c.get("magnet", ""), c.get("httpUrl", "")
                ),
            )
            if base["candidates"]:
                return base
        # Even without imdbId, try addons by title-only search.
        if _stremio_addons is not None and not request.get("imdbId"):
            req_by_title = dict(request, imdbId="", tmdbId=0)
            _raw = _stremio_addons.fetch_streams_cached(req_by_title)
            converted = []
            for _s in _raw:
                link = _s.get("magnet") or _s.get("httpUrl")
                if not link:
                    continue
                if not _is_compatible_source(_s.get("title", ""), link):
                    continue
                c = _candidate(
                    _s["title"], link, _s.get("addon", "addon"),
                    _s.get("score", 85),
                    _s["size"] if isinstance(_s["size"], int) and _s["size"] > 0 else 0,
                    cap,
                )
                c["fileIdx"] = _s["fileIdx"]
                c["httpUrl"] = _s["httpUrl"]
                converted.append(c)
            base["candidates"] = sorted(
                converted,
                key=lambda c: -playback_compat_bonus(
                    c.get("title", ""), c.get("link", ""),
                    c.get("magnet", ""), c.get("httpUrl", "")
                ),
            )
            if base["candidates"]:
                return base
        if budget <= 0:
            base["detail"] = (
                "Not enough free space on the phone to start a stream. "
                "Free up space or stop another stream first."
            )
            return base
        # title query, especially useful when no imdbId/addon results exist.
        # Fail-fast: archive.org errors never block other sources.
        try:
            _arch = archive_org_torrents.search_archive_org_torrents(
                title=title,
                max_results=8,
            )
        except Exception:  # noqa: BLE001
            _arch = []
        for _c in _arch:
            if not _is_compatible_source(_c.get("title") or title, _c.get("torrent_url") or ""):
                continue
            base["candidates"].append(_candidate(
                _c.get("title") or title,
                _c.get("torrent_url") or "",
                "archive.org",
                70,  # score: below addons but above unconfigured sources
                _c.get("size") or 0,
                cap,
            ))
        # YTS (Yify) movie torrents: fail-fast, never blocks other sources.
        if _yts_torrents is not None:
            try:
                _yts = _yts_torrents.search_yts_torrents(
                    title=title,
                    max_results=8,
                )
            except Exception:  # noqa: BLE001
                _yts = []
            for _c in _yts:
                link = _c.get("magnet") or ""
                if not link:
                    continue
                if not _is_compatible_source(_c.get("title") or title, link):
                    continue
                base["candidates"].append(_candidate(
                    _c.get("title") or title,
                    link,
                    "YTS",
                    75,  # score: above archive.org, below addons
                    _c.get("size") or 0,
                    cap,
                ))
        # TorrentClaw: fail-fast, never blocks other sources.
        if _torrentclaw_torrents is not None:
            try:
                _tc = _torrentclaw_torrents.search_torrentclaw(
                    title=title,
                    max_results=8,
                )
            except Exception:  # noqa: BLE001
                _tc = []
            for _c in _tc:
                link = _c.get("magnet") or ""
                if not link:
                    continue
                if not _is_compatible_source(_c.get("title") or title, link):
                    continue
                base["candidates"].append(_candidate(
                    _c.get("title") or title,
                    link,
                    "TorrentClaw",
                    78,  # score: above YTS (75), below addons
                    _c.get("size") or 0,
                    cap,
                ))
        min_score = cfg.get("min_score", 60)
        scored = []
        for label, entry in _collect_entries(request, cfg):
            value = dr.score_entry(entry, request)
            if value < min_score:
                continue
            link = (entry.get("magnets") or entry.get("torrents") or [""])[0]
            if not link:
                continue
            if getattr(dr, "_is_multi_season_pack", lambda t: False)(entry.get("title", "")):
                continue
            rel_tokens = set(dr.normalize(entry.get("title", "")).split()) - set(wanted_norm.split())
            if "cam" in rel_tokens:
                continue
            if not _is_compatible_source(entry.get("title", ""), link):
                continue
            scored.append((value, 1 if entry.get("magnets") else 0, label, entry, link))
        # Whole-title TV requests: only the latest season of this show.
        if (
            (request.get("mediaType") or "").lower() == "tv"
            and request.get("season") is None
            and request.get("episode") is None
            and scored
        ):
            wanted_tokens = dr.normalize(title).split()
            looks = getattr(dr, "_looks_like_show_entry", None)
            season_of = getattr(dr, "_season_of", None)
            if looks and season_of:
                show_like = [s for s in scored if looks(s[3].get("title", ""), wanted_tokens)]
                known = [season_of(s[3].get("title", "")) for s in show_like]
                known = [x for x in known if x is not None]
                if known:
                    latest = max(known)
                    scored = [
                        s for s in show_like
                        if season_of(s[3].get("title", "")) == latest
                    ]
        scored.sort(
            key=lambda s: (
                s[0], s[1],
                playback_compat_bonus(s[3].get("title", ""), s[4])
            ),
            reverse=True,
        )
        seen = set()
        candidates = []
        for value, _is_magnet, label, entry, link in scored:
            if link in seen:
                continue
            seen.add(link)
            size = entry.get("size")
            candidates.append(_candidate(
                entry.get("title", ""), link, label, value,
                size if isinstance(size, int) and size > 0 else 0, cap,
            ))
            if len(candidates) >= 20:
                break
        base["candidates"] = candidates
        if not candidates:
            if not (cfg.get("json_api_sources") or cfg.get("rss_feeds")):
                base["detail"] = (
                    "no torrent source configured; add rss_feeds or "
                    "json_api_sources in ~/flametv-automation.json, or paste a magnet"
                )
            else:
                base["detail"] = (
                    "no non-CAM English source matched this title closely "
                    "enough (yet) - waiting for a proper release"
                )
        return base


# --------------------------------------------------------------------------
# TorrServer client (the ONLY place that knows TorrServer's HTTP API)
#
# Verified against TorrServer MatriX.152 (see setup_all.sh step 4b):
#   POST /torrents {"action":"add","link":<magnet|url>,"title":...,
#                   "save_path":<dir>}
#       -> {"hash","stat","stat_string","torrent_size",
#           "file_stats":[{"id","path","length"}]}   (file_stats may be
#           absent until metadata arrives)
#   POST /torrents {"action":"list"}
#       -> [{"hash","stat","stat_string","torrent_size","total_peers",
#            "pending_peers","active_peers","connected_seeders",
#            "bytes_written","bytes_read","file_stats":[...]}]
#   POST /torrents {"action":"drop","hash":<hash>}   -> empty 200
#   POST /settings {"action":"get"}
#       -> {"CacheSize":..., "ReaderReadAHead":..., "PreloadCache":...,
#          "UseDisk":..., ...}
#   POST /settings {"action":"set","sets":{...}}     -> empty 200
#   GET  /stream/<name>?link=<hash>&index=<file_id>&play
#       -> file bytes with Range support (206); the response is held open
#          until the requested pieces arrive.
# --------------------------------------------------------------------------

def _ts_call(payload, timeout=15):
    """POST one TorrServer /torrents action; returns parsed JSON or raises."""
    body = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(
        TORRSERVER_URL + "/torrents",
        data=body,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read()
    if not raw:
        return {}
    value = json.loads(raw.decode("utf-8", "replace"))
    if isinstance(value, dict) and value.get("error"):
        raise RuntimeError(str(value["error"]))
    return value


def _ts_settings(payload, timeout=5):
    """POST one TorrServer /settings action; returns parsed JSON or raises."""
    body = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(
        TORRSERVER_URL + "/settings",
        data=body,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read()
    if not raw:
        return {}
    value = json.loads(raw.decode("utf-8", "replace"))
    if isinstance(value, dict) and value.get("error"):
        raise RuntimeError(str(value["error"]))
    return value


def _setting_matches(actual, want):
    """Tolerate TorrServer returning a setting as a string rather than a number."""
    if actual == want:
        return True
    if isinstance(want, bool):
        if isinstance(actual, str):
            return actual.strip().lower() in ("true", "1", "yes")
        return bool(actual) == want
    if isinstance(want, int) and not isinstance(want, bool):
        try:
            return int(actual) == want
        except (TypeError, ValueError):
            return False
    return False


# Last desired cache settings applied to TorrServer (throttle /settings calls).
_ts_cache_settings_applied = None


def _ts_ensure_cache_settings(cfg):
    """Apply TorrServer's native sliding-window cache settings once per config.

    TorrServer's own cache is the sliding-window ring buffer: CacheSize bytes
    total, ReaderReadAHead=80 (80% ahead of the read cursor, 20% behind for
    seeks), PreloadCache=15 (pre-buffers file headers/moov atom), and
    UseDisk=False by default (RAM-only zero-storage mode; set
    "torrserver_use_disk": true in ~/flametv-automation.json to cache on disk).
    "torrserver_cache_bytes" overrides the 512 MiB default.

    TorrServer's set action replaces the WHOLE settings object (a partial
    "sets" map resets every omitted key to defaults), so always merge our
    four keys into the object returned by get.

    Throttled to one check per process unless the desired config changes.
    Never fails stream startup if /settings errors; the next start retries.
    """
    global _ts_cache_settings_applied
    try:
        cache_bytes = int(cfg.get("torrserver_cache_bytes", 512 * 1024 * 1024))
    except (TypeError, ValueError):
        cache_bytes = 512 * 1024 * 1024
    want = {
        "CacheSize": max(0, cache_bytes),
        "ReaderReadAHead": 80,
        "PreloadCache": 15,
        "UseDisk": bool(cfg.get("torrserver_use_disk", False)),
    }
    if _ts_cache_settings_applied == want:
        return
    try:
        current = _ts_settings({"action": "get"})
        if not isinstance(current, dict) or not current:
            raise RuntimeError("empty TorrServer /settings response")
        by_lower = {str(key).lower(): key for key in current}
        merged = dict(current)
        changed = False
        for key, value in want.items():
            actual = by_lower.get(key.lower(), key)
            if not _setting_matches(current.get(actual), value):
                changed = True
            merged[actual] = value
        if changed:
            _ts_settings({"action": "set", "sets": merged})
        _ts_cache_settings_applied = want
    except Exception:  # noqa: BLE001 - settings must never fail stream startup
        pass


def _ts_add(link, title, save_path):
    return _ts_call({
        "action": "add",
        "link": link,
        "title": title or "",
        "save_path": save_path,
    })


def _ts_list():
    value = _ts_call({"action": "list"})
    return value if isinstance(value, list) else []


def _ts_entry(torrent_hash):
    """Current TorrServer list entry for a hash, or None."""
    if not torrent_hash:
        return None
    want = str(torrent_hash).lower()
    for entry in _ts_list():
        if str(entry.get("hash") or "").lower() == want:
            return entry
    return None


def _ts_drop(torrent_hash):
    try:
        _ts_call({"action": "drop", "hash": torrent_hash}, timeout=10)
    except Exception:  # noqa: BLE001 - dropping is best-effort cleanup
        pass


def _ts_available():
    """True when TorrServer answers on loopback."""
    try:
        req = urllib.request.Request(TORRSERVER_URL + "/echo", method="GET")
        with urllib.request.urlopen(req, timeout=3) as resp:
            return resp.status == 200
    except Exception:  # noqa: BLE001
        return False


_ENGLISH_TOKENS = {"eng", "english"}
_NON_ENGLISH_TOKENS = {
    "ita", "italian", "fre", "french", "ger", "german", "rus", "russian",
    "spa", "spanish", "kor", "korean", "hin", "hindi", "jpn", "japanese",
}


def _rank_file(name, length):
    tokens = set(dr.normalize(name or "").split())
    if "sample" in tokens:
        return None  # never stream a sample clip
    is_video = (name or "").lower().endswith(VIDEO_EXT)
    if tokens & _ENGLISH_TOKENS:
        lang_rank = 2
    elif tokens & _NON_ENGLISH_TOKENS:
        lang_rank = 0
    else:
        lang_rank = 1
    return (1 if is_video else 0, lang_rank if is_video else 0, int(length or 0))


def _pick_ts_file(entry):
    """Best (file_id, path, size) from a TorrServer entry's file_stats.

    Same ranking the old Transmission picker used: playable video first,
    English-tagged before untagged before non-English-only, largest wins.
    """
    best = (-1, "", 0)
    best_rank = None
    for f in entry.get("file_stats") or []:
        if int(f.get("length") or 0) <= 0:
            continue
        rank = _rank_file(f.get("path") or "", f.get("length") or 0)
        if rank is None:
            continue
        if best_rank is None or rank > best_rank:
            best = (int(f.get("id") or 0), f.get("path") or "", int(f.get("length") or 0))
            best_rank = rank
    return best


def _magnet_for_hash(torrent_hash):
    magnet = "magnet:?xt=urn:btih:" + str(torrent_hash).strip().lower()
    try:
        return dr.with_default_trackers(magnet)
    except Exception:  # noqa: BLE001
        return magnet


def _prepare_link(link):
    """Magnets gain default trackers; .torrent URLs pass through unchanged."""
    link = (link or "").strip()
    if link.lower().startswith("magnet:"):
        try:
            return dr.with_default_trackers(link)
        except Exception:  # noqa: BLE001
            return link
    return link


# --------------------------------------------------------------------------
# Status payload (contract shared with /stream/start and /stream/status)
# --------------------------------------------------------------------------

def _describe(state, entry, error=""):
    external = bool(state.get("external"))
    kind = "library" if external else "magnet"
    label = (
        "Library title \u00b7 TorrServer stream (phone library file untouched)"
        if external
        else "TorrServer stream \u00b7 temporary (auto-deletes, nothing saved)"
    )
    budget, free, reserve = _stream_budget(exclude_id=state.get("id"))
    payload = {
        "ok": True,
        "id": state.get("id", ""),
        "title": state.get("title", ""),
        "state": state.get("state", "downloading"),
        "detail": state.get("detail", ""),
        "path": "",
        "size": int(state.get("size") or 0),
        "downloaded": 0,
        "progress": 0.0,
        "percent": 0.0,
        "rate": 0,
        "eta": -1,
        "ready": False,
        "speed": "",
        "kind": kind,
        "label": label,
        "freeBytes": free,
        "budgetBytes": budget,
        "reserveBytes": reserve,
    }
    if error:
        payload["state"] = "error"
        payload["detail"] = error
        return payload
    if entry is None:
        payload["state"] = "error"
        payload["detail"] = "torrent is no longer in TorrServer"
        return payload
    stat_string = str(entry.get("stat_string") or "")
    peers = int(entry.get("total_peers") or 0)
    seeders = int(entry.get("connected_seeders") or 0)
    if int(state.get("fileId", -1)) < 0 or not state.get("rel"):
        payload["state"] = "metadata"
        payload["detail"] = (
            "Finding torrent metadata\u2026"
            if peers == 0
            else "Finding torrent metadata\u2026 (%d peers)" % peers
        )
        if stat_string and "add" not in stat_string.lower():
            payload["detail"] += " \u00b7 " + stat_string
        return payload
    size = int(state.get("size") or entry.get("torrent_size") or 0)
    written = int(entry.get("bytes_written") or 0)
    rate = _rate_for(state.get("id"), written)
    progress = 0.0
    if size > 0 and written > 0:
        progress = max(0.0, min(1.0, written / float(size)))
    # Playable as soon as the file is chosen: TorrServer holds the stream
    # response open and prioritises the pieces being read, so the player
    # (and its own buffering spinner) takes over from here.
    payload["state"] = "ready"
    payload["detail"] = "Ready to stream via TorrServer"
    payload["path"] = "/stream/%s/%s" % (
        state["id"],
        urllib.parse.quote(os.path.basename(state.get("rel") or "video")),
    )
    payload["downloaded"] = min(size, written) if size else written
    payload["progress"] = round(progress, 4)
    payload["percent"] = round(progress, 4)
    payload["rate"] = rate
    payload["ready"] = True
    payload["speed"] = _fmt(rate) + "/s" if rate > 0 else ""
    return payload


def _rate_for(sid, written):
    now = time.time()
    prev = _rate_cache.get(sid)
    _rate_cache[sid] = (now, written)
    if not prev or now - prev[0] < 0.5 or written <= prev[1]:
        return 0
    return int((written - prev[1]) / (now - prev[0]))


def _error_payload(title, detail, free=0, budget=0, kind="magnet"):
    return {
        "ok": True, "id": "", "title": title, "state": "error",
        "detail": detail, "path": "", "size": 0, "downloaded": 0,
        "progress": 0.0, "percent": 0.0, "rate": 0, "eta": -1,
        "ready": False, "speed": "", "kind": kind,
        "label": "TorrServer stream \u00b7 temporary (auto-deletes, nothing saved)",
        "freeBytes": free, "budgetBytes": budget,
    }


def _refresh_file_choice(state, entry):
    """Lock in the chosen video file once TorrServer knows the file list."""
    if int(state.get("fileId", -1)) >= 0 and state.get("rel"):
        return state
    file_id, rel, size = _pick_ts_file(entry)
    if file_id < 0:
        return state
    state["fileId"] = file_id
    state["rel"] = rel
    state["size"] = size
    _save(state)
    return state


def _entry_for(state):
    """TorrServer list entry for this state, or raises."""
    return _ts_entry(state.get("hash") or "")


# --------------------------------------------------------------------------
# Public API
# --------------------------------------------------------------------------

# Transmission fields for library_torrents() (permanent downloads only;
# streaming itself no longer uses Transmission at all).
_TR_FIELDS = [
    "id", "hashString", "name", "status", "error", "errorString",
    "percentDone", "totalSize", "downloadDir", "files",
]


def _pick_tr_file(torrent):
    """Best video file in a Transmission torrent: (index, relname, size)."""
    files = torrent.get("files") or []
    best = (-1, None, 0)
    best_rank = None
    for index, entry in enumerate(files):
        name = entry.get("name") or ""
        length = int(entry.get("length") or 0)
        if length <= 0:
            continue
        rank = _rank_file(name, length)
        if rank is None:
            continue
        if best_rank is None or rank > best_rank:
            best = (index, name, length)
            best_rank = rank
    if best[0] < 0:
        return -1, "", 0
    return best[0], best[1], best[2]


def library_torrents():
    """Every Transmission torrent for the app library (complete + partial).

    Complete titles also arrive via the folder crawl; in-progress entries
    carry their hash so the app can show them as selectable streamable
    titles and attach playback to the existing download.

    Torrents whose data lives in the stream temp folder are NOT library
    titles (they are ephemeral Play-now streams) and are skipped, so a
    stopped stream can never linger in the library as a ghost.
    """
    with _lock:
        cfg = _cfg()
        trans = _transmission(cfg)
        try:
            response = trans._post({
                "method": "torrent-get",
                "arguments": {"fields": list(_TR_FIELDS)},
            })
        except Exception as error:  # noqa: BLE001
            return {"ok": False, "torrents": [], "detail": str(error)}
        root_real = os.path.realpath(ROOT)
        out = []
        for tr in (response.get("arguments") or {}).get("torrents") or []:
            download_dir = os.path.realpath(tr.get("downloadDir") or "")
            if download_dir == root_real or download_dir.startswith(root_real + os.sep):
                continue  # temporary stream copy, never a library title
            index, rel, size = _pick_tr_file(tr)
            if index < 0:
                continue
            tokens = set(dr.normalize(rel or tr.get("name") or "").split())
            if tokens & {"camrip", "hdcam", "hdts", "telesync", "telecine"}:
                continue
            pct = float(tr.get("percentDone") or 0)
            out.append({
                "id": tr.get("id"),
                "hash": tr.get("hashString") or "",
                "name": tr.get("name") or "",
                "file": rel,
                "size": int(size or tr.get("totalSize") or 0),
                "percent": round(pct, 4),
                "complete": pct >= 1.0,
                "status": int(tr.get("status") or 0),
            })
        return {"ok": True, "torrents": out}


def _start_stream(request, cfg, link, detail, external=False):
    """Add the resolved link to TorrServer and return its status payload."""
    title = str(request.get("title") or "Untitled").strip()
    sid = _sid()
    save_path = os.path.join(ROOT, sid, "data")
    os.makedirs(save_path, exist_ok=True)
    budget, free, _reserve = _stream_budget()
    _ts_ensure_cache_settings(cfg)
    try:
        added = _ts_add(_prepare_link(link), title, save_path)
    except Exception as error:  # noqa: BLE001 - report to the app plainly
        shutil.rmtree(os.path.join(ROOT, sid), ignore_errors=True)
        return _error_payload(
            title,
            "TorrServer unavailable at 127.0.0.1:8090 (%s). Install/start "
            "it with setup_all.sh, or disable streaming with "
            "\"torrserver_enabled\": false in ~/flametv-automation.json."
            % error,
            free, budget,
            kind="library" if external else "magnet",
        )
    torrent_hash = str(added.get("hash") or "").lower()
    if not torrent_hash:
        shutil.rmtree(os.path.join(ROOT, sid), ignore_errors=True)
        return _error_payload(
            title, "TorrServer did not return a torrent hash",
            free, budget, kind="library" if external else "magnet",
        )
    state = {
        "id": sid,
        "hash": torrent_hash,
        "title": title,
        "tmdbId": request.get("tmdbId"),
        "mediaType": str(request.get("mediaType") or "movie"),
        "year": request.get("year"),
        "season": request.get("season"),
        "episode": request.get("episode"),
        "dir": os.path.join(ROOT, sid),
        "savePath": save_path,
        "external": external,
        "rel": "",
        "fileId": -1,
        "size": 0,
        "created": time.time(),
        "lastAccess": time.time(),
        "state": "downloading",
        "detail": detail,
    }
    _save(state)
    try:
        entry = _ts_entry(torrent_hash)
    except Exception:  # noqa: BLE001
        entry = None
    if entry:
        state = _refresh_file_choice(state, entry)
    if not external and int(state.get("size") or 0) > 0:
        over = _space_detail(int(state["size"]), exclude_id=sid)
        if over:
            stop(sid)
            payload = _error_payload(title, over, free, budget)
            payload["size"] = int(state.get("size") or 0)
            return payload
    return _describe(state, entry)


def start(request):
    """Resolve + add a streaming torrent. Returns a status payload."""
    with _lock:
        cfg = _cfg()
        title = str(request.get("title") or "Untitled").strip()
        if not _torrserver_enabled(cfg):
            return _error_payload(
                title,
                "Streaming is disabled (\"torrserver_enabled\": false in "
                "~/flametv-automation.json).",
            )
        budget, free, _reserve = _stream_budget()
        # Library title already downloading/present on the host: stream it
        # by hash (TorrServer fetches its own temporary copy; the library
        # torrent/file are never touched).
        wanted_hash = str(request.get("hash") or "").strip()
        if wanted_hash:
            return _start_stream(
                request, cfg, _magnet_for_hash(wanted_hash),
                "streaming existing library download", external=True,
            )
        # Reuse an in-flight stream of the same title instead of duplicating
        # (unless the user explicitly picked a candidate magnet/URL).
        explicit = bool(request.get("magnet") or request.get("torrentUrl"))
        for state in [] if explicit else _all_states():
            if (
                state.get("title") == title
                and state.get("tmdbId") == request.get("tmdbId")
                and state.get("state") not in ("stopped", "error")
            ):
                try:
                    entry = _entry_for(state)
                except Exception:  # noqa: BLE001
                    entry = None
                if entry and int(state.get("fileId", -1)) < 0:
                    state = _refresh_file_choice(state, entry)
                return _describe(state, entry)
        link, detail, found = _find_link(request, cfg)
        if not found or not link:
            return {
                "ok": True, "id": "", "title": title, "state": "no-source",
                "detail": detail, "path": "", "size": 0, "downloaded": 0,
                "progress": 0.0, "percent": 0.0, "rate": 0, "eta": -1,
                "ready": False, "speed": "", "kind": "magnet",
                "label": "TorrServer stream \u00b7 temporary (auto-deletes, nothing saved)",
                "freeBytes": free, "budgetBytes": budget,
            }
        return _start_stream(request, cfg, link, detail)


def status(sid, touch=False):
    """Current status for one stream. Also finalises the file choice."""
    with _lock:
        state = _load(sid)
        if not state:
            return {
                "ok": False, "id": sid, "state": "stopped",
                "detail": "unknown or expired stream", "path": "",
                "size": 0, "downloaded": 0, "progress": 0.0,
                "percent": 0.0, "rate": 0, "eta": -1, "ready": False,
                "speed": "",
            }
        if touch:
            state["lastAccess"] = time.time()
            _save(state)
        cfg = _cfg()
        if not _torrserver_enabled(cfg):
            return _describe(state, None, "streaming is disabled on the phone host")
        try:
            entry = _entry_for(state)
        except Exception as error:  # noqa: BLE001
            return _describe(
                state, None,
                "TorrServer unavailable at 127.0.0.1:8090 (%s)" % error,
            )
        if not entry:
            payload = _describe(state, None)
            payload["state"] = "stopped"
            payload["detail"] = "stream ended"
            return payload
        if int(state.get("fileId", -1)) < 0:
            state = _refresh_file_choice(state, entry)
        size = int(state.get("size") or 0)
        if not state.get("external"):
            free, total = _disk_space()
            if size and free < _reserve_bytes(total):
                detail = _space_detail(size, exclude_id=sid)
                if detail:
                    detail = "Stopped to protect phone storage: " + detail
                    stop(sid)
                    return _describe(state, None, detail)
        return _describe(state, entry)


def stream_target(sid, touch=False):
    """Upstream TorrServer target for the HTTP proxy, or None if not ready.

    Returns {"hash", "fileId", "rel", "size", "name"} once the video file
    has been chosen. ``serve_library.py`` proxies Range requests to
    ``GET /stream/<name>?link=<hash>&index=<fileId>&play``.
    """
    with _lock:
        state = _load(sid)
        if not state:
            return None
        if touch:
            state["lastAccess"] = time.time()
            _save(state)
        if int(state.get("fileId", -1)) < 0 or not state.get("rel"):
            try:
                entry = _entry_for(state)
            except Exception:  # noqa: BLE001
                entry = None
            if entry:
                state = _refresh_file_choice(state, entry)
        if int(state.get("fileId", -1)) < 0 or not state.get("rel"):
            return None
        return {
            "hash": state.get("hash") or "",
            "fileId": int(state["fileId"]),
            "rel": state["rel"],
            "size": int(state.get("size") or 0),
            "name": os.path.basename(state["rel"]),
        }


def local_cache_file(sid):
    """Downloaded cache copy of the chosen file, when TorrServer has one
    on disk (used only for the ?tr=1 transcode path)."""
    state = _load(sid)
    if not state or not state.get("rel"):
        return ""
    root = state.get("savePath") or os.path.join(ROOT, sid, "data")
    rel = str(state["rel"]).replace("\\", "/")
    # Torrent file names can contain subdirs, but never absolute paths or
    # ".." escapes: the transcode source must stay inside the save root.
    if os.path.isabs(rel) or ".." in rel.split("/") or "\x00" in rel:
        return ""
    candidate = os.path.join(root, rel)
    real_root = os.path.realpath(root)
    real = os.path.realpath(candidate)
    if real != real_root and not real.startswith(real_root + os.sep):
        return ""
    return candidate if os.path.isfile(candidate) else ""


def allowed_roots():
    """Directories torrent/cache files may live under (symlinks resolved)."""
    roots = [os.path.realpath(ROOT)]
    try:
        media = _cfg().get("media_dir")
        if media:
            roots.append(os.path.realpath(media))
    except Exception:  # noqa: BLE001
        pass
    try:
        settings_path = os.path.join(
            HOME, ".config", "transmission-daemon", "settings.json"
        )
        with open(settings_path, encoding="utf-8") as fh:
            settings = json.load(fh)
        incomplete = settings.get("incomplete-dir")
        if incomplete:
            roots.append(os.path.realpath(incomplete))
    except (OSError, ValueError):
        pass
    return roots


def is_allowed_path(path):
    """True when a stream file lives under a torrent/serving directory."""
    real = os.path.realpath(path or "")
    return any(real == root or real.startswith(root + os.sep)
               for root in allowed_roots())


def stop(sid):
    """Drop the TorrServer torrent and delete its temporary files now.

    For library (external) streams only the TorrServer copy is dropped;
    the library file and its Transmission torrent are never touched.
    """
    with _lock:
        state = _load(sid)
        _rate_cache.pop(sid, None)
        if not state:
            return {"ok": True, "removed": False, "detail": "already gone"}
        if state.get("hash"):
            _ts_drop(state["hash"])
        target = state.get("dir") or os.path.join(ROOT, sid)
        root = os.path.realpath(ROOT)
        real_target = os.path.realpath(target)
        if real_target != root and not real_target.startswith(root + os.sep):
            # Never rmtree outside the stream root (corrupted/hostile state).
            target = os.path.join(ROOT, sid)
        shutil.rmtree(target, ignore_errors=True)
        state_path = _state_path(sid)
        if state_path is not None:
            try:
                os.remove(state_path)
            except OSError:
                pass
        return {"ok": True, "removed": True, "detail": "stream stopped"}


def gc():
    """Evict abandoned streams so temporary storage never accumulates."""
    now = time.time()
    removed = []
    for state in _all_states():
        last = float(state.get("lastAccess") or state.get("created") or 0)
        created = float(state.get("created") or 0)
        if now - last > IDLE_SECONDS or (created and now - created > MAX_LIFETIME):
            try:
                stop(state["id"])
                removed.append(state["id"])
            except Exception:  # noqa: BLE001
                pass
    # Orphan sweep: session folders left behind by a crash (no state file).
    try:
        live = {s.get("id") for s in _all_states()}
        for name in os.listdir(ROOT):
            path = os.path.join(ROOT, name)
            if not os.path.isdir(path) or name in live:
                continue
            try:
                if now - os.path.getmtime(path) > IDLE_SECONDS:
                    shutil.rmtree(path, ignore_errors=True)
                    removed.append(name)
            except OSError:
                pass
    except OSError:
        pass
    # Storage backstop: if free space has fallen into the safety reserve
    # (e.g. a stream cached a huge file), evict the largest temporary
    # streams first until the reserve is restored. Library files are
    # never touched.
    try:
        free, total = _disk_space()
        reserve = _reserve_bytes(total)
        if free < reserve:
            candidates = [
                s for s in _all_states()
                if not s.get("external")
                and s.get("state") not in ("stopped", "error")
            ]
            candidates.sort(
                key=lambda s: int(s.get("size") or 0), reverse=True
            )
            for state in candidates:
                if free >= reserve:
                    break
                try:
                    stop(state["id"])
                    removed.append(state["id"])
                except Exception:  # noqa: BLE001
                    pass
                free, _total = _disk_space()
    except Exception:  # noqa: BLE001 - gc must never raise
        pass
    return removed
