# cardano-cli-doctor reference

## Quick diagnostic commands (copy/paste)
```bash
cardano-cli version
cardano-cli --help | sed -n '1,60p'
cardano-cli conway --help | sed -n '1,40p' || true
cardano-cli dijkstra --help | sed -n '1,40p' || true
cardano-cli latest --help | sed -n '1,40p' || true
cardano-cli conway query leios-committee --help | sed -n '1,20p' || true
cardano-cli dijkstra node key-gen-BLS --help | sed -n '1,20p' || true
```

## What to look for
- **Era-prefixed support (required in CLI 12.x)**: `cardano-cli conway ...` and `cardano-cli dijkstra ...` return help without error. `latest` currently aliases `conway`.
- **Removed top-level commands in CLI 12.x**: Top-level `cardano-cli transaction ...` and `cardano-cli stake-address ...` are removed; legacy eras (`shelley`..`babbage`) are only under `cardano-cli compatible <era>`.
- **Dijkstra / Leios support**: `cardano-cli dijkstra node key-gen-BLS`, `cardano-cli dijkstra stake-pool bls-registration-certificate`, `cardano-cli dijkstra sub-transaction`, and `cardano-cli <conway|dijkstra> query leios-committee`.

## Recommended styles
**Conway era (`cardano-cli conway ...`):**
```bash
cardano-cli conway query tip --mainnet
cardano-cli conway query protocol-parameters --mainnet --out-file pparams.json
cardano-cli conway transaction build --mainnet ... --out-file tx.unsigned
```

**Dijkstra era (`cardano-cli dijkstra ...`):**
```bash
cardano-cli dijkstra query tip --testnet-magic <MAGIC>
cardano-cli dijkstra query protocol-parameters --testnet-magic <MAGIC> --out-file pparams.json
cardano-cli dijkstra transaction build --testnet-magic <MAGIC> ... --out-file tx.unsigned
```
