#!/usr/bin/env python3
"""Purge app-started sequential downloads and library ghosts (phone side).

Run in Termux after deploying new server-tools:

    python3 ~/purge_sequential_streams.py [--dry-run]

What it removes (and why):
  1. Old-format stream sessions (the pre-TorrServer Transmission
     sequential engine): their state files, temporary folders and - when
     the torrent is still in Transmission - the torrent plus its data.
  2. Any Transmission torrent still living in the stream temp folder.
  3. "Ghost" library torrents that hold no downloaded data (less than
     1 MiB actually fetched and no file in the library folder): they show
     up as library titles but can never play. Removed with their data;
     the app prunes their rows on the next sync.
  4. Orphaned ``*.part`` files in ``<library>/.incoming`` that no live
     torrent references anymore.

What it keeps:
  - Library torrents with real downloaded data (in-progress permanent
    downloads) - always.
  - Current TorrServer stream sessions (new-format state files) - those
    are managed by flametv_streams.gc().
"""
import os
import shutil
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import download_requests as dr  # noqa: E402
import flametv_streams as fs  # noqa: E402

DRY_RUN = "--dry-run" in sys.argv
GHOST_MAX_BYTES = 1024 * 1024

FIELDS = [
    "id", "hashString", "name", "percentDone", "totalSize",
    "leftUntilDone", "downloadDir", "files",
]


def _log(msg):
    print(("DRY-RUN " if DRY_RUN else "") + msg, flush=True)


def _torrents(trans):
    resp = trans._post({
        "method": "torrent-get",
        "arguments": {"fields": FIELDS},
    })
    return (resp.get("arguments") or {}).get("torrents") or []


def _remove(trans, torrent_hash, why):
    _log("remove torrent %s (%s)" % (str(torrent_hash)[:8], why))
    if DRY_RUN:
        return
    trans._post({
        "method": "torrent-remove",
        "arguments": {"ids": [torrent_hash], "delete-local-data": True},
    })


def main():
    cfg = fs._cfg()
    trans = fs._transmission(cfg)
    media_dir = os.path.realpath(cfg.get("media_dir") or "")
    root_real = os.path.realpath(fs.ROOT)
    try:
        torrents = _torrents(trans)
    except Exception as error:  # noqa: BLE001
        print("cannot list Transmission torrents: %s" % error)
        return 1
    by_hash = {str(t.get("hashString") or "").lower(): t for t in torrents}

    # 1. Old-format (sequential-engine) stream sessions.
    for state in fs._all_states():
        if state.get("savePath"):
            continue  # current TorrServer session - leave it to gc()
        sid = state.get("id") or ""
        torrent_hash = str(state.get("hash") or "")
        _log("purge old stream session %s (%s)" % (sid, state.get("title", "")))
        if not DRY_RUN:
            tr = by_hash.get(torrent_hash.lower())
            if tr:
                ddir = os.path.realpath(tr.get("downloadDir") or "")
                if ddir == root_real or ddir.startswith(root_real + os.sep):
                    _remove(trans, torrent_hash, "sequential temp torrent")
            fs.stop(sid)

    # 2 + 3. Temp torrents and data-less library ghosts.
    kept_files = set()
    for tr in torrents:
        torrent_hash = str(tr.get("hashString") or "")
        ddir = os.path.realpath(tr.get("downloadDir") or "")
        name = tr.get("name") or ""
        if ddir == root_real or ddir.startswith(root_real + os.sep):
            _remove(trans, torrent_hash, "temp-folder torrent: %s" % name)
            continue
        total = int(tr.get("totalSize") or 0)
        downloaded = total - int(tr.get("leftUntilDone") or 0)
        if total > 0 and downloaded < GHOST_MAX_BYTES:
            # Keep only when a real file for it sits in the library.
            has_file = False
            for f in tr.get("files") or []:
                rel = f.get("name") or ""
                if rel and os.path.isfile(os.path.join(ddir, rel)):
                    has_file = True
                    break
            if not has_file:
                _remove(trans, torrent_hash,
                        "ghost torrent with %d bytes downloaded: %s"
                        % (max(0, downloaded), name))
                continue
        for f in tr.get("files") or []:
            if f.get("name"):
                kept_files.add(os.path.basename(f["name"]))
        _log("keep %s (%s downloaded)" % (name[:60], fs._fmt(max(0, downloaded))))

    # 4. Orphaned .part files in the incomplete folder.
    incoming = os.path.join(media_dir, ".incoming") if media_dir else ""
    freed = 0
    if incoming and os.path.isdir(incoming):
        for name in os.listdir(incoming):
            if not name.endswith(".part"):
                continue
            base = name[:-5]
            if base in kept_files:
                continue
            path = os.path.join(incoming, name)
            try:
                size = os.path.getsize(path)
            except OSError:
                continue
            _log("delete orphan partial %s (%s)" % (name[:60], fs._fmt(size)))
            freed += size
            if not DRY_RUN:
                try:
                    os.remove(path)
                except OSError:
                    pass
    print("done%s; orphan partials freed: %s"
          % (" (dry-run)" if DRY_RUN else "", fs._fmt(freed)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
