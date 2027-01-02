---
name: cardano-cli-staking-operator
description: "Execute staking & SPO operations (CLI 12+): stake registration, delegation, rewards withdrawal, Dijkstra direct deposits, BLS pool key generation/registration, and Leios committee queries. Manual invoke only."
allowed-tools:
  - Bash(cardano-cli:*)
  - Bash(cat:*)
  - Bash(chmod:*)
  - Bash(jq:*)
  - Read
  - Write
disable-model-invocation: true
user-invocable: true
context:
  - "!cardano-cli version 2>&1 | head -5"
---

# cardano-cli-staking-operator

> **OPERATOR SKILL**: Executes staking and SPO certificate operations that modify on-chain state. Requires explicit human invocation.

## When to use
- When ready to register/deregister a stake key, delegate, withdraw rewards, or submit a Dijkstra direct deposit
- When ready to generate a Dijkstra BLS operational keypair or submit a BLS pool registration certificate
- After reviewing guidance from `cardano-cli-staking`

## Operating rules (must follow)
- Confirm network and active era (`conway` vs `dijkstra`, check via `query tip`) before execution
- Confirm pool ID before delegation or BLS registration
- Verify stake key registration status and fetch `stakeAddressDeposit` before registration/deregistration
- Immediately `chmod 600` any newly generated `.skey` file (including `bls.skey`); NEVER display `.skey` contents
- **REQUIRE explicit confirmation before any certificate or transaction submission**
- Show deposit/fee costs before proceeding

## Pre-flight checklist
```
[ ] Network & active era (conway/dijkstra): ___________
[ ] Stake key files exist and are correct
[ ] Payment key for fees available
[ ] Pool ID verified (for delegation / BLS cert)
[ ] Pool cold key & owner stake key available (for pool/BLS cert)
[ ] Current rewards balance / pool state checked
```

## Execution workflow

> Set `ERA=conway` on Conway-era networks or `ERA=dijkstra` on Dijkstra-era networks.

### Check stake status first
```bash
cardano-cli "$ERA" query stake-address-info \
  --testnet-magic 1 \
  --address "$(cat stake.addr)"
```

### Register stake key (if not registered)
```bash
# Fetch required key registration deposit
DEPOSIT=$(cardano-cli "$ERA" query protocol-parameters --testnet-magic 1 | jq -r '.stakeAddressDeposit')

# Create registration certificate (--key-reg-deposit-amt is required)
cardano-cli "$ERA" stake-address registration-certificate \
  --stake-verification-key-file stake.vkey \
  --key-reg-deposit-amt "$DEPOSIT" \
  --out-file stake-reg.cert

# Build tx with certificate
cardano-cli "$ERA" transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --change-address <payment-addr> \
  --certificate-file stake-reg.cert \
  --out-file tx.unsigned

# Sign with BOTH payment and stake keys
cardano-cli "$ERA" transaction sign \
  --tx-file tx.unsigned \
  --signing-key-file payment.skey \
  --signing-key-file stake.skey \
  --testnet-magic 1 \
  --out-file tx.signed

# Submit (CONFIRM FIRST)
cardano-cli "$ERA" transaction submit \
  --testnet-magic 1 \
  --tx-file tx.signed
```

### Delegate to pool
```bash
# Create delegation certificate
cardano-cli "$ERA" stake-address stake-delegation-certificate \
  --stake-verification-key-file stake.vkey \
  --stake-pool-id <pool-id-bech32> \
  --out-file delegation.cert

# Build, sign (payment + stake), submit
# ... same pattern as registration
```

### Withdraw rewards
```bash
# Check rewards balance first
cardano-cli "$ERA" query stake-address-info \
  --testnet-magic 1 \
  --address "$(cat stake.addr)"

# Build withdrawal tx
cardano-cli "$ERA" transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --withdrawal "$(cat stake.addr)+<reward-amount>" \
  --change-address <payment-addr> \
  --out-file tx.unsigned

# Sign with BOTH keys and submit
```

### Dijkstra / Leios: Register or rotate pool BLS key (Dijkstra only)
```bash
# 1. Generate BLS operational keypair (if not already created)
cardano-cli dijkstra node key-gen-BLS \
  --verification-key-file bls.vkey \
  --signing-key-file bls.skey
chmod 600 bls.skey

# 2. Build BLS pool registration certificate (keeps existing pool params)
# Use 'online' with a running node, or 'offline' with --registration-certificate-file / --pool-state-file
cardano-cli dijkstra stake-pool bls-registration-certificate online \
  --testnet-magic 1 \
  --stake-pool-id <pool-id> \
  --current-params \
  --bls-signing-key-file bls.skey \
  --out-file pool-bls-reg.cert

# 3. Build transaction
cardano-cli dijkstra transaction build \
  --testnet-magic 1 \
  --tx-in <utxo>#<index> \
  --change-address <payment-addr> \
  --certificate-file pool-bls-reg.cert \
  --out-file tx.unsigned

# 4. Sign with payment, pool cold, and owner stake keys
cardano-cli dijkstra transaction sign \
  --tx-file tx.unsigned \
  --signing-key-file payment.skey \
  --signing-key-file cold.skey \
  --signing-key-file stake.skey \
  --testnet-magic 1 \
  --out-file tx.signed

# 5. Submit (CONFIRM FIRST)
cardano-cli dijkstra transaction submit \
  --testnet-magic 1 \
  --tx-file tx.signed

# 6. Verify pool BLS state & Leios voting committees
cardano-cli dijkstra query pool-state \
  --testnet-magic 1 \
  --stake-pool-id <pool-id>

cardano-cli dijkstra query leios-committee \
  --testnet-magic 1
```

## Safety / key handling
- Verify pool ID from multiple sources before delegating
- Double-check reward withdrawal amounts
- Protect `bls.skey` and `cold.skey` with `chmod 600`; prefer offline signing for production pools
- Keep certificates for records
- Registration deposit is refundable on de-registration (`--key-reg-deposit-amt` required)

## References
- `cardano-cli-staking` (guidance skill)
- `shared/PRINCIPLES.md`
