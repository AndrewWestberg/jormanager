---
name: cardano-protocol-params
description: "Protocol parameters (CLI 12+, Conway & Dijkstra): fetch current/future pparams, understand fees, min-UTxO, execution budgets, ref scripts, and Leios/Peras parameters. Read-only diagnostics."
allowed-tools:
  - Bash(cardano-cli:*)
  - Read
context:
  - "!cardano-cli version 2>&1 | head -5"
---

# cardano-protocol-params

## When to use
- Fetching fresh current (`protocol-parameters`) or next-epoch (`future-pparams`) protocol parameters
- Understanding fee calculation inputs, reference script/input costs, and Dijkstra Leios/Peras parameters
- Debugging min-UTxO, reference script size, or execution budget issues
- Comparing params across networks and eras (`conway` vs `dijkstra`)

## Operating rules (must follow)
- Always fetch fresh params for the target network and active era (`conway` vs `dijkstra`)
- Never assume mainnet params apply to testnets
- Keep `pparams.json` with tx artifacts for reproducibility

## Key parameters explained

### Fee calculation
```
txFeePerByte: 44         # lovelace per byte (minFeeA)
txFeeFixed: 155381       # base fee in lovelace (minFeeB)
```
Formula: `fee = txFeePerByte * txSize + txFeeFixed`

### Min UTxO
```
utxoCostPerByte: 4310    # lovelace per byte of UTxO
```
Minimum ADA required = size of UTxO (including datum) × `utxoCostPerByte`

### Execution units (Plutus)
```
maxTxExecutionUnits:
  steps: 10000000000     # CPU budget
  memory: 10000000       # Memory budget
executionUnitPrices:
  priceSteps: 0.0000721  # lovelace per step
  priceMemory: 0.0577    # lovelace per memory unit
```

### Reference scripts & reference inputs
- **Conway**: `minFeeRefScriptCostPerByte` (e.g., `15` lovelace/byte)
- **Dijkstra additions**:
  - Tiered ref-script fee parameters (`--ref-script-cost-stride`, `--ref-script-cost-multiplier`)
  - Ref-script size caps per tx, per block, and per endorser block (`--max-ref-script-size-per-tx`, `--max-ref-script-size-per-block`, `--max-ref-script-size-per-endorser-block`)
  - Reference-input storage fees (`--ref-inputs-cost-per-datum-byte`, `--ref-inputs-cost-per-multi-asset-byte`)

### Dijkstra Leios, Peras & pool parameters
Protocol parameter groups added in the Dijkstra era (updatable via `cardano-cli dijkstra governance action create-protocol-parameters-update`):
- **Leios**: announcement/vote/diffusion period lengths (ms), voting committee size, quorum stake threshold, max endorser block references size / txs size / execution units / reference script size.
- **Peras**: min candidate block age (slots), healing factor, cert boost, target committee size, bootstrap round, quorum threshold safety margin.
- **Stake pool economics**: minimum pool profit margin (`--min-pool-margin`) and maximum pledge leverage (`--max-pledge-leverage` / `--no-max-pledge-leverage`).

## Workflow

> Replace `conway` with `dijkstra` when targeting a Dijkstra-era network.

### Fetch current & next-epoch parameters
```bash
# Current parameters (Preprod)
cardano-cli conway query protocol-parameters \
  --testnet-magic 1 \
  --out-file pparams-preprod.json

# Current parameters (Mainnet)
cardano-cli conway query protocol-parameters \
  --mainnet \
  --out-file pparams-mainnet.json

# Next-epoch parameters (if a parameter update is ratified)
cardano-cli conway query future-pparams \
  --testnet-magic 1 \
  --out-file future-pparams.json

# Check reference script byte size for specific UTxOs
cardano-cli conway query ref-script-size \
  --testnet-magic 1 \
  --tx-in <ref-utxo>#<index>
```

### Extract key values
```bash
# Using jq
cat pparams.json | jq '{
  minFeeA: .txFeePerByte,
  minFeeB: .txFeeFixed,
  coinsPerUTxOByte: .utxoCostPerByte,
  stakeAddressDeposit: .stakeAddressDeposit,
  stakePoolDeposit: .stakePoolDeposit,
  minFeeRefScriptCostPerByte: .minFeeRefScriptCostPerByte,
  maxTxSize: .maxTxSize,
  maxValSize: .maxValueSize
}'
```

### Calculate min-UTxO for output
```bash
# Approximate: base ~160 bytes + datum size
# For simple ADA-only output: ~1 ADA minimum
# For output with tokens: varies by token count/names
```

## Examples

### Example: Debug "UTxO too small" error
**Problem:** Transaction fails with min-UTxO error

**Response:**
```bash
# 1. Fetch current params
cardano-cli conway query protocol-parameters \
  --testnet-magic 1 \
  --out-file pparams.json

# 2. Check utxoCostPerByte
cat pparams.json | jq .utxoCostPerByte
# Result: 4310

# 3. Estimate min-UTxO for your output
# Simple ADA output: ~160 bytes × 4310 = ~690,000 lovelace
# With inline datum: add datum size × 4310
# With tokens: add ~30 bytes per token

# 4. Solution: increase output amount above minimum
```

### Example: Estimate script execution cost
**Problem:** Need to budget for Plutus script

**Response:**
```bash
# 1. Get execution prices
cat pparams.json | jq '{
  priceSteps: .executionUnitPrices.priceSteps,
  priceMemory: .executionUnitPrices.priceMemory
}'

# 2. If script uses 1M steps and 100K memory:
# Cost = (1000000 × 0.0000721) + (100000 × 0.0577)
# Cost = 72.1 + 5770 = 5842.1 lovelace (~0.006 ADA)

# 3. Add to base tx fee for total
```

## Network magic reference
```
Mainnet:  (no flag, use --mainnet)
Preprod:  --testnet-magic 1
Preview:  --testnet-magic 2
```

## Safety / key handling
- Protocol params are public, no secrets involved
- Always verify you're querying the intended network
- Store pparams with tx artifacts for debugging

## References
- `shared/PRINCIPLES.md`
- [Cardano Protocol Parameters](https://docs.cardano.org)
