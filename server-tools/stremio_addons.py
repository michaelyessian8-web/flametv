import json, urllib.parse, urllib.request
MAX_BYTES = 2 * 1024 * 1024
TIMEOUT = 20
_manifests = {}

def _get_json(url):
    if urllib.parse.urlparse(url).scheme not in ("http", "https"):
        raise ValueError("bad scheme")
    req = urllib.request.Request(url, headers={"User-Agent": "FlameTV/1"})
    with urllib.request.urlopen(req, timeout=TIMEOUT) as r:
        return json.loads(r.read(MAX_BYTES).decode("utf-8"))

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

def fetch_streams(req, addon_urls):
    mtype, vid = _video_id(req)
    if not vid:
        return []
    out = []
    for murl in addon_urls:
        try:
            if murl not in _manifests:
                _manifests[murl] = _get_json(murl)
            man = _manifests[murl]
            if not _serves(man, mtype, vid):
                continue
            data = _get_json("%s/stream/%s/%s.json" % (_base(murl), mtype, urllib.parse.quote(vid, safe=":")))
        except Exception:
            continue
        for s in data.get("streams") or []:
            h = s.get("behaviorHints") or {}
            title = s.get("title") or s.get("description") or h.get("filename") or s.get("name") or ""
            out.append({"addon": man.get("name") or murl, "title": title.replace("\n", " "),
                        "magnet": _magnet(s), "fileIdx": s.get("fileIdx"),
                        "httpUrl": s.get("url") or "", "size": h.get("videoSize") or 0})
    return out

def to_candidates(req, addon_urls, make_candidate):
    cands = []
    for i, s in enumerate(fetch_streams(req, addon_urls)):
        link = s["magnet"] or s["httpUrl"]
        if not link:
            continue
        c = make_candidate(s["title"], link, "Addon: " + s["addon"], 90 - min(i, 40), s["size"] or None, 0)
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
