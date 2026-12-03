package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigInteger

data class PoolLedgerParams(
    @param:JsonProperty("cost")
    val cost: BigInteger,
    @param:JsonProperty("margin")
    val margin: Double,
    @param:JsonProperty("pledge")
    val pledge: BigInteger,
)
