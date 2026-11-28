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

if [ ! -d node_modules ]; then
  bun install --frozen-lockfile
fi

bun run build
