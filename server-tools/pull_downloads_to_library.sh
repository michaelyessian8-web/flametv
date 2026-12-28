#!/usr/bin/env bash
# pull_downloads_to_library.sh
# Move fully-downloaded video files from ~/Downloads into the host library
# directory (/media/filth/MOVIES2 by default) so FlameTV's crawler picks them
# up.  Partial downloads (*.part, *.crdownload, *.tmp) are skipped.
#
# Usage:  ./pull_downloads_to_library.sh [--dry-run]
# Env:    DOWNLOADS_DIR  (default: ~/Downloads)
#         LIBRARY_DIR    (default: /media/filth/MOVIES2)

set -euo pipefail

DOWNLOADS_DIR="${DOWNLOADS_DIR:-$HOME/Downloads}"
LIBRARY_DIR="${LIBRARY_DIR:-/media/filth/MOVIES2}"
DRY_RUN=0
[ "${1:-}" = "--dry-run" ] && DRY_RUN=1

VIDEO_EXTS="mp4 mkv avi webm mov flv ts m4v"

moved=0
skipped=0
for ext in $VIDEO_EXTS; do
    while IFS= read -r -d '' f; do
        base=$(basename "$f")
        # skip partial downloads
        case "$base" in
            *.part|*.crdownload|*.tmp|*.download) skipped=$((skipped+1)); continue ;;
        esac
        # skip zero-byte files
        size=$(stat -c%s "$f" 2>/dev/null || echo 0)
        if [ "$size" -eq 0 ]; then
            echo "SKIP (empty): $base"
            skipped=$((skipped+1))
            continue
        fi
        dest="$LIBRARY_DIR/$base"
        if [ -e "$dest" ]; then
            echo "SKIP (already exists): $base"
            skipped=$((skipped+1))
            continue
        fi
        if [ "$DRY_RUN" -eq 1 ]; then
            echo "DRY-RUN would move: $base  (${size} bytes)"
        else
            mv "$f" "$dest"
            echo "MOVED: $base  (${size} bytes)"
            moved=$((moved+1))
        fi
    done < <(find "$DOWNLOADS_DIR" -maxdepth 1 -type f -iname "*.$ext" -print0)
done

echo ""
echo "Done. Moved: $moved, Skipped: $skipped"
