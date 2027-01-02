---
name: cardano-cli-transactions
description: "Transaction guidance (CLI 12+): Conway & Dijkstra build/sign/submit patterns, sub-transactions, direct deposits, and balance intervals. Provides templates (no execution). Use operator skill to execute."
allowed-tools:
  - Read
user-invocable: true
context:
  - "!cardano-cli version 2>&1 | head -5"
---

# cardano-cli-transactions

> **This is a guidance skill.** Provides templates and explanations. For execution, use `cardano-cli-transactions-operator`.

## When to use
- Learning transaction building patterns in Conway and Dijkstra eras
- Understanding UTxO selection, change, direct deposits, and Dijkstra sub-transactions
- Getting command templates for various tx types

## Operating rules (must follow)
- Confirm network (mainnet/preprod/preview) and active era (`conway` vs `dijkstra`) before providing commands
- Always use era-prefixed commands (`cardano-cli conway ...` or `cardano-cli dijkstra ...`); top-level `cardano-cli transaction` was removed in CLI 12.x
- Never execute—only provide templates
- Always include fee handling and change
- Include verification steps (`transaction txid` outputs JSON by default in CLI 12+; pass `--output-text` for raw hex)

## Workflow templates

> Replace `conway` with `dijkstra` when targeting a Dijkstra-era network.

### Simple ADA transfer
```bash
# 1. Query sender UTxOs
cardano-cli conway query utxo \
  --address <sender-addr> \
  --testnet-magic 1

# 2. Get protocol parameters
cardano-cli conway query protocol-parameters \
  --testnet-magic 1 \
  --out-file pparams.json

# 3. Build transaction
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <utxo-hash>#<index> \
  --tx-out <recipient>+<amount-lovelace> \
  --change-address <sender-addr> \
  --out-file tx.unsigned

# 4. Sign
cardano-cli conway transaction sign \
  --tx-file tx.unsigned \
  --signing-key-file payment.skey \
  --testnet-magic 1 \
  --out-file tx.signed

# 5. Inspect (optional) & submit
cardano-cli debug transaction view --tx-file tx.signed
cardano-cli conway transaction submit \
  --testnet-magic 1 \
  --tx-file tx.signed

# 6. Verify (defaults to JSON; add --output-text for raw tx hash)
cardano-cli conway transaction txid --tx-file tx.signed --output-text
```

### Multi-output transaction
```bash
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --tx-out <addr1>+<amount1> \
  --tx-out <addr2>+<amount2> \
  --tx-out <addr3>+<amount3> \
  --change-address <sender> \
  --out-file tx.unsigned
```

### With native tokens
```bash
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --tx-out "<recipient>+<lovelace>+<amount> <policy-id>.<asset-name>" \
  --change-address <sender> \
  --out-file tx.unsigned
```

### With metadata
```bash
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --tx-out <recipient>+<amount> \
  --change-address <sender> \
  --metadata-json-file metadata.json \
  --out-file tx.unsigned
```

### Direct deposit & account balance intervals (Dijkstra only)
```bash
cardano-cli dijkstra transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --direct-deposit "<stake-addr>+<lovelace>" \
  --starting-account-balance-interval '<stake-addr>>=0' \
  --account-balance-interval '<stake-addr>>=0' \
  --change-address <sender> \
  --out-file tx.unsigned
```
> Quote interval expressions (`=N`, `>=L`, `<U`, `>=L,<U`) so the shell does not treat `<` or `>` as redirections.

### Sub-transactions (Dijkstra only)
Sub-transactions are built and signed independently, then embedded in a top-level Dijkstra transaction via `--signed-sub-tx-file`:
```bash
# 1. Build unsigned sub-transaction
cardano-cli dijkstra sub-transaction build-raw \
  --tx-in <sub-utxo>#<index> \
  --tx-out <recipient>+<amount> \
  --out-file sub.unsigned

# 2. Sign sub-transaction (or use `sub-transaction witness` + `sub-transaction assemble`)
cardano-cli dijkstra sub-transaction sign \
  --sub-tx-file sub.unsigned \
  --signing-key-file sub-payment.skey \
  --out-file sub.signed

# 3. Inspect sub-transaction ID (optional)
cardano-cli dijkstra sub-transaction txid --signed-sub-tx-file sub.signed --output-text

# 4. Embed signed sub-transaction in a top-level Dijkstra transaction
cardano-cli dijkstra transaction build \
  --testnet-magic 1 \
  --tx-in <fee-utxo>#<index> \
  --signed-sub-tx-file sub.signed \
  --change-address <fee-payer-addr> \
  --out-file tx.unsigned
```

## Examples

### Example: Send 10 ADA on preprod
**User request:** "Send 10 ADA to addr_test1qz..."

**Response:**
```bash
# === Send 10 ADA on Preprod ===

# Setup
SENDER_ADDR="addr_test1..."
RECIPIENT="addr_test1qz..."
AMOUNT=10000000  # 10 ADA in lovelace

# 1. Query UTxOs
cardano-cli conway query utxo \
  --address "$SENDER_ADDR" \
  --testnet-magic 1

# 2. Build (using first UTxO with sufficient funds)
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <paste-utxo-here>#0 \
  --tx-out "$RECIPIENT+$AMOUNT" \
  --change-address "$SENDER_ADDR" \
  --out-file tx.unsigned

# 3. Sign
cardano-cli conway transaction sign \
  --tx-file tx.unsigned \
  --signing-key-file payment.skey \
  --testnet-magic 1 \
  --out-file tx.signed

# 4. Submit (use operator skill or run manually)
# cardano-cli conway transaction submit --testnet-magic 1 --tx-file tx.signed
```

## Tx bundle folder structure
```
tx-20240115-143022/
├── pparams.json       # Protocol parameters used
├── tx.unsigned        # Unsigned transaction
├── tx.signed          # Signed transaction
├── utxos.json         # Input UTxOs at build time
└── commands.log       # Commands executed
```

## Safety / key handling
- Never expose signing keys
- Verify recipient address carefully
- On mainnet: small test transfer first
- Keep tx bundle for audit trail

## References
- `shared/PRINCIPLES.md`
- `cardano-cli-transactions-operator` (for execution)
