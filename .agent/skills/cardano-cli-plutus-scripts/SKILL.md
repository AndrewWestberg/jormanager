---
name: cardano-cli-plutus-scripts
description: "Plutus script guidance (CLI 12+): datums, redeemers, collateral, reference scripts, Plutus V4 & Dijkstra guards, script cost calculation. Templates only—use operator to execute."
allowed-tools:
  - Read
user-invocable: true
---

# cardano-cli-plutus-scripts

> **This is a guidance skill.** Provides templates and explanations. For execution, use `cardano-cli-plutus-scripts-operator`.

## When to use
- Learning Plutus script transaction patterns (V2, V3, and Dijkstra V4)
- Understanding datums, redeemers, collateral, reference scripts, and Dijkstra guard scripts
- Calculating Plutus script execution costs (online or offline)
- Getting templates for script interactions

## Operating rules (must follow)
- Confirm network, active era (`conway` vs `dijkstra`), and script version (V2/V3/V4)
- Never execute—only provide templates
- Always include collateral handling
- Use fresh protocol parameters
- Always use era-prefixed commands (`cardano-cli conway ...` or `cardano-cli dijkstra ...`); top-level `cardano-cli transaction` was removed in CLI 12.x

## Key concepts

### Script versions
- **V1** (Alonzo): Legacy, limited features
- **V2** (Babbage): Reference scripts, inline datums
- **V3** (Conway): Governance, simplified interface
- **V4** (Dijkstra): Guard scripts, sub-transactions, `--{spending,mint,certificate,withdrawal,vote,proposal,guard}-plutus-script-v4` reference flags (note: `--script-valid` / `--script-invalid` are Conway-only and removed in Dijkstra)

### Datum handling
- **Inline datum**: Stored on-chain with UTxO
- **Datum hash**: Only hash on-chain, provide full datum when spending
- **No datum**: Supported for V3/V4 scripts

### Collateral
- Required for all Plutus script transactions
- Must be ADA-only UTxO
- Forfeit if script fails unexpectedly
- Typically 1-5 ADA sufficient

## Workflow templates

> Replace `conway` with `dijkstra` when targeting a Dijkstra-era network.

### Lock funds at script address
```bash
# 1. Derive script address
cardano-cli conway address build \
  --payment-script-file script.plutus \
  --testnet-magic 1 \
  --out-file script.addr

# 2. Create datum file
echo '{"constructor": 0, "fields": []}' > datum.json

# 3. Lock with inline datum
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --tx-out "$(cat script.addr)+5000000" \
  --tx-out-inline-datum-file datum.json \
  --change-address <payment-addr> \
  --out-file tx.unsigned

# Sign and submit
```

### Spend from script
```bash
# 1. Create redeemer
echo '{"constructor": 0, "fields": []}' > redeemer.json

# 2. Build script spend
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <script-utxo>#<index> \
  --tx-in-script-file script.plutus \
  --tx-in-inline-datum-present \
  --tx-in-redeemer-file redeemer.json \
  --tx-in-collateral <collateral-utxo>#<index> \
  --tx-out <recipient>+<amount> \
  --change-address <payment-addr> \
  --out-file tx.unsigned

# Sign (with collateral key) and submit
```

### With reference script (V2 / V3 / Dijkstra V4)
```bash
# Optional: check reference script size (bytes) for fee budgeting
cardano-cli conway query ref-script-size \
  --testnet-magic 1 \
  --tx-in <ref-script-utxo>#<index>

# Script already on-chain at reference UTxO
# Use --spending-plutus-script-v2, --spending-plutus-script-v3,
# or (Dijkstra era only) --spending-plutus-script-v4
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <script-utxo>#<index> \
  --spending-tx-in-reference <ref-script-utxo>#<index> \
  --spending-plutus-script-v3 \
  --spending-reference-tx-in-inline-datum-present \
  --spending-reference-tx-in-redeemer-file redeemer.json \
  --tx-in-collateral <collateral>#<index> \
  --tx-out <recipient>+<amount> \
  --change-address <payment-addr> \
  --out-file tx.unsigned
```

### Guard scripts (Dijkstra era + Plutus V4 only)
```bash
# Inline Plutus V4 guard script
cardano-cli dijkstra transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --guard-script-file guard.plutus \
  --guard-redeemer-file redeemer.json \
  --tx-in-collateral <collateral>#<index> \
  --tx-out <recipient>+<amount> \
  --change-address <payment-addr> \
  --out-file tx.unsigned

# Reference Plutus V4 guard script
cardano-cli dijkstra transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --guard-tx-in-reference <ref-script-utxo>#<index> \
  --guard-plutus-script-v4 \
  --guard-script-hash <script-hash> \
  --guard-redeemer-file redeemer.json \
  --tx-in-collateral <collateral>#<index> \
  --tx-out <recipient>+<amount> \
  --change-address <payment-addr> \
  --out-file tx.unsigned
```
> For native reference guard scripts, use `--simple-guard-script-tx-in-reference <ref-utxo>#<index> --guard-script-hash <hash>` (no redeemer or collateral needed).

## Examples

### Example: Simple validator spend
**User request:** "Spend from my always-succeeds script"

**Response:**
```bash
# === Spend from Always-Succeeds Script ===

SCRIPT_ADDR=$(cat script.addr)
PAYMENT_ADDR=$(cat base.addr)

# 1. Query script UTxO
cardano-cli conway query utxo \
  --address "$SCRIPT_ADDR" \
  --testnet-magic 1
# Note the UTxO hash and index

# 2. Query payment UTxOs (for collateral)
cardano-cli conway query utxo \
  --address "$PAYMENT_ADDR" \
  --testnet-magic 1
# Select ADA-only UTxO for collateral

# 3. Create redeemer (for always-succeeds, can be unit)
echo '{"constructor": 0, "fields": []}' > redeemer.json

# 4. Build transaction
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <script-utxo>#0 \
  --tx-in-script-file always-succeeds.plutus \
  --tx-in-inline-datum-present \
  --tx-in-redeemer-file redeemer.json \
  --tx-in-collateral <collateral-utxo>#0 \
  --tx-out "$PAYMENT_ADDR+4500000" \
  --change-address "$PAYMENT_ADDR" \
  --out-file tx.unsigned

# 5. Sign and submit (use operator skill)
```

## Debugging

### Calculate execution costs (CLI 12+ command)
`transaction build --calculate-plutus-script-cost` is deprecated in CLI 12.x; use `transaction calculate-plutus-script-cost` instead:

```bash
# Online (queries running node for UTxOs, era history, and pparams)
cardano-cli conway transaction calculate-plutus-script-cost online \
  --testnet-magic 1 \
  --tx-file tx.signed \
  --out-file costs.json

# Offline (no node connection required)
cardano-cli conway transaction calculate-plutus-script-cost offline \
  --genesis-file byron-genesis.json \
  --era-history-file era-history.json \
  --utxo-file utxos.json \
  --protocol-params-file pparams.json \
  --tx-file tx.signed \
  --out-file costs.json

cat costs.json | jq .
```

### Common failures
- **ExUnitsTooBig**: Script exceeds execution budget
- **CollateralNotFound**: Missing or invalid collateral
- **DatumMismatch**: Provided datum doesn't match hash
- **ScriptFailure**: Validator returned False

## Safety / key handling
- Test scripts on preprod/preview first
- Use minimal collateral
- Datum/redeemer are public—no secrets
- Verify script hash after rebuilds

## References
- `shared/PRINCIPLES.md`
- `cardano-cli-plutus-scripts-operator` (for execution)
- `aiken-smart-contracts` (for writing validators)
