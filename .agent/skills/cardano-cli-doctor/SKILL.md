---
name: cardano-cli-doctor
description: "Diagnose cardano-cli: version, era-prefixed (conway/dijkstra/latest) vs legacy syntax, Dijkstra/Leios capabilities, network flags. Produces compatibility report."
allowed-tools:
  - Bash(cardano-cli:*)
  - Bash(which:*)
  - Read
context:
  - "!cardano-cli version 2>&1 | head -10"
  - "!cardano-cli --help 2>&1 | head -40"
  - "!cardano-cli conway --help 2>&1 | head -20"
  - "!cardano-cli dijkstra --help 2>&1 | head -20"
  - "!cardano-cli latest --help 2>&1 | head -20"
---

# cardano-cli-doctor

## When to use
- Before generating CLI workflows to detect correct command style (`conway` / `dijkstra` era-prefixed vs legacy)
- When checking whether Dijkstra/Leios commands (`dijkstra`, `query leios-committee`, `node key-gen-BLS`, `sub-transaction`) are supported
- When debugging CLI flag errors or version mismatches
- When setting up a new environment

## Operating rules (must follow)
- Never ask for or log secret key contents
- Prefer **read-only** diagnostics (`--help`, `version`, `query tip`)
- If air-gapped machine, avoid network commands unless explicitly requested
- Output a **Compat Report** with recommended command style

## Workflow
1) Collect environment facts (auto-injected via context)
   - CLI version (e.g., `12.0.0.0`)
   - Available era-prefixed commands (`conway`, `dijkstra`, `latest`)
   - Note: In `cardano-cli 12.x`, `latest` aliases `conway`, top-level `transaction` and `stake-address` commands are removed, and older eras (`shelley`..`babbage`) live only under `compatible` for testing
   - Dijkstra/Leios feature probes (`dijkstra node key-gen-BLS`, `dijkstra sub-transaction`, `conway query leios-committee`)

2) Decide command style
   - `cardano-cli conway --help` and `cardano-cli dijkstra --help` work → **era-prefixed required (CLI 12+)**
     - Use `cardano-cli conway ...` when the target network is in the Conway era
     - Use `cardano-cli dijkstra ...` when the target network is in the Dijkstra era, or for Dijkstra-only commands (`node key-gen-BLS`, `stake-pool bls-registration-certificate`, `sub-transaction`, Plutus V4, guards, direct deposits)
   - Legacy top-level `cardano-cli transaction build --help` with `--babbage-era` → **legacy flags (CLI 8.x)**
   - Both exist → prefer **era-prefixed**

3) Network sanity (optional, if socket available)
   - `cardano-cli conway query tip --mainnet` or `--testnet-magic <N>` (also reports the chain's active `era`)
   - Detect: missing socket, wrong magic, active era (`Conway` vs `Dijkstra`), sync status

4) Produce Compat Report
   ```
   CLI Version: X.Y.Z.W
   Era-prefixed: ✓ conway, dijkstra, latest (Conway)
   Dijkstra/Leios: ✓ query leios-committee, node key-gen-BLS, sub-transaction
   Legacy top-level transaction: ✗ removed in 12.x
   Recommended: era-prefixed (cardano-cli conway ... or cardano-cli dijkstra ...)
   Network: --testnet-magic 1 (preprod)
   ```

## Examples

### Example 1: Modern CLI 12.x (Conway + Dijkstra)
**Input:** User has `cardano-cli 12.0.0.0`

**Output:**
```
=== Cardano CLI Compatibility Report ===

CLI Version: 12.0.0.0
Git Rev: 71c14c66...

Supported Commands:
  ✓ cardano-cli conway --help (active Conway-era networks)
  ✓ cardano-cli dijkstra --help (Dijkstra-era networks, BLS, sub-tx, Plutus V4)
  ✓ cardano-cli latest --help (aliases Conway)
  ✓ cardano-cli <conway|dijkstra> query leios-committee
  ✗ Legacy top-level `transaction` / `stake-address` removed

Recommended Style: ERA-PREFIXED (required)
  cardano-cli conway transaction build ...     # Conway-era networks
  cardano-cli dijkstra transaction build ...   # Dijkstra-era networks
  cardano-cli conway query tip ...             # Check active chain era

Network Flags:
  Mainnet: --mainnet
  Preprod: --testnet-magic 1
  Preview: --testnet-magic 2
```

### Example 2: Legacy CLI
**Input:** User has `cardano-cli 8.x`

**Output:**
```
=== Cardano CLI Compatibility Report ===

CLI Version: 8.24.0.0

Supported Commands:
  ✗ Era-prefixed not available

Legacy Flags Detected:
  ✓ --babbage-era
  ✓ --alonzo-era

Recommended Style: LEGACY FLAGS
  cardano-cli transaction build --babbage-era ...
```

## Safety / key handling
- Avoid commands that print or touch `.skey` files
- Recommend `chmod 600 *.skey` for real funds
- Prefer offline keygen for mainnet

## References
- `shared/PRINCIPLES.md` (repo)
- [Cardano CLI documentation](https://github.com/IntersectMBO/cardano-cli)
