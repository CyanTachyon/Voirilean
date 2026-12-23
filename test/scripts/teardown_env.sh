#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
TEST_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
PURGE=0
if [ "${1:-}" = "--purge-runtime" ]; then
  PURGE=1
fi

echo "[teardown] Stopping any test JVM processes..."
for pidfile in "$TEST_DIR/logs"/*.pid; do
  [ -f "$pidfile" ] || continue
  pid="$(cat "$pidfile" 2>/dev/null || true)"
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
    echo "[teardown] Killing PID $pid ($pidfile)"
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 15); do
      kill -0 "$pid" 2>/dev/null || break
      sleep 0.3
    done
    if kill -0 "$pid" 2>/dev/null; then
      kill -9 "$pid" 2>/dev/null || true
    fi
  fi
  rm -f "$pidfile"
done

echo "[teardown] Stopping Docker Compose PostgreSQL..."
docker compose -f "$TEST_DIR/docker-compose.yml" down --remove-orphans || true

if [ "$PURGE" -eq 1 ]; then
  echo "[teardown] Purging runtime test directories (keeping toolchain cache)..."
  rm -rf "$TEST_DIR/pgdata" \
    "$TEST_DIR/central" \
    "$TEST_DIR/worker-diag" \
    "$TEST_DIR/worker-accept" \
    "$TEST_DIR/worker-badlock" \
    "$TEST_DIR/downloaded-workspace" \
    "$TEST_DIR/tmp-smoke" \
    "$TEST_DIR/unit-work"
fi

echo "[teardown] Done."
