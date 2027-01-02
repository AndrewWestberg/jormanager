---
name: cardano-cli-staking
description: "Staking & SPO guidance (CLI 12+): stake key registration, delegation, rewards, Dijkstra direct deposits, BLS pool keys, and Leios committee queries. Templates only—use operator skill to execute."
allowed-tools:
  - Read
user-invocable: true
---

# cardano-cli-staking

> **This is a guidance skill.** Provides templates and explanations. For execution, use `cardano-cli-staking-operator`.

## When to use
- Learning stake key registration, delegation, rewards withdrawal, and Dijkstra direct deposits
- Generating Dijkstra BLS operational keys and stake pool BLS registration certificates
- Querying pool state (`blsKey.registeredIn`) and Leios voting committees
- Getting command templates for staking and SPO certificate operations

## Operating rules (must follow)
- Confirm network and active era (`conway` vs `dijkstra`) before providing commands
- Never execute—only provide templates
- Always include `--key-reg-deposit-amt` (fetched from `query protocol-parameters` → `.stakeAddressDeposit`) on stake registration/deregistration certificates
- Include deposit/fee information and remind users to `chmod 600` any generated `.skey` files (including `bls.skey`)
- Verify pool ID from multiple sources

## Key concepts

### Era prefixes (`cardano-cli 12.0.0.0+`)
- Top-level `cardano-cli stake-address` and `cardano-cli transaction` were removed in CLI 12.x; always use an era prefix (`conway` or `dijkstra`).
- Use `conway` on Conway-era networks and `dijkstra` on Dijkstra-era networks.
- **Dijkstra-only**: `dijkstra node key-gen-BLS`, `dijkstra stake-pool bls-registration-certificate`, mandatory `--bls-signing-key-file` on `dijkstra stake-pool registration-certificate`, `--direct-deposit`, and `--account-balance-interval`.
- **Both Conway and Dijkstra**: `query leios-committee`.

### Stake addresses vs payment addresses
- **Payment address**: Holds funds, used for spending
- **Stake address**: Controls delegation, receives rewards
- **Base address**: Combines both (most common)

### Deposits
- Stake key registration: check `stakeAddressDeposit` in protocol parameters (typically 2,000,000 lovelace / 2 ADA, refundable)
- Pool registration: check `stakePoolDeposit` in protocol parameters (typically 500,000,000 lovelace / 500 ADA, refundable)

## Workflow templates

> Replace `conway` with `dijkstra` when targeting a Dijkstra-era network.

### Check stake status
```bash
# Derive stake address
cardano-cli conway stake-address build \
  --stake-verification-key-file stake.vkey \
  --testnet-magic 1 \
  --out-file stake.addr

# Query status
cardano-cli conway query stake-address-info \
  --testnet-magic 1 \
  --address "$(cat stake.addr)"
```

### Register stake key
```bash
# 0. Check required deposit from protocol parameters
DEPOSIT=$(cardano-cli conway query protocol-parameters --testnet-magic 1 | jq -r '.stakeAddressDeposit')

# 1. Create registration certificate (--key-reg-deposit-amt is required)
cardano-cli conway stake-address registration-certificate \
  --stake-verification-key-file stake.vkey \
  --key-reg-deposit-amt "$DEPOSIT" \
  --out-file stake-reg.cert

# 2. Build transaction with certificate
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --change-address <payment-addr> \
  --certificate-file stake-reg.cert \
  --out-file tx.unsigned

# 3. Sign with BOTH keys
cardano-cli conway transaction sign \
  --tx-file tx.unsigned \
  --signing-key-file payment.skey \
  --signing-key-file stake.skey \
  --testnet-magic 1 \
  --out-file tx.signed

# 4. Submit
cardano-cli conway transaction submit \
  --testnet-magic 1 \
  --tx-file tx.signed
```

### Delegate to pool
```bash
# 1. Create delegation certificate
cardano-cli conway stake-address stake-delegation-certificate \
  --stake-verification-key-file stake.vkey \
  --stake-pool-id pool1... \
  --out-file delegation.cert

# 2. Build, sign (both keys), submit
# Same pattern as registration
```

### Withdraw rewards
```bash
# 1. Check rewards balance
cardano-cli conway query stake-address-info \
  --testnet-magic 1 \
  --address "$(cat stake.addr)"

# 2. Build withdrawal tx
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --withdrawal "$(cat stake.addr)+<reward-lovelace>" \
  --change-address <payment-addr> \
  --out-file tx.unsigned

# 3. Sign with BOTH keys, submit
```

### De-register stake key (get deposit back)
```bash
DEPOSIT=$(cardano-cli conway query protocol-parameters --testnet-magic 1 | jq -r '.stakeAddressDeposit')

cardano-cli conway stake-address deregistration-certificate \
  --stake-verification-key-file stake.vkey \
  --key-reg-deposit-amt "$DEPOSIT" \
  --out-file stake-dereg.cert

# Build tx with certificate, sign (both keys), submit
```

### Direct deposit & account balance assertions (Dijkstra only)
```bash
# Deposit ADA directly into a registered stake account (and optionally guard balance)
cardano-cli dijkstra transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --direct-deposit "$(cat stake.addr)+<lovelace>" \
  --account-balance-interval "$(cat stake.addr)>=0" \
  --change-address <payment-addr> \
  --out-file tx.unsigned
```
> Quote `--account-balance-interval` / `--starting-account-balance-interval` arguments (e.g. `'stake_test1...>=100,<200'`) so the shell does not interpret `<` or `>`.

## Dijkstra / Leios SPO & BLS Operations

### Generate a node BLS operational key pair (Dijkstra only)
```bash
cardano-cli dijkstra node key-gen-BLS \
  --verification-key-file bls.vkey \
  --signing-key-file bls.skey

chmod 600 bls.skey
```

### Update an existing pool's BLS key (Dijkstra only)
Keeps the pool's existing parameters and replaces only its BLS key and proof of possession.

```bash
# Option A: Online (fetches pool parameters from running node)
# Use --current-params (active) or --pending-params (pending update)
cardano-cli dijkstra stake-pool bls-registration-certificate online \
  --testnet-magic 1 \
  --stake-pool-id <pool-id> \
  --current-params \
  --bls-signing-key-file bls.skey \
  --out-file pool-bls-reg.cert

# Option B: Offline (from an existing stake pool registration certificate)
cardano-cli dijkstra stake-pool bls-registration-certificate offline \
  --registration-certificate-file pool.cert \
  --bls-signing-key-file bls.skey \
  --out-file pool-bls-reg.cert

# Option C: Offline (from query pool-state JSON; --current-params requires network flag)
cardano-cli dijkstra stake-pool bls-registration-certificate offline \
  --pool-state-file pool-state.json \
  --stake-pool-id <pool-id> \
  --current-params \
  --testnet-magic 1 \
  --bls-signing-key-file bls.skey \
  --out-file pool-bls-reg.cert
```
> Submit `pool-bls-reg.cert` with `cardano-cli dijkstra transaction build --certificate-file pool-bls-reg.cert ...`, signed by payment, pool cold (`cold.skey`), and pool owner stake key(s).

### Full stake pool registration certificate in Dijkstra
In the Dijkstra era, `stake-pool registration-certificate` **requires** `--bls-signing-key-file`:
```bash
cardano-cli dijkstra stake-pool registration-certificate \
  --cold-verification-key-file cold.vkey \
  --vrf-verification-key-file vrf.vkey \
  --bls-signing-key-file bls.skey \
  --pool-pledge <lovelace> \
  --pool-cost <lovelace> \
  --pool-margin <rational> \
  --pool-reward-account-verification-key-file stake.vkey \
  --pool-owner-stake-verification-key-file stake.vkey \
  --single-host-pool-relay <relay-dns> \
  --pool-relay-port <port> \
  --testnet-magic 1 \
  --out-file pool-reg.cert
```

### Query pool BLS status & Leios voting committees
```bash
# Check pool state (in Dijkstra, inspect blsKey.registeredIn for effective epoch)
cardano-cli dijkstra query pool-state \
  --testnet-magic 1 \
  --stake-pool-id <pool-id>

# Query current and next epoch Leios voting committees (valid in conway and dijkstra)
cardano-cli dijkstra query leios-committee \
  --testnet-magic 1
```

## Examples

### Example: Delegate to a pool
**User request:** "Delegate my stake to pool1abc..."

**Response:**
```bash
# === Delegate to Pool ===

POOL_ID="pool1abc..."
STAKE_VKEY="stake.vkey"
PAYMENT_ADDR=$(cat base.addr)

# 1. Verify pool exists
cardano-cli conway query stake-pools --testnet-magic 1 | grep "$POOL_ID"

# 2. Create delegation certificate
cardano-cli conway stake-address stake-delegation-certificate \
  --stake-verification-key-file "$STAKE_VKEY" \
  --stake-pool-id "$POOL_ID" \
  --out-file delegation.cert

# 3. Build transaction
cardano-cli conway transaction build \
  --testnet-magic 1 \
  --tx-in <your-utxo>#0 \
  --change-address "$PAYMENT_ADDR" \
  --certificate-file delegation.cert \
  --out-file tx.unsigned

# 4. Sign with both keys
cardano-cli conway transaction sign \
  --tx-file tx.unsigned \
  --signing-key-file payment.skey \
  --signing-key-file stake.skey \
  --testnet-magic 1 \
  --out-file tx.signed

# 5. Submit (use operator skill)
# Delegation takes effect at next epoch boundary
```

## Safety / key handling
- Verify pool ID from multiple sources (adapools, cexplorer)
- Protect `bls.skey` and `cold.skey` with `chmod 600` (prefer offline cert creation for production pools)
- Staking never risks your principal
- Delegation can be changed anytime
- Rewards accumulate until withdrawn

## References
- `shared/PRINCIPLES.md`
- `cardano-cli-staking-operator` (for execution)
