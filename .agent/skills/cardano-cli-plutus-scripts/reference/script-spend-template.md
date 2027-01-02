# Script spend template (`cardano-cli 12.0.0.0+`)

> Set `ERA=conway` on Conway-era networks or `ERA=dijkstra` on Dijkstra-era networks (required for Plutus V4 and guard scripts). Top-level `cardano-cli transaction` was removed in CLI 12.x.

```bash
export ERA=conway   # or dijkstra
export MAGIC=<MAGIC>
export CHANGE_ADDR=$(cat wallets/alice/base.addr)
export SCRIPT_UTXO=<SCRIPT_TXHASH#IX>
export COLLATERAL_UTXO=<COLLATERAL_TXHASH#IX>

cardano-cli "$ERA" query protocol-parameters \
  --testnet-magic "$MAGIC" \
  --out-file pparams.json

cardano-cli "$ERA" transaction build \
  --testnet-magic "$MAGIC" \
  --tx-in "$SCRIPT_UTXO" \
  --tx-in-script-file validator.plutus \
  --tx-in-inline-datum-present \
  --tx-in-redeemer-file redeemer.json \
  --tx-in-collateral "$COLLATERAL_UTXO" \
  --change-address "$CHANGE_ADDR" \
  --tx-out "<RECIPIENT_ADDR>+<LOVELACE>" \
  --out-file tx.body

cardano-cli "$ERA" transaction sign \
  --testnet-magic "$MAGIC" \
  --tx-body-file tx.body \
  --signing-key-file wallets/alice/payment.skey \
  --out-file tx.signed

# Optional: inspect Plutus execution costs before submit
cardano-cli "$ERA" transaction calculate-plutus-script-cost online \
  --testnet-magic "$MAGIC" \
  --tx-file tx.signed \
  --out-file costs.json

cardano-cli "$ERA" transaction submit \
  --testnet-magic "$MAGIC" \
  --tx-file tx.signed
```
