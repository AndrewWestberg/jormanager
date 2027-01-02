#!/usr/bin/env bash
set -euo pipefail

echo "== cardano-cli-doctor =="
echo

if ! command -v cardano-cli >/dev/null 2>&1; then
  echo "ERROR: cardano-cli not found in PATH"
  exit 1
fi

echo "-- version --"
cardano-cli version || true
echo

echo "-- top help --"
cardano-cli --help | sed -n '1,60p' || true
echo

echo "-- era-prefixed probes --"
for era in dijkstra conway latest byron babbage alonzo mary allegra shelley; do
  if cardano-cli "$era" --help >/dev/null 2>&1; then
    echo "SUPPORTED era prefix: $era"
  fi
done
echo

echo "-- dijkstra / leios feature probes --"
for probe in \
  "conway query leios-committee" \
  "dijkstra query leios-committee" \
  "dijkstra node key-gen-BLS" \
  "dijkstra stake-pool bls-registration-certificate" \
  "dijkstra sub-transaction"; do
  # shellcheck disable=SC2086
  if cardano-cli $probe --help >/dev/null 2>&1; then
    echo "SUPPORTED feature: cardano-cli $probe"
  fi
done
echo

echo "-- legacy top-level transaction probe --"
if cardano-cli transaction build --help >/dev/null 2>&1; then
  cardano-cli transaction build --help | sed -n '1,60p' || true
else
  echo "Legacy top-level 'cardano-cli transaction' not present (expected on CLI 12+; use era-prefixed 'conway' or 'dijkstra')."
fi
echo

echo "== done =="
