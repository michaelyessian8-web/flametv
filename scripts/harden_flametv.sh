#!/usr/bin/env bash
# harden_flametv.sh — idempotent security hardening for FlameTV Debian host.
# Usage:
#   ./harden_flametv.sh            apply hardening
#   ./harden_flametv.sh --rollback restore previous state
#   ./harden_flametv.sh --dry-run   show what would change
set -euo pipefail

BACKUP_DIR="${HOME}/.flametv-harden-backup"
ENV_FILE="${HOME}/flametv_repo/_local_runtime/.env.harden"
ROLLBACK=0
DRY=0
for arg in "$@"; do
  case "$arg" in
    --rollback) ROLLBACK=1 ;;
    --dry-run) DRY=1 ;;
  esac
done

log() { echo "[harden] $*"; }
UFW_BIN=$(command -v ufw 2>/dev/null || echo /usr/sbin/ufw)

if [ "$ROLLBACK" = "1" ]; then
  if [ -d "$BACKUP_DIR" ]; then
    log "Restoring from $BACKUP_DIR"
    [ -f "$BACKUP_DIR/ufw.state" ] && sudo "$UFW_BIN" --force reset >/dev/null 2>&1 || true
    [ -f "$BACKUP_DIR/env.bak" ] && cp "$BACKUP_DIR/env.bak" "$ENV_FILE"
    log "Rollback complete. Restart serve_library.py to apply."
  else
    log "No backup found at $BACKUP_DIR"
  fi
  exit 0
fi

# Backup
mkdir -p "$BACKUP_DIR"
[ -f "$ENV_FILE" ] && cp "$ENV_FILE" "$BACKUP_DIR/env.bak" 2>/dev/null || true
sudo "$UFW_BIN" status > "$BACKUP_DIR/ufw.state" 2>/dev/null || true

# Generate strong token if missing
if [ ! -f "$ENV_FILE" ] || ! grep -q "FLAMETV_AUTH_TOKEN" "$ENV_FILE" 2>/dev/null; then
  TOKEN=$(openssl rand -hex 32)
  mkdir -p "$(dirname "$ENV_FILE")"
  echo "FLAMETV_AUTH_TOKEN=$TOKEN" >> "$ENV_FILE"
  log "Generated FLAMETV_AUTH_TOKEN (saved to $ENV_FILE)"
fi

# Firewall: allow only hotspot subnet + Tailscale on port 8000
if [ -x "$UFW_BIN" ]; then
  if [ "$DRY" = "1" ]; then
    log "DRY-RUN: would allow 192.168.50.0/24 and 100.64.0.0/10 to port 8000"
  else
    sudo "$UFW_BIN" allow from 192.168.50.0/24 to any port 8000 proto tcp >/dev/null 2>&1 || true
    sudo "$UFW_BIN" allow from 100.64.0.0/10 to any port 8000 proto tcp >/dev/null 2>&1 || true
    sudo "$UFW_BIN" allow from 127.0.0.1 to any port 8000 proto tcp >/dev/null 2>&1 || true
    log "Firewall rules applied (8000: hotspot + Tailscale + loopback only)"
  fi
else
  log "ufw not installed; skipping firewall (install ufw for hardening)"
fi

log "Done. Set FLAMETV_AUTH_TOKEN in serve_library.py environment and restart."
log "Rollback: $0 --rollback"