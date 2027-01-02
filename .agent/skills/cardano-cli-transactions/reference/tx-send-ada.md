# Send ADA (standard tx) — template (`cardano-cli 12.0.0.0+`)

> Set `ERA=conway` on Conway-era networks or `ERA=dijkstra` on Dijkstra-era networks. Top-level `cardano-cli transaction` was removed in CLI 12.x.

## Online build flow (`transaction build`)
```bash
export ERA=conway   # or dijkstra
export MAGIC=<MAGIC>
export FROM_ADDR=$(cat wallets/alice/base.addr)
export TO_ADDR=<RECIPIENT_ADDR>
export AMOUNT=2000000   # 2 ADA in lovelace

cardano-cli "$ERA" query utxo \
  --address "$FROM_ADDR" \
  --testnet-magic "$MAGIC"

cardano-cli "$ERA" query protocol-parameters \
  --testnet-magic "$MAGIC" \
  --out-file pparams.json

cardano-cli "$ERA" transaction build \
  --testnet-magic "$MAGIC" \
  --change-address "$FROM_ADDR" \
  --tx-in <TXHASH#IX> \
  --tx-out "$TO_ADDR+$AMOUNT" \
  --out-file tx.body

cardano-cli "$ERA" transaction sign \
  --testnet-magic "$MAGIC" \
  --tx-body-file tx.body \
  --signing-key-file wallets/alice/payment.skey \
  --out-file tx.signed

cardano-cli "$ERA" transaction submit \
  --testnet-magic "$MAGIC" \
  --tx-file tx.signed

cardano-cli "$ERA" transaction txid \
  --tx-file tx.signed \
  --output-text
```
