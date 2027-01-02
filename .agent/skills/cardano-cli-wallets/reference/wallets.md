# Wallet creation + common commands (`cardano-cli 12.0.0.0+`)

> Set `ERA=conway` on Conway-era networks or `ERA=dijkstra` on Dijkstra-era networks. Top-level `cardano-cli stake-address` was removed in CLI 12.x.

## Network flags
- Mainnet: `--mainnet`
- Testnet: `--testnet-magic <MAGIC>`

## Key generation (examples)
```bash
export ERA=conway   # or dijkstra
mkdir -p wallets/alice && cd wallets/alice

# Payment keys
cardano-cli "$ERA" address key-gen \
  --verification-key-file payment.vkey \
  --signing-key-file payment.skey

# Stake keys
cardano-cli "$ERA" stake-address key-gen \
  --verification-key-file stake.vkey \
  --signing-key-file stake.skey

chmod 600 *.skey

# Base address (payment + stake)
cardano-cli "$ERA" address build \
  --payment-verification-key-file payment.vkey \
  --stake-verification-key-file stake.vkey \
  --out-file base.addr \
  --testnet-magic <MAGIC>

# Enterprise address (payment only)
cardano-cli "$ERA" address build \
  --payment-verification-key-file payment.vkey \
  --out-file enterprise.addr \
  --testnet-magic <MAGIC>
```

## Query UTxOs
```bash
cardano-cli "$ERA" query utxo \
  --address "$(cat base.addr)" \
  --testnet-magic <MAGIC>
```
