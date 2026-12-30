package com.swiftmako.jormanager.tables

import org.jetbrains.exposed.v1.core.Column

object LedgerTable : JmLongIdTable(name = "ledger") {
    // Address that holds utxos on the ledger
    val address: Column<String> = text("address")

    // SHA-256 digest of UTF-8 address bytes; populated by database trigger and uniquely indexed
    val addressHash: Column<ByteArray> = binary("address_hash").databaseGenerated()

    // Stake address portion of the address (optional)
    val stakeAddress: Column<String?> = text("stake_address").nullable()
}
