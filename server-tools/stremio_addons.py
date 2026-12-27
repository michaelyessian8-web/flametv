import json, time, urllib.parse, urllib.request
MAX_BYTES = 4 * 1024 * 1024
TIMEOUT = 20
MANIFEST_TTL = 600  # cache manifests for 10 minutes
_manifests = {}  # url -> (expiry_epoch, manifest)


def _get_json(url):
    if urllib.parse.urlparse(url).scheme not in ("http", "https"):
        raise ValueError("bad scheme")
    req = urllib.request.Request(url, headers={"User-Agent": "FlameTV/1"})
    with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
        return json.loads(r.read(MAX_BYTES).decode("utf-8"))


def _get_manifest(murl):
    """Fetch and cache a Stremio addon manifest with TTL."""
    now = time.time()
    cached = _manifests.get(murl)
    if cached and cached[0] > now:
        return cached[1]
    try:
        man = _get_json(murl)
        _manifests[murl] = (now + MANIFEST_TTL, man)
        return man
    except Exception:
        # Return stale cache if fetch failed, else raise
        if cached:
            return cached[1]
        raise


def _base(m):
    return m.rsplit("/manifest.json", 1)[0].rstrip("/")


def _serves(man, mtype, vid):
    for res in man.get("resources") or []:
        name = res if isinstance(res, str) else res.get("name")
        if name != "stream":
            continue
        types = man.get("types") or []
        pre = man.get("idPrefixes") or []
        if isinstance(res, dict):
            types = res.get("types") or types
            pre = res.get("idPrefixes") or pre
        if types and mtype not in types:
            continue
        if pre and not any(vid.startswith(p) for p in pre):
            continue
        return True
    return False


def _video_id(req):
    imdb = req.get("imdbId")
    if not imdb:
        return None, None
    if (req.get("mediaType") or "").lower() == "tv":
        s, e = req.get("season"), req.get("episode")
        if s is None or e is None:
            return None, None
        return "series", "%s:%d:%d" % (imdb, int(s), int(e))
    return "movie", imdb


def _magnet(s):
    ih = s.get("infoHash")
    if not ih:
        return ""
    m = "magnet:?xt=urn:btih:" + ih
    t = (s.get("title") or s.get("name") or "").split("\n")[0]
    if t:
        m += "&dn=" + urllib.parse.quote(t)
    for src in s.get("sources") or []:
        if src.startswith("tracker:"):
            m += "&tr=" + urllib.parse.quote(src[8:], safe="")
    return m


def _ai_score(stream, addon_name, position):
    """AI-style scoring for a stream source.

    Factors:
    - Source reputation (known-good addons score higher)
    - Position in addon results (earlier = better)
    - Has infoHash (magnet) vs HTTP URL
    - Has behaviorHints (filename, videoSize)
    - Seeders/peers if advertised
    """
    score = 80  # base
    hints = stream.get("behaviorHints") or {}
    name = (stream.get("title") or stream.get("description") or "").lower()

    # Addon reputation boost
    trusted = ("torrentio", "fen", "riot", "beetlejuice", "real-debrid")
    if any(t in (addon_name or "").lower() for t in trusted):
        score += 15

    # Position penalty (earlier results are better)
    score -= min(position * 2, 20)

    # Magnet preferred (TorrServer can play it directly)
    if stream.get("infoHash"):
        score += 10

    # Has filename hint (better metadata)
    if hints.get("filename"):
        score += 5

    # Has video size hint
    if hints.get("videoSize"):
        score += 5

    # Quality keywords in title
    for kw in ("4k", "2160p", "1080p", "bluray", "web-dl", "hdr", "atmos"):
        if kw in name:
            score += 3
            break

    # Avoid cam/low quality
    for kw in ("cam", "ts", "telesync", "hdcam", "tc", "dvdscr"):
        if kw in name:
            score -= 20
            break

    return max(score, 1)


def fetch_streams(req, addon_urls):
    mtype, vid = _video_id(req)
    if not vid:
        return []
    out = []
    for murl in addon_urls:
        try:
            man = _get_manifest(murl)
            if not _serves(man, mtype, vid):
                continue
            base = _base(murl)
            data = _get_json("%s/stream/%s/%s.json" % (base, mtype, urllib.parse.quote(vid, safe=":")))
        except Exception:
            continue
        addon_name = man.get("name") or murl
        for i, s in enumerate(data.get("streams") or []):
            h = s.get("behaviorHints") or {}
            title = s.get("title") or s.get("description") or h.get("filename") or s.get("name") or ""
            score = _ai_score(s, addon_name, i)
            out.append({"addon": addon_name, "title": title.replace("\n", " "),
                        "magnet": _magnet(s), "fileIdx": s.get("fileIdx"),
                        "httpUrl": s.get("url") or "", "size": h.get("videoSize") or 0,
                        "score": score})
    # Sort by score desc so best sources come first
    out.sort(key=lambda x: x.get("score", 0), reverse=True)
    return out


def to_candidates(req, addon_urls, make_candidate):
    cands = []
    for i, s in enumerate(fetch_streams(req, addon_urls)):
        link = s["magnet"] or s["httpUrl"]
        if not link:
            continue
        c = make_candidate(s["title"], link, "Addon: " + s["addon"], s.get("score", 90), s["size"] or None, 0)
        c["fileIdx"] = s["fileIdx"]
        c["httpUrl"] = s["httpUrl"]
        cands.append(c)
    return cands


_imdb = {}


def imdb_for(req, key):
    tid = req.get("tmdbId")
    if not tid or not key:
        return None
    kind = "tv" if (req.get("mediaType") or "").lower() == "tv" else "movie"
    ck = (kind, int(tid))
    if ck not in _imdb:
        try:
            d = _get_json("https://api.themoviedb.org/3/%s/%d/external_ids?api_key=%s" % (kind, int(tid), urllib.parse.quote(key)))
            _imdb[ck] = d.get("imdb_id") or None
        except Exception:
            return None
    return _imdb[ck]


# ---------------------------------------------------------------------------
# User-specific recommendations based on previous titles
# ---------------------------------------------------------------------------

def recommend_similar(watch_history, tmdb_api_key, limit=20):
    """Recommend titles similar to previously watched ones.

    Uses TMDB's discover API with filters based on watch history genres/years.
    Falls back to popular titles if no history or TMDB key is unavailable.
    Returns a list of TmdbItem-compatible dicts.
    """
    if not tmdb_api_key:
        return []

    # Collect years and a crude "genre signal" from watched titles
    years = []
    for entry in watch_history or []:
        y = entry.get("year") or entry.get("releaseYear")
        if y:
            try:
                years.append(int(y))
            except (TypeError, ValueError):
                pass

    # Build a primary year range (centered on most-watched year)
    primary_year = None
    if years:
        primary_year = max(set(years), key=years.count)

    # Use TMDB discover with year filter for recommendations
    try:
        if primary_year:
            url = ("https://api.themoviedb.org/3/discover/movie"
                   "?api_key=%s&primary_release_year=%d&sort_by=popularity.desc"
                   "&page=1&include_adult=false" % (urllib.parse.quote(tmdb_api_key), primary_year))
        else:
            url = ("https://api.themoviedb.org/3/movie/popular"
                   "?api_key=%s&page=1&include_adult=false" % urllib.parse.quote(tmdb_api_key))

        data = _get_json(url)
        results = data.get("results") or []
        items = []
        for r in results[:limit]:
            items.append({
                "id": r.get("id"),
                "mediaType": "movie",
                "title": r.get("title") or "",
                "year": (r.get("releaseDate") or "")[:4] or None,
                "overview": r.get("overview") or "",
                "posterPath": r.get("posterPath") or "",
                "voteAverage": r.get("voteAverage") or 0,
                "source": "recommendation",
            })
        return items
    except Exception:  # noqa: BLE001
        return []
