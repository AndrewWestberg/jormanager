package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigInteger

data class PoolLedgerParams(
    @param:JsonProperty("cost")
    @param:JsonAlias("spsCost")
    val cost: BigInteger,
    @param:JsonProperty("margin")
    @param:JsonAlias("spsMargin")
    val margin: Double,
    @param:JsonProperty("pledge")
    @param:JsonAlias("spsPledge")
    val pledge: BigInteger,
)
