package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigInteger

data class StakeSnapshot(
    @param:JsonProperty("pools")
    val pools: Map<String, Snapshot>,
    @param:JsonProperty("total")
    val total: Snapshot,
)

data class Snapshot(
    @param:JsonProperty("stakeMark")
    val stakeMark: BigInteger,
    @param:JsonProperty("stakeSet")
    val stakeSet: BigInteger,
    @param:JsonProperty("stakeGo")
    val stakeGo: BigInteger,
)
