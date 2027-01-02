# Staking & SPO templates (`cardano-cli 12.0.0.0+`)

> Replace `ERA=conway` with `ERA=dijkstra` on Dijkstra-era networks. Top-level `stake-address` and `transaction` commands were removed in CLI 12.x.

## Build stake address
```bash
export ERA=conway   # or dijkstra
cardano-cli "$ERA" stake-address build \
  --stake-verification-key-file stake.vkey \
  --out-file stake.addr \
  --testnet-magic <MAGIC>
```

## Query stake address info & Leios committee
```bash
cardano-cli "$ERA" query stake-address-info \
  --address "$(cat stake.addr)" \
  --testnet-magic <MAGIC>

# Leios voting committees (current & next epoch; valid in conway and dijkstra)
cardano-cli "$ERA" query leios-committee \
  --testnet-magic <MAGIC>
```

## Create stake certificates
```bash
# Fetch required key registration deposit
DEPOSIT=$(cardano-cli "$ERA" query protocol-parameters --testnet-magic <MAGIC> | jq -r '.stakeAddressDeposit')

# Register (--key-reg-deposit-amt is required)
cardano-cli "$ERA" stake-address registration-certificate \
  --stake-verification-key-file stake.vkey \
  --key-reg-deposit-amt "$DEPOSIT" \
  --out-file stake.reg.cert

# Delegate
cardano-cli "$ERA" stake-address stake-delegation-certificate \
  --stake-verification-key-file stake.vkey \
  --stake-pool-id <POOL_ID> \
  --out-file stake.deleg.cert

# Deregister (--key-reg-deposit-amt is required)
cardano-cli "$ERA" stake-address deregistration-certificate \
  --stake-verification-key-file stake.vkey \
  --key-reg-deposit-amt "$DEPOSIT" \
  --out-file stake.dereg.cert
```

## Dijkstra BLS pool key & certificate update (Dijkstra only)
```bash
# Generate BLS operational keypair
cardano-cli dijkstra node key-gen-BLS \
  --verification-key-file bls.vkey \
  --signing-key-file bls.skey
chmod 600 bls.skey

# Update pool BLS key online (preserves existing pool params)
cardano-cli dijkstra stake-pool bls-registration-certificate online \
  --testnet-magic <MAGIC> \
  --stake-pool-id <POOL_ID> \
  --current-params \
  --bls-signing-key-file bls.skey \
  --out-file pool-bls.cert

# Inspect pool state (blsKey.registeredIn shows effective epoch)
cardano-cli dijkstra query pool-state \
  --testnet-magic <MAGIC> \
  --stake-pool-id <POOL_ID>
```

> Transactions that include certificates are built/signed/submitted like standard txs, adding `--certificate-file ...`.
