import json, os, time, threading, urllib.parse, urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed, Future
from dataclasses import dataclass, field, asdict
from typing import Optional

MAX_BYTES = 4 * 1024 * 1024
TIMEOUT = 20
MANIFEST_TTL = 600  # cache manifests for 10 minutes
RESULTS_TTL = 600   # cache resolve results for 10 minutes
_manifests = {}  # url -> (expiry_epoch, manifest)
_results_cache = {}  # (type, id) -> (expiry_epoch, results)
_cache_lock = threading.Lock()


# ---------------------------------------------------------------------------
# Addon registry configuration
# ---------------------------------------------------------------------------

@dataclass
class AddonConfig:
    id: str
    name: str
    manifest_url: str
    enabled: bool = True
    priority: int = 50
    timeout_sec: int = 6


@dataclass
class AddonHealth:
    id: str
    name: str
    manifest_url: str
    enabled: bool
    priority: int
    health: str = "healthy"       # healthy | degraded | cooldown | disabled
    latency_ms: Optional[int] = None
    failure_count: int = 0
    cooldown_until: Optional[float] = None
    last_error: Optional[str] = None

    def is_available(self) -> bool:
        """True if this addon should be queried right now."""
        if not self.enabled:
            return False
        if self.health == "disabled":
            return False
        if self.health == "cooldown" and self.cooldown_until and time.time() < self.cooldown_until:
            return False
        # cooldown expired -> move back to healthy
        if self.health == "cooldown":
            self.health = "healthy"
            self.failure_count = 0
            self.cooldown_until = None
        return True


class AddonRegistry:
    """Loads and tracks Stremio addon health. Thread-safe."""

    def __init__(self, config_path: Optional[str] = None):
        self._path = config_path or os.environ.get(
            "FLAMETV_ADDONS_CONFIG",
            os.path.join(os.path.expanduser("~"), "addons.json"),
        )
        self._lock = threading.Lock()
        self._addons: dict[str, AddonConfig] = {}
        self._health: dict[str, AddonHealth] = {}
        self._fanout = {
            "max_workers": 6,
            "global_deadline_sec": 10,
            "max_results_total": 25,
            "max_per_addon": 5,
            "circuit_breaker_failures": 3,
            "cooldown_sec": 300,
        }
        self._load()

    def _load(self):
        try:
            with open(self._path, encoding="utf-8") as fh:
                data = json.load(fh)
        except Exception:
            data = {}

        raw_addons = data.get("addons") or []
        for a in raw_addons:
            cfg = AddonConfig(
                id=str(a.get("id") or ""),
                name=str(a.get("name") or a.get("id") or ""),
                manifest_url=str(a.get("manifest_url") or ""),
                enabled=bool(a.get("enabled", True)),
                priority=int(a.get("priority", 50)),
                timeout_sec=int(a.get("timeout_sec", 6)),
            )
            if cfg.id and cfg.manifest_url:
                self._addons[cfg.id] = cfg
                self._health[cfg.id] = AddonHealth(
                    id=cfg.id, name=cfg.name, manifest_url=cfg.manifest_url,
                    enabled=cfg.enabled, priority=cfg.priority,
                )

        fo = data.get("addon_fanout") or {}
        self._fanout = {
            "max_workers": int(fo.get("max_workers", 6)),
            "global_deadline_sec": int(fo.get("global_deadline_sec", 10)),
            "max_results_total": int(fo.get("max_results_total", 25)),
            "max_per_addon": int(fo.get("max_per_addon", 5)),
            "circuit_breaker_failures": int(fo.get("circuit_breaker_failures", 3)),
            "cooldown_sec": int(fo.get("cooldown_sec", 300)),
        }

    def list_addons(self) -> list[AddonHealth]:
        with self._lock:
            return [AddonHealth(**asdict(h)) for h in self._health.values()]

    def get_addon(self, addon_id: str) -> Optional[AddonHealth]:
        with self._lock:
            h = self._health.get(addon_id)
            return AddonHealth(**asdict(h)) if h else None

    def enabled_addons(self) -> list[AddonConfig]:
        with self._lock:
            return [cfg for cfg in self._addons.values() if cfg.enabled]

    def available_addons(self) -> list[AddonConfig]:
        """Addons that are enabled and not in cooldown (sorted by priority desc)."""
        with self._lock:
            out = []
            for cfg in self._addons.values():
                h = self._health.get(cfg.id)
                if h and h.is_available():
                    out.append(cfg)
            out.sort(key=lambda c: c.priority, reverse=True)
            return out

    def record_success(self, addon_id: str, latency_ms: int):
        with self._lock:
            h = self._health.get(addon_id)
            if h:
                h.health = "healthy"
                h.latency_ms = latency_ms
                h.failure_count = 0
                h.cooldown_until = None
                h.last_error = None

    def record_failure(self, addon_id: str, error: str):
        with self._lock:
            h = self._health.get(addon_id)
            if not h:
                return
            h.failure_count += 1
            h.last_error = error
            h.latency_ms = None
            if h.failure_count >= self._fanout["circuit_breaker_failures"]:
                h.health = "cooldown"
                h.cooldown_until = time.time() + self._fanout["cooldown_sec"]
            else:
                h.health = "degraded"

    def toggle(self, addon_id: str, enabled: bool) -> bool:
        with self._lock:
            cfg = self._addons.get(addon_id)
            h = self._health.get(addon_id)
            if not cfg or not h:
                return False
            cfg.enabled = enabled
            h.enabled = enabled
            if not enabled:
                h.health = "disabled"
            elif h.health == "disabled":
                h.health = "healthy"
            return True

    def reset(self, addon_id: Optional[str] = None) -> int:
        """Clear cooldowns for one addon or all. Returns count reset."""
        with self._lock:
            count = 0
            targets = [addon_id] if addon_id else list(self._health.keys())
            for aid in targets:
                h = self._health.get(aid)
                if not h:
                    continue
                if h.health in ("cooldown", "degraded"):
                    h.health = "healthy"
                    h.failure_count = 0
                    h.cooldown_until = None
                    count += 1
            return count

    def fanout_params(self) -> dict:
        with self._lock:
            return dict(self._fanout)

    # Persist current state to disk (best effort).
    def save(self) -> None:
        try:
            data = {"addons": [], "addon_fanout": self._fanout}
            with self._lock:
                for cfg in self._addons.values():
                    data["addons"].append({
                        "id": cfg.id, "name": cfg.name,
                        "manifest_url": cfg.manifest_url,
                        "enabled": cfg.enabled,
                        "priority": cfg.priority,
                        "timeout_sec": cfg.timeout_sec,
                    })
            tmp = self._path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump(data, fh, indent=2)
            os.replace(tmp, self._path)
        except Exception:
            pass  # best effort


# ---------------------------------------------------------------------------
# Global registry (lazy singleton)
# ---------------------------------------------------------------------------

_registry: Optional[AddonRegistry] = None
_registry_lock = threading.Lock()


def get_registry() -> AddonRegistry:
    global _registry
    if _registry is None:
        with _registry_lock:
            if _registry is None:
                _registry = AddonRegistry()
    return _registry


# ---------------------------------------------------------------------------
# Existing low-level helpers (unchanged, kept for backward compat)
# ---------------------------------------------------------------------------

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
        s = req.get("season") or None
        e = req.get("episode") or None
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
    """AI-style scoring for a stream source."""
    score = 80  # base
    hints = stream.get("behaviorHints") or {}
    name = (stream.get("title") or stream.get("description") or "").lower()

    trusted = ("torrentio", "fen", "riot", "beetlejuice", "real-debrid")
    if any(t in (addon_name or "").lower() for t in trusted):
        score += 15

    score -= min(position * 2, 20)

    if stream.get("infoHash"):
        score += 10

    if hints.get("filename"):
        score += 5

    if hints.get("videoSize"):
        score += 5

    for kw in ("4k", "2160p", "1080p", "bluray", "web-dl", "hdr", "atmos"):
        if kw in name:
            score += 3
            break

    for kw in ("cam", "ts", "telesync", "hdcam", "tc", "dvdscr"):
        if kw in name:
            score -= 20
            break

    return max(score, 1)


def _normalize_key(link: str) -> str:
    """Deduplication key: infoHash for magnets, normalized URL for HTTP."""
    if not link:
        return ""
    low = link.lower().strip()
    if low.startswith("magnet:"):
        # Extract infoHash
        for part in low.split("&"):
            if part.startswith("xt=urn:btih:"):
                return part.split(":", 3)[-1].lower()
        return low
    return low


# ---------------------------------------------------------------------------
# Per-addon fetch (runs in a thread)
# ---------------------------------------------------------------------------

def _fetch_addon_streams(req, addon: AddonConfig) -> list[dict]:
    """Fetch streams from a single addon. Returns list of stream dicts."""
    mtype, vid = _video_id(req)
    if not vid:
        return []
    try:
        man = _get_manifest(addon.manifest_url)
        if not _serves(man, mtype, vid):
            return []
        base = _base(addon.manifest_url)
        data = _get_json(
            "%s/stream/%s/%s.json" % (
                base, mtype, urllib.parse.quote(vid, safe=":")),
        )
    except Exception:
        return []

    addon_name = man.get("name") or addon.id
    out = []
    for i, s in enumerate(data.get("streams") or []):
        h = s.get("behaviorHints") or {}
        title = s.get("title") or s.get("description") or h.get("filename") or s.get("name") or ""
        score = _ai_score(s, addon_name, i)
        out.append({
            "addon": addon_name,
            "addon_id": addon.id,
            "priority": addon.priority,
            "title": title.replace("\n", " "),
            "magnet": _magnet(s),
            "fileIdx": s.get("fileIdx"),
            "httpUrl": s.get("url") or "",
            "size": h.get("videoSize") or 0,
            "score": score,
        })
    return out


# ---------------------------------------------------------------------------
# Fan-out: parallel, deduplicated, capped, ranked
# ---------------------------------------------------------------------------

def fetch_streams_fanout(req, max_results: Optional[int] = None) -> list[dict]:
    """Query all available addons in parallel, dedupe, cap, rank."""
    registry = get_registry()
    addons = registry.available_addons()
    if not addons:
        return []

    params = registry.fanout_params()
    max_workers = params["max_workers"]
    deadline = time.time() + params["global_deadline_sec"]
    max_per_addon = params["max_per_addon"]
    max_total = max_results or params["max_results_total"]

    results: list[dict] = []
    seen: set[str] = set()
    futures: dict[Future, str] = {}

    with ThreadPoolExecutor(max_workers=max_workers) as pool:
        for addon in addons:
            if time.time() > deadline:
                break
            fut = pool.submit(_fetch_addon_streams, req, addon)
            futures[fut] = addon.id

        for fut in as_completed(futures):
            if time.time() > deadline:
                break
            addon_id = futures[fut]
            try:
                streams = fut.result(timeout=max(1, int(deadline - time.time())))
            except Exception:
                streams = []

            registry = get_registry()
            if streams:
                registry.record_success(addon_id, 0)  # latency unknown here
            else:
                # Only count as failure if the addon actually serves this type
                # (empty results is not necessarily a failure).
                pass

            # Cap per addon
            for s in streams[:max_per_addon]:
                key = _normalize_key(s.get("magnet") or s.get("httpUrl") or "")
                if key and key in seen:
                    continue
                if key:
                    seen.add(key)
                results.append(s)
                if len(results) >= max_total:
                    break

            if len(results) >= max_total:
                break

    # Rank: priority desc, then score desc
    results.sort(key=lambda x: (x.get("priority", 0), x.get("score", 0)), reverse=True)
    return results[:max_total]


# ---------------------------------------------------------------------------
# Result caching wrapper
# ---------------------------------------------------------------------------

def fetch_streams_cached(req, ttl: int = RESULTS_TTL) -> list[dict]:
    """Fetch streams with short-term cache keyed by (type, id)."""
    mtype, vid = _video_id(req)
    if not vid:
        return []
    key = (mtype, vid)
    now = time.time()
    with _cache_lock:
        cached = _results_cache.get(key)
    if cached and cached[0] > now:
        return cached[1]

    results = fetch_streams_fanout(req)
    with _cache_lock:
        _results_cache[key] = (now + ttl, results)
    return results


# ---------------------------------------------------------------------------
# Existing public API (kept for backward compat)
# ---------------------------------------------------------------------------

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


def recommend_similar(watch_history, tmdb_api_key, limit=20):
    if not tmdb_api_key:
        return []
    years = []
    for entry in watch_history or []:
        y = entry.get("year") or entry.get("releaseYear")
        if y:
            try:
                years.append(int(y))
            except (TypeError, ValueError):
                pass
    primary_year = None
    if years:
        primary_year = max(set(years), key=years.count)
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
