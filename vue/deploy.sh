#!/bin/bash
set -euo pipefail

pushd "$(dirname "$0")" >/dev/null
trap 'popd >/dev/null' EXIT

if ! command -v bun >/dev/null 2>&1; then
  export BUN_INSTALL="${BUN_INSTALL:-$HOME/.bun}"
  if [ -x "$BUN_INSTALL/bin/bun" ]; then
    export PATH="$BUN_INSTALL/bin:$PATH"
  else
    echo "Error: Bun >= 1.4.0 is required and was not found on PATH or at ${BUN_INSTALL}/bin/bun" >&2
    exit 1
  fi
fi

LOCK_STAMP="node_modules/.bun.lock.synced"
if [ ! -d node_modules ] || [ ! -f "$LOCK_STAMP" ] || ! cmp -s bun.lock "$LOCK_STAMP"; then
  bun install --frozen-lockfile
  cp bun.lock "$LOCK_STAMP"
fi

bun run build
