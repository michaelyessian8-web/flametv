#!/usr/bin/env python3
"""FlameTV AI optimization layer via Groq (OpenAI-compatible).

Provides query rewriting and stream re-ranking for /api/resolve using
Groq's chat completions API. Never hardcodes API keys: everything
is read from environment variables. When AI_API_KEY is unset/empty, or the
gateway is unreachable, falls back cleanly to local heuristics.

Environment variables:
  AI_PROVIDER        "groq" (default) | "kilo" | "local-only"
  AI_API_URL         https://api.groq.com/openai/v1/chat/completions
  AI_API_KEY         <Groq API key> (unset => local-only mode)
  AI_MODEL           model name (e.g. qwen/qwen3.8-27b; Groq default if unset)
  AI_TIMEOUT_SEC     15  (strict timeout so /api/resolve never stalls)

Circuit breaker: after N consecutive failures/timeouts, skip AI calls for a
cooldown period, then retry. Results cached locally (TTL ~20 min) keyed by
the request payload hash to minimize latency and gateway usage.
"""

import hashlib
import json
import os
import threading
import time
import urllib.error
import urllib.request
from typing import Optional

# ---------------------------------------------------------------------------
# Configuration (env-driven, no hardcoded keys)
# ---------------------------------------------------------------------------

AI_PROVIDER = os.environ.get("AI_PROVIDER", "groq").strip().lower()
AI_API_URL = os.environ.get(
    "AI_API_URL",
    "https://api.groq.com/openai/v1/chat/completions",
).strip()
AI_API_KEY = os.environ.get("AI_API_KEY", "").strip() or os.environ.get(
    "GROQ_API_KEY", ""
).strip()
AI_MODEL = os.environ.get("AI_MODEL", "").strip()
AI_TIMEOUT_SEC = float(os.environ.get("AI_TIMEOUT_SEC", "15").strip() or "15")

# Circuit breaker thresholds
AI_CIRCUIT_FAILURES = int(os.environ.get("AI_CIRCUIT_FAILURES", "3").strip() or "3")
AI_COOLDOWN_SEC = int(os.environ.get("AI_COOLDOWN_SEC", "300").strip() or "300")

# Result cache TTL (~20 minutes)
AI_CACHE_TTL = int(os.environ.get("AI_CACHE_TTL", "1200").strip() or "1200")

# Groq rate limiting: never fire more than one request per min-interval and
# never exceed AI_RATE_MAX_PER_MIN in any rolling minute. When limited we fail
# fast (return None -> local heuristics) rather than queue/stall /api/resolve.
AI_RATE_MIN_INTERVAL_SEC = float(os.environ.get("AI_RATE_MIN_INTERVAL_SEC", "2").strip() or "2")
AI_RATE_MAX_PER_MIN = int(os.environ.get("AI_RATE_MAX_PER_MIN", "30").strip() or "30")
_rate_lock = threading.Lock()
_rate_last_ts = 0.0
_rate_min_ts = 0.0
_rate_count = 0


def _rate_limit_ok() -> bool:
    """Token/interval gate. Returns False if a request would over-rate-limit."""
    global _rate_last_ts, _rate_min_ts, _rate_count
    now = time.time()
    with _rate_lock:
        if now - _rate_min_ts >= 60:
            _rate_min_ts = now
            _rate_count = 0
        if _rate_count >= AI_RATE_MAX_PER_MIN:
            return False
        if now - _rate_last_ts < AI_RATE_MIN_INTERVAL_SEC:
            return False
        _rate_last_ts = now
        _rate_count += 1
        return True


def ai_enabled() -> bool:
    """True when AI should be attempted (provider != local-only and key set)."""
    if AI_PROVIDER == "local-only":
        return False
    return bool(AI_API_KEY)


# ---------------------------------------------------------------------------
# Circuit breaker state (thread-safe)
# ---------------------------------------------------------------------------

_ai_lock = threading.Lock()
_ai_state = {
    "health": "healthy",        # healthy | degraded | cooldown | disabled
    "failure_count": 0,
    "cooldown_until": None,
    "last_error": None,
    "last_ok": None,
    "latency_ms": None,
}


def _ai_record_success(latency_ms: Optional[float] = None) -> None:
    with _ai_lock:
        _ai_state["health"] = "healthy"
        _ai_state["failure_count"] = 0
        _ai_state["cooldown_until"] = None
        _ai_state["last_error"] = None
        _ai_state["last_ok"] = time.time()
        _ai_state["latency_ms"] = int(latency_ms) if latency_ms is not None else None


def _ai_record_failure(error: str) -> None:
    with _ai_lock:
        _ai_state["failure_count"] += 1
        _ai_state["last_error"] = error
        _ai_state["latency_ms"] = None
        if _ai_state["failure_count"] >= AI_CIRCUIT_FAILURES:
            _ai_state["health"] = "cooldown"
            _ai_state["cooldown_until"] = time.time() + AI_COOLDOWN_SEC
        else:
            _ai_state["health"] = "degraded"


def _ai_available() -> bool:
    """True if AI is enabled and not in an active cooldown."""
    if not ai_enabled():
        return False
    with _ai_lock:
        st = dict(_ai_state)
    if st["health"] == "disabled":
        return False
    if st["health"] == "cooldown" and st["cooldown_until"] and time.time() < st["cooldown_until"]:
        return False
    if st["health"] == "cooldown":
        # cooldown expired -> recover
        with _ai_lock:
            _ai_state["health"] = "healthy"
            _ai_state["failure_count"] = 0
            _ai_state["cooldown_until"] = None
        return True
    return True


# ---------------------------------------------------------------------------
# Local result cache (TTL, keyed by payload hash)
# ---------------------------------------------------------------------------

_ai_cache: dict = {}
_ai_cache_lock = threading.Lock()


def _ai_cache_key(payload: dict) -> str:
    blob = json.dumps(payload, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hashlib.sha256(blob).hexdigest()


def _ai_cache_get(key: str) -> Optional[dict]:
    with _ai_cache_lock:
        entry = _ai_cache.get(key)
    if not entry:
        return None
    expiry, value = entry
    if time.time() > expiry:
        with _ai_cache_lock:
            _ai_cache.pop(key, None)
        return None
    return value


def _ai_cache_put(key: str, value: dict) -> None:
    with _ai_cache_lock:
        _ai_cache[key] = (time.time() + AI_CACHE_TTL, value)


# ---------------------------------------------------------------------------
# HTTP request to Kilo Gateway (OpenAI-compatible)
# ---------------------------------------------------------------------------

def _chat_completions(messages: list, model: Optional[str] = None) -> Optional[dict]:
    """POST to the OpenAI-compatible chat completions endpoint.

    Returns the parsed JSON response dict, or None on any failure.
    Strict timeout so callers never stall.
    """
    if not ai_enabled():
        return None

    # Throttle before hitting Groq so we don't over-request / trip 429s.
    if not _rate_limit_ok():
        return None

    payload = {
        "model": model or AI_MODEL or "qwen/qwen3.8-27b",
        "messages": messages,
        "temperature": 0,
        "stream": False,
    }
    data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(
        AI_API_URL,
        data=data,
        headers={
            "Authorization": "Bearer %s" % AI_API_KEY,
            "Content-Type": "application/json",
            # Groq/WAF rejects the default Python-urllib user agent (HTTP 403,
            # "error code: 1010"); send a normal UA instead.
            "User-Agent": "Mozilla/5.0 (FlameTV)",
        },
        method="POST",
    )
    try:
        t0 = time.time()
        with urllib.request.urlopen(req, timeout=AI_TIMEOUT_SEC) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            result = json.loads(body)
        latency = (time.time() - t0) * 1000
        _ai_record_success(latency)
        return result
    except Exception as e:  # noqa: BLE001 - fail fast, fall back to heuristics
        _ai_record_failure(str(e))
        return None


def _extract_json_text(content: str) -> Optional[dict]:
    """Best-effort JSON extraction from model output.

    Tries direct parse, then falls back to extracting the first {...} block.
    """
    if not content:
        return None
    try:
        return json.loads(content)
    except (ValueError, TypeError):
        pass
    start = content.find("{")
    end = content.rfind("}")
    if start >= 0 and end > start:
        try:
            return json.loads(content[start:end + 1])
        except (ValueError, TypeError):
            return None
    return None


# ---------------------------------------------------------------------------
# Public AI operations
# ---------------------------------------------------------------------------

def ai_rewrite_query(title: str, year: Optional[int] = None) -> str:
    """Ask the AI to produce an optimized search query for a title.

    Falls back to the original title on any failure.
    """
    if not _ai_available():
        return title

    cache_key = _ai_cache_key({"op": "rewrite_query", "title": title, "year": year})
    cached = _ai_cache_get(cache_key)
    if cached is not None:
        return cached.get("query", title)

    year_str = f" ({year})" if year else ""
    messages = [
        {"role": "system", "content": "You are a search-query optimizer. Always respond in English only. Return JSON only."},
        {"role": "user", "content": json.dumps({
            "task": "rewrite_query",
            "title": title,
            "year": year_str,
            "instruction": "Produce a concise English search-friendly query string for finding this movie or TV show on torrent indexers. Strip noise words, keep the official English title and year. Output {\"query\": \"...\"}.",
        })},
    ]
    result = _chat_completions(messages)
    query = title
    if result:
        choice = (result.get("choices") or [{}])[0]
        content = choice.get("message", {}).get("content", "")
        parsed = _extract_json_text(content)
        if parsed and parsed.get("query"):
            query = str(parsed["query"]).strip() or title
    _ai_cache_put(cache_key, {"query": query})
    return query


def ai_parse_search_query(query: str) -> dict:
    """Parse a natural-language search query into structured parameters.

    Example: "a movie from 2008 featuring adam sandler"
    Returns: {"year": 2008, "actor": "adam sandler", "media_type": "movie", ...}

    Falls back to empty dict on any failure.
    """
    if not _ai_available():
        return {}

    cache_key = _ai_cache_key({"op": "parse_search_query", "query": query})
    cached = _ai_cache_get(cache_key)
    if cached is not None:
        return cached.get("params", {})

    instruction = ("Parse this natural-language media search request into structured parameters. "
                   "Extract: media_type (movie/tv/show/series), year (int), actor (string), "
                   "genre (string), keyword (string), title (string). "
                   'Output {"media_type": "movie|tv", "year": 2008, "actor": "adam sandler", ...}. '
                   "Use the official English title. Only include fields that are clearly specified.")
    messages = [
        {"role": "system", "content": "You are a media metadata parser. Always respond in English only. Return JSON only."},
        {"role": "user", "content": json.dumps({
            "task": "parse_search_query",
            "query": query,
            "instruction": instruction,
        })},
    ]
    result = _chat_completions(messages)
    params = {}
    if result:
        choice = (result.get("choices") or [{}])[0]
        content = choice.get("message", {}).get("content", "")
        parsed = _extract_json_text(content)
        if parsed and isinstance(parsed, dict):
            params = {k: v for k, v in parsed.items() if v is not None and v != ""}
            if "year" in params:
                try:
                    params["year"] = int(params["year"])
                except (ValueError, TypeError):
                    params.pop("year", None)
    _ai_cache_put(cache_key, {"params": params})
    return params


def ai_estimate_av_sync(name: str, url: str = "", probe: Optional[dict] = None) -> dict:
    """Estimate an audio/video sync offset in milliseconds.

    Strategy (most reliable first):
      1. ffprobe stream start_time delta (audio vs video) when a playable URL
         is supplied - gives an exact measured offset for remuxed files.
      2. Kilo AI checks the filename / probe data for explicit sync notes
         (e.g. "audio delay +500ms", "out of sync") and returns a conservative
         estimate. AI never invents an offset for ordinary titles.

    Positive offset_ms means audio should be delayed (shifted later).
    Returns {"offset_ms": int, "source": "ffprobe|ai|none"}.
    """
    result = {"offset_ms": 0, "source": "none"}

    # 1) Measured start_time delta from ffprobe.
    if probe:
        video_starts = [
            float(s.get("start_time") or 0)
            for s in (probe.get("streams") or [])
            if s.get("codec_type") == "video" and s.get("start_time") not in (None, "N/A")
        ]
        audio_starts = [
            float(s.get("start_time") or 0)
            for s in (probe.get("streams") or [])
            if s.get("codec_type") == "audio" and s.get("start_time") not in (None, "N/A")
        ]
        if video_starts and audio_starts:
            # Audio starting later than video -> shift audio earlier (negative).
            delta_ms = int(round((min(audio_starts) - min(video_starts)) * 1000))
            if abs(delta_ms) >= 40:
                result = {"offset_ms": max(-5000, min(5000, -delta_ms)), "source": "ffprobe"}
                return result

    # 2) AI estimate from filename / explicit sync tags only.
    if not _ai_available() or not name:
        return result
    cache_key = _ai_cache_key({"op": "av_sync", "name": name, "url": url})
    cached = _ai_cache_get(cache_key)
    if cached is not None:
        return cached

    instruction = (
        "Estimate the audio/video synchronization offset in milliseconds for this media file. "
        "Use the filename and ffprobe metadata; only report a non-zero offset when the filename "
        "explicitly states an A/V delay/desync correction (e.g. 'audio delay 500ms', 'av sync -250ms', "
        "'out of sync'). Otherwise report 0. "
        'Output {"offset_ms": 0, "reason": "..."} where positive offset_ms delays audio.'
    )
    messages = [
        {"role": "system", "content": "You are an A/V sync analyst. Respond in English only. Return JSON only."},
        {"role": "user", "content": json.dumps({
            "task": "estimate_av_sync",
            "name": name[-400:],
            "probe": probe,
            "instruction": instruction,
        })},
    ]
    response = _chat_completions(messages)
    if response:
        choice = (response.get("choices") or [{}])[0]
        parsed = _extract_json_text(choice.get("message", {}).get("content", ""))
        if parsed and isinstance(parsed, dict):
            try:
                offset = int(round(float(parsed.get("offset_ms") or 0)))
                if abs(offset) >= 40:
                    result = {"offset_ms": max(-5000, min(5000, offset)), "source": "ai"}
            except (TypeError, ValueError):
                pass
    _ai_cache_put(cache_key, result)
    return result


def ai_rank_streams(streams: list, title: str) -> list:
    """Ask the AI to re-rank candidate streams.

    Returns the (possibly re-ranked) list. On any failure returns the
    input list unchanged (local heuristic ranking stays in charge).
    """
    if not _ai_available() or not streams:
        return streams

    cache_key = _ai_cache_key({"op": "rank_streams", "title": title, "streams": streams[:50]})
    cached = _ai_cache_get(cache_key)
    if cached is not None:
        return cached.get("ranking", streams)

    messages = [
        {"role": "system", "content": "You are a stream-ranking assistant. Return JSON only."},
        {"role": "user", "content": json.dumps({
            "task": "rank_streams",
            "title": title,
            "streams": streams[:50],
            "instruction": "Re-rank these stream candidates by likely playback quality and availability. Output {\"ranking\": [<stream objects in best-first order>]}. Keep all fields intact.",
        })},
    ]
    result = _chat_completions(messages)
    ranked = streams
    if result:
        choice = (result.get("choices") or [{}])[0]
        content = choice.get("message", {}).get("content", "")
        parsed = _extract_json_text(content)
        if parsed and isinstance(parsed.get("ranking"), list):
            ranked = parsed["ranking"]
    _ai_cache_put(cache_key, {"ranking": ranked})
    return ranked


# ---------------------------------------------------------------------------
# Health status (never exposes AI_API_KEY)
# ---------------------------------------------------------------------------

def ai_status() -> dict:
    """Return provider status for the /api/ai/status endpoint."""
    with _ai_lock:
        st = dict(_ai_state)
    return {
        "provider": AI_PROVIDER if ai_enabled() else "local-only",
        "enabled": ai_enabled(),
        "model": AI_MODEL or "(provider default)",
        "health": st["health"],
        "failure_count": st["failure_count"],
        "cooldown_until": st["cooldown_until"],
        "last_error": st["last_error"],
        "last_ok": st["last_ok"],
        "latency_ms": st["latency_ms"],
        "timeout_sec": AI_TIMEOUT_SEC,
        "api_url": AI_API_URL,
    }


def clear_cache() -> None:
    """Clear the AI result cache (mainly for testing)."""
    with _ai_cache_lock:
        _ai_cache.clear()
