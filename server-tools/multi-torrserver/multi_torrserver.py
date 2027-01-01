#!/usr/bin/env python3
"""Multi-source torrent -> TorrServer Stremio addon (lightweight Flask).

Queries Torrentio, MediaFusion, TorrentsDB and Orion concurrently (8s per-source
budget), dedupes identical torrents by infoHash, ranks by resolution -> seeders
-> HEVC, and wraps every magnet in a local TorrServer playback URL. Every
candidate from every source is returned (capped only by MAX_STREAMS, default
60) so the client can play the best one and fall through to the next when a
torrent is dead:

    http://127.0.0.1:8090/stream/<file>?link=<magnet>&index=<n>&play

Endpoints:
    GET /manifest.json
    GET /stream/<movie|series>/<media_id>.json
    GET /healthz

Config (environment or ./.env):
    ORION_API_KEY      optional Orion API token (fallback source)
    TORRSERVER_URL     default http://127.0.0.1:8090
    TORRENTIO_URL      default https://torrentio.strem.fun
    MEDIAFUSION_URL    default https://mediafusion.elfhosted.com
    TORRENTSDb_BASE    default https://torrentsdb.com
    MAX_RESOLUTION     optional cap (e.g. 1080 or 1080p)
    MAX_STREAMS        default 30
    MAX_TORRENT_SIZE_MB  optional cap on torrent/file size (0 = no cap)
    MIN_SEEDERS        optional cap on low-seeder torrents (0 = no filter)
    PREFER_SMALLER     default 1 (rank smaller files first within a resolution)
    ADDON_BIND/PORT    default 0.0.0.0:7000
"""

import json
import os
import re
import time
import threading
import urllib.parse
from concurrent.futures import ThreadPoolExecutor, as_completed

import requests
from flask import Flask, Response, jsonify, request, stream_with_context
from werkzeug.serving import make_server

BASE_DIR = os.path.dirname(os.path.abspath(__file__))


# ---------------------------------------------------------------------------
# Config
# ---------------------------------------------------------------------------

def _load_dotenv(path):
    out = {}
    try:
        with open(path, encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                out[k.strip()] = v.strip().strip('"').strip("'")
    except OSError:
        pass
    return out


_DOTENV = _load_dotenv(os.path.join(BASE_DIR, ".env"))


def cfg(name, default=""):
    value = os.environ.get(name)
    if value is None:
        value = _DOTENV.get(name)
    if value is None:
        value = default
    return str(value).strip()


def _clean_base(value, default=""):
    value = (value or "").strip()
    if not value:
        value = default
    if value.startswith("stremio://"):
        value = "https://" + value[len("stremio://"):]
    if value.endswith("/manifest.json"):
        value = value[: -len("/manifest.json")]
    return value.rstrip("/")


TORRSERVER_URL = cfg("TORRSERVER_URL", "http://127.0.0.1:8090").rstrip("/")
TORRENTIO_URL = _clean_base(cfg("TORRENTIO_URL"), "https://torrentio.strem.fun")
MEDIAFUSION_URL = _clean_base(cfg("MEDIAFUSION_URL"),
                              "https://mediafusion.elfhosted.com")
TORRENTSDB_URL = _clean_base(cfg("TORRENTSDb_BASE") or cfg("TORRENTSDb_URL"),
                             "https://torrentsdb.com")
ORION_API_KEY = cfg("ORION_API_KEY")
ORION_API = "https://orionoid.com/api"
SOURCE_TIMEOUT = float(cfg("SOURCE_TIMEOUT", "8") or 8)
ORION_TIMEOUT = float(cfg("ORION_TIMEOUT", "4") or 4)
MAX_STREAMS = int(cfg("MAX_STREAMS", "60") or 60)
# Keep the best N matches per source before merging, so a single loud
# source can't crowd out the others; the client gets up to
# PER_SOURCE_LIMIT * (number of configured sources) candidates.
PER_SOURCE_LIMIT = int(cfg("PER_SOURCE_LIMIT", "10") or 10)
# Optional torrent-size cap (MB). Candidates with a known parsed size above
# the cap are dropped; unknown sizes are kept. 0 = no cap.
try:
    MAX_TORRENT_SIZE_MB = float(cfg("MAX_TORRENT_SIZE_MB", "0") or 0)
except ValueError:
    MAX_TORRENT_SIZE_MB = 0.0
try:
    MIN_SEEDERS = int(cfg("MIN_SEEDERS", "0") or 0)
except ValueError:
    MIN_SEEDERS = 0
# Prefer smaller torrents within the same resolution tier so playback starts
# faster and TorrServer's sliding cache stays small.
PREFER_SMALLER = cfg("PREFER_SMALLER", "1").strip().lower() not in (
    "0", "false", "no", "off"
)
ADDON_BIND = cfg("ADDON_BIND", "0.0.0.0")
ADDON_PORT = int(cfg("ADDON_PORT", "7000") or 7000)

# Optional resolution cap: 2160 -> tier 4, 1080 -> 3, 720 -> 2, 480 -> 1
MAX_RESOLUTION = cfg("MAX_RESOLUTION", "").lower()
_RES_TIER = {"2160": 4, "2160p": 4, "4k": 4, "uhd": 4,
             "1080": 3, "1080p": 3,
             "720": 2, "720p": 2,
             "480": 1, "480p": 1,
             "sd": 1}
MAX_RES_TIER = _RES_TIER.get(MAX_RESOLUTION) if MAX_RESOLUTION else None

UA = ("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0 Safari/537.36")

MANIFEST = {
    "id": "org.debian.multi.torrserver",
    "version": "1.0.0",
    "name": "Multi-Source TorrServer",
    "description": "Torrentio + MediaFusion + TorrentsDB (Orion fallback) "
                   "streams played through local TorrServer.",
    "resources": ["stream"],
    "types": ["movie", "series"],
    "idPrefixes": ["tt"],
    "catalogs": [],
}

RES_LABEL = {4: "2160p", 3: "1080p", 2: "720p", 1: "480p", 0: "Unknown"}


# ---------------------------------------------------------------------------
# Upstream fetching
# ---------------------------------------------------------------------------

def _fetch_json(url, timeout):
    resp = requests.get(url, timeout=timeout,
                        headers={"User-Agent": UA, "Accept": "application/json"})
    resp.raise_for_status()
    doc = resp.json()
    streams = doc.get("streams") if isinstance(doc, dict) else None
    return streams if isinstance(streams, list) else []


def _keyword_url(base, stream_type, media_id):
    return "%s/stream/%s/%s.json" % (base, stream_type, media_id)


def query_all_sources(stream_type, media_id):
    """Query every source concurrently (Torrentio, MediaFusion, TorrentsDB
    and Orion when configured); never raises. Orion is a peer, not a
    fallback: its magnets are merged with the fast sources so the client
    sees the full list instead of whichever source answered first."""
    # Fast sources first (Torrentio, MediaFusion, TorrentsDB); Orion is
    # slow and times out, so it is queried LAST (after fast sources
    # complete) to avoid blocking or timing out the whole pipeline.
    fast_jobs = [("Torrentio", TORRENTIO_URL),
                 ("MediaFusion", MEDIAFUSION_URL),
                 ("TorrentsDB", TORRENTSDB_URL)]
    results = []
    collected = set()
    with ThreadPoolExecutor(max_workers=len(fast_jobs)) as pool:
        futures = {}
        for name, base in fast_jobs:
            futures[pool.submit(
                _fetch_json,
                _keyword_url(base, stream_type, media_id),
                SOURCE_TIMEOUT,
            )] = name
        deadline = time.time() + SOURCE_TIMEOUT + 2
        try:
            for fut in as_completed(futures, timeout=max(0.1, deadline - time.time())):
                collected.add(fut)
                name = futures[fut]
                try:
                    results.append((name, fut.result()))
                except Exception as exc:
                    print("source %s failed: %r" % (name, exc), flush=True)
                    results.append((name, []))
        except Exception as exc:
            print("sources hit deadline: %r" % (exc,), flush=True)
            for fut, name in futures.items():
                if fut.done() and fut not in collected:
                    try:
                        results.append((name, fut.result()))
                    except Exception:
                        results.append((name, []))
    # Orion last (slow fallback, only if configured).
    if ORION_API_KEY:
        try:
            results.append(("Orion", query_orion(stream_type, media_id)))
        except Exception as exc:  # noqa: BLE001
            print("source Orion failed: %r" % (exc,), flush=True)
            results.append(("Orion", []))
    return results


def query_orion(stream_type, media_id):
    """Fallback: Orion API, only called when fast sources return nothing."""
    if not ORION_API_KEY:
        return []
    m = re.match(r"^(tt\d+)(?::(\d+):(\d+))?$", media_id or "")
    if not m:
        return []
    imdb, season, episode = m.group(1), m.group(2), m.group(3)
    data = {
        "type": "show" if stream_type == "series" else "movie",
        "id": {"imdb": imdb},
        "streamtype": "torrent",
        "sortvalue": "seeds",
        "limit": {"count": 5},
    }
    if season is not None and episode is not None:
        data["number"] = {"season": int(season), "episode": int(episode)}
    payload = {
        "mode": "stream",
        "action": "retrieve",
        "token": ORION_API_KEY,
        "version": "5.1.9",
        "data": data,
    }
    try:
        resp = requests.post(
            ORION_API,
            data=json.dumps(payload),
            timeout=ORION_TIMEOUT,
            headers={
                "Content-Type": "application/json",
                "User-Agent": UA,
                "Premium": "0",
                "App": "MultiTorrServer | 1.0.0 | Stremio",
            },
        )
        doc = resp.json()
    except Exception:
        return []
    if (doc.get("result") or {}).get("status") != "success":
        return []
    raw = (doc.get("data") or {}).get("streams") or []
    out = []
    for st in raw:
        if not isinstance(st, dict):
            continue
        f = st.get("file") or {}
        video = st.get("video") or {}
        stream = st.get("stream") or {}
        links = [x for x in (st.get("links") or []) if isinstance(x, str)]
        magnet = next((x for x in links if x.startswith("magnet:")), "")
        h = str(f.get("hash") or "").lower()
        if not h and magnet:
            mm = re.search(r"btih:([0-9a-fA-F]{40})", magnet)
            if mm:
                h = mm.group(1).lower()
        if not h:
            continue
        try:
            seeds = int(stream.get("seeds") or 0)
        except (TypeError, ValueError):
            seeds = 0
        try:
            size = int(f.get("size") or 0)
        except (TypeError, ValueError):
            size = 0
        quality = str(video.get("quality") or "").strip()
        size_txt = ("%.2f GB" % (size / 1e9)) if size else ""
        fname = str(f.get("name") or "").strip()
        title_bits = [fname or "Orion stream"]
        if quality:
            title_bits.append("[%s]" % quality)
        title_bits.append("👤 %d" % seeds)
        if size_txt:
            title_bits.append("💾 %s" % size_txt)
        out.append({
            "name": "[Orion]",
            "title": " ".join(title_bits),
            "infoHash": h,
            "fileIdx": 0,
            "url": magnet,
            "sources": [],
            # TorrServer's /play/<file> needs the real file name; Orion
            # reports it in file.name, otherwise the placeholder would
            # make TorrServer look for a file that isn't in the torrent.
            "behaviorHints": {"filename": fname} if fname else {},
        })
    return out


# ---------------------------------------------------------------------------
# Candidate parsing, dedupe, ranking
# ---------------------------------------------------------------------------

def _parse_resolution(text):
    t = (text or "").lower()
    if re.search(r"2160p|\b4k\b|\buhd\b", t):
        return 4
    if "1080p" in t:
        return 3
    if "720p" in t:
        return 2
    if "480p" in t:
        return 1
    return 0


def _parse_seeders(text):
    m = re.search(r"👤\s*(\d+)", text or "")
    if m:
        return int(m.group(1))
    m = re.search(r"(?:seeds?|seeders?)\s*[:=]?\s*(\d+)", text or "", re.I)
    if m:
        return int(m.group(1))
    return -1  # unknown, not explicitly zero


_SIZE_RE = re.compile(
    r"(?:💾|\b(?:size|file\s*size)\b)?\s*"
    r"([0-9]+(?:\.[0-9]+)?)\s*(TB|TiB|GB|GiB|MB|MiB|KB|KiB)\b",
    re.I,
)
_SIZE_UNITS = {
    "tb": 1024 ** 4, "tib": 1024 ** 4,
    "gb": 1024 ** 3, "gib": 1024 ** 3,
    "mb": 1024 ** 2, "mib": 1024 ** 2,
    "kb": 1024, "kib": 1024,
}


def _parse_size(text):
    """Parse Torrentio/Orion `💾 548.12 MB` style sizes into bytes (0 if absent)."""
    m = _SIZE_RE.search(text or "")
    if not m:
        return 0
    try:
        value = float(m.group(1))
    except ValueError:
        return 0
    return int(value * _SIZE_UNITS.get(m.group(2).lower(), 0))


_HASH_RE = re.compile(r"btih:([0-9a-fA-F]{40})")


def _extract(s):
    """Return (hash, trackers, magnet) or None."""
    h = ""
    raw_h = s.get("infoHash")
    if isinstance(raw_h, str):
        h = raw_h.strip().lower()
        if h and not re.fullmatch(r"[0-9a-f]{40}", h):
            h = ""
    trackers = set()
    for src in (s.get("sources") or []):
        if isinstance(src, str) and src.startswith("tracker:"):
            tr = src[len("tracker:"):].strip()
            if tr:
                trackers.add(tr)
    magnet = ""
    url = s.get("url")
    if isinstance(url, str) and url.startswith("magnet:"):
        magnet = url
        q = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
        for xt in q.get("xt", []):
            mm = re.search(r"btih:([0-9a-fA-F]{40})", xt)
            if mm:
                h = h or mm.group(1).lower()
        for tr in q.get("tr", []):
            if tr:
                trackers.add(tr)
    if not h:
        blob = " ".join(str(s.get(k) or "") for k in ("url", "title", "name"))
        mm = _HASH_RE.search(blob)
        if mm:
            h = mm.group(1).lower()
    if not h:
        return None
    return h, trackers, magnet


def _collect(results):
    """Merge all sources into deduped candidates keyed by infoHash."""
    merged = {}
    for source_name, streams in results:
        for s in streams:
            if not isinstance(s, dict):
                continue
            ex = _extract(s)
            if not ex:
                continue
            h, trackers, magnet = ex
            name_txt = str(s.get("name") or "")
            title_txt = str(s.get("title") or "")
            bh = s.get("behaviorHints") or {}
            filename = str(bh.get("filename") or "")
            text = " ".join((name_txt, title_txt, filename))
            res = _parse_resolution(text)
            seeds = _parse_seeders(text)
            size = _parse_size(text)
            codec = 1 if re.search(r"\b(hevc|h\.?265|x265)\b", text, re.I) else 0
            try:
                file_idx = int(s.get("fileIdx") or 0)
            except (TypeError, ValueError):
                file_idx = 0
            cand = {
                "hash": h,
                "title": title_txt or name_txt or filename or "Torrent",
                "filename": filename,
                "seeders": seeds,
                "size": size,
                "res": res,
                "codec": codec,
                "fileIdx": file_idx,
                "trackers": set(trackers),
                "magnet": magnet,
                "sources": {source_name},
            }
            old = merged.get(h)
            if old is None:
                merged[h] = cand
                continue
            # Deduplicate: merge trackers + source tags, keep the best metadata.
            old["trackers"] |= cand["trackers"]
            old["sources"] |= cand["sources"]
            if not old["magnet"] and cand["magnet"]:
                old["magnet"] = cand["magnet"]
            if not old["filename"] and cand["filename"]:
                old["filename"] = cand["filename"]
            if cand["size"] and not old.get("size"):
                old["size"] = cand["size"]
            if (cand["res"], cand["seeders"], cand["codec"]) > \
                    (old["res"], old["seeders"], old["codec"]):
                old.update({
                    "title": cand["title"],
                    "seeders": cand["seeders"],
                    "size": cand["size"] or old.get("size") or 0,
                    "res": cand["res"],
                    "codec": cand["codec"],
                })
    return list(merged.values())


def _build_magnet(c):
    base = c.get("magnet") or ""
    parts = []
    if base.startswith("magnet:"):
        # Keep the upstream magnet and add any extra trackers.
        q = urllib.parse.parse_qs(urllib.parse.urlparse(base).query)
        if q.get("xt"):
            parts.append("xt=" + urllib.parse.quote(q["xt"][0], safe=""))
        else:
            parts.append("xt=urn:btih:" + c["hash"])
        seen = set()
        for tr in q.get("tr", []):
            if tr and tr not in seen:
                parts.append("tr=" + urllib.parse.quote(tr, safe=""))
                seen.add(tr)
    else:
        parts.append("xt=urn:btih:" + c["hash"])
        seen = set()
    dn = c.get("filename") or c["title"].splitlines()[0] if c["title"] else c["hash"]
    parts.append("dn=" + urllib.parse.quote(dn))
    for tr in sorted(c.get("trackers") or ()):
        if tr not in seen:
            parts.append("tr=" + urllib.parse.quote(tr, safe=""))
            seen.add(tr)
    return "magnet:?" + "&".join(parts)


def _torr_base():
    """TorrServer base reachable from the requesting client."""
    host_header = (request.headers.get("Host") or "").strip()
    host = host_header.rsplit(":", 1)[0] if ":" in host_header else host_header
    parsed = urllib.parse.urlparse(TORRSERVER_URL)
    if host and host not in ("127.0.0.1", "localhost"):
        # LAN client (e.g. phone): reach TorrServer on the same LAN host.
        return "%s://%s:%s" % (parsed.scheme or "http", host, parsed.port or 8090)
    return TORRSERVER_URL


def build_streams(stream_type, media_id):
    # All sources are queried in parallel and merged by infoHash; Orion is
    # included even when the fast sources return hits (never a fallback).
    # Keep the top PER_SOURCE_LIMIT matches from each source before the
    # merge so every source gets a fair shot in the returned list.
    results = [
        (name, streams[:PER_SOURCE_LIMIT])
        for name, streams in query_all_sources(stream_type, media_id)
    ]
    cands = _collect(results)

    if MAX_RES_TIER is not None:
        cands = [c for c in cands if c["res"] <= MAX_RES_TIER]
    if MAX_TORRENT_SIZE_MB > 0:
        max_bytes = int(MAX_TORRENT_SIZE_MB * 1024 * 1024)
        cands = [c for c in cands
                 if not c.get("size") or c["size"] <= max_bytes]
    if MIN_SEEDERS > 0:
        cands = [c for c in cands
                 if c["seeders"] < 0 or c["seeders"] >= MIN_SEEDERS]

    # Resolution desc -> smaller size first (known sizes before unknown) ->
    # seeders desc -> HEVC/x265 preference.
    if PREFER_SMALLER:
        cands.sort(
            key=lambda c: (
                c["res"],
                -(c.get("size") or 0) if c.get("size") else -10 ** 15,
                c["seeders"],
                c["codec"],
            ),
            reverse=True,
        )
    else:
        cands.sort(key=lambda c: (c["res"], c["seeders"], c["codec"]),
                   reverse=True)
    cands = cands[:MAX_STREAMS]

    base = _addon_base()
    out = []
    for c in cands:
        filename = c.get("filename") or "video.mkv"
        magnet = _build_magnet(c)
        index = c["fileIdx"] + 1  # TorrServer indices are 1-based
        url = "%s/play/%s?link=%s&index=%d" % (
            base,
            urllib.parse.quote(filename, safe=""),
            urllib.parse.quote(magnet, safe=""),
            index,
        )
        tag = "+".join(sorted(c["sources"]))
        title = c["title"].strip()
        if title:
            title += "\n"
        title += "👤 %d seeders" % max(0, c["seeders"])
        out.append({
            "name": "[%s] %s" % (tag, RES_LABEL.get(c["res"], "Unknown")),
            "title": title,
            "url": url,
            "infoHash": c["hash"],
            "behaviorHints": {"filename": filename},
        })
    return out


# ---------------------------------------------------------------------------
# Flask app
# ---------------------------------------------------------------------------

app = Flask(__name__)


@app.after_request
def _cors(resp):
    resp.headers["Access-Control-Allow-Origin"] = "*"
    resp.headers["Access-Control-Allow-Headers"] = "*"
    resp.headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS"
    resp.headers["Access-Control-Allow-Private-Network"] = "true"
    return resp


@app.route("/manifest.json")
def manifest():
    return jsonify(MANIFEST)


def _addon_base():
    return "http://%s" % (request.host or "127.0.0.1:%s" % ADDON_PORT)


@app.route("/play/<path:filename>", methods=["GET", "HEAD"])
def play_proxy(filename):
    link = request.args.get("link", "")
    try:
        index = int(request.args.get("index", "1"))
    except ValueError:
        return ("bad index", 400)
    if not link.startswith("magnet:?"):
        return ("bad link", 400)
    target = "%s/stream/%s?link=%s&index=%d&play" % (
        TORRSERVER_URL,
        urllib.parse.quote(filename, safe=""),
        urllib.parse.quote(link, safe=""),
        index,
    )
    client_range = request.headers.get("Range")
    # Always request an explicit range from TorrServer: its no-Range full
    # stream path is much slower (~150-700 KB/s) and deprioritises the first
    # pieces, while Range playback prioritises the read window (MB/s).
    headers = {"User-Agent": UA, "Range": client_range or "bytes=0-"}
    try:
        upstream = requests.get(target, headers=headers, stream=True,
                                timeout=(10, 120))
    except requests.RequestException as exc:
        print("play proxy failed: %r" % (exc,), flush=True)
        return ("torrserver unreachable", 502)

    keep = ("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges")
    out_headers = {k: upstream.headers[k] for k in keep if k in upstream.headers}
    status = upstream.status_code
    if not client_range and status == 206:
        # Client asked for the whole file: answer 200 with the full body.
        status = 200
        out_headers.pop("Content-Range", None)
    if request.method == "HEAD":
        upstream.close()
        return Response(b"", status=status, headers=out_headers)

    def gen():
        try:
            for chunk in upstream.iter_content(chunk_size=262144):
                if chunk:
                    yield chunk
        finally:
            upstream.close()

    return Response(stream_with_context(gen()), status=status,
                    headers=out_headers)


@app.route("/stream/<stream_type>/<media_id>.json")
def stream(stream_type, media_id):
    if stream_type not in ("movie", "series"):
        return jsonify({"streams": []})
    try:
        streams = build_streams(stream_type, media_id)
    except Exception:
        streams = []
    return jsonify({"streams": streams})


@app.route("/healthz")
def healthz():
    return jsonify({"ok": True})


def _run_addon_server(host, port):
    server = make_server(host, port, app, threaded=True)
    server.serve_forever()


if __name__ == "__main__":
    # ADDON_BIND may be a comma-separated list of explicit addresses (e.g.
    # 127.0.0.1,192.168.50.1,192.168.12.209) so the addon never listens on
    # 0.0.0.0. Multiple listeners share one process/app.
    hosts = [h.strip() for h in ADDON_BIND.replace(";", ",").split(",") if h.strip()]
    if len(hosts) > 1:
        print("Multi-Source TorrServer addon on %s:%s" % (",".join(hosts), ADDON_PORT),
              flush=True)
        for host in hosts:
            threading.Thread(target=_run_addon_server, args=(host, ADDON_PORT),
                             daemon=True).start()
        threading.Event().wait()
    else:
        print("Multi-Source TorrServer addon on %s:%s" % (hosts[0], ADDON_PORT),
              flush=True)
        app.run(host=hosts[0], port=ADDON_PORT, threaded=True)
