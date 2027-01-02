# Protocol parameters cookbook (`cardano-cli 12.0.0.0+`)

```bash
export ERA=conway   # or dijkstra

# Current protocol parameters
cardano-cli "$ERA" query protocol-parameters \
  --testnet-magic <MAGIC> \
  --out-file pparams.json

# Protocol parameters taking effect next epoch
cardano-cli "$ERA" query future-pparams \
  --testnet-magic <MAGIC> \
  --out-file future-pparams.json

# Reference script size (bytes) for ref-script fee estimation
cardano-cli "$ERA" query ref-script-size \
  --testnet-magic <MAGIC> \
  --tx-in <REF_TXHASH#IX>
```

Keep `pparams.json` in the same folder as your tx body and witnesses.

Common debugging checklist:
- Match `ERA` (`conway` vs `dijkstra`) to the target chain's active era (`cardano-cli conway query tip ...`). Note `latest` aliases `conway` in CLI 12.0.0.0.
- For Plutus scripts: confirm execution unit prices and reference script cost parameters exist in `pparams.json` and match your network.
- On Dijkstra networks: check Leios, Peras, tiered reference-script, and reference-input byte cost fields in `pparams.json`.
