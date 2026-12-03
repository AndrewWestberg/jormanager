package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigInteger
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer

data class CalculateFeeResponse(
    @param:JsonProperty("txFee")
    @get:JsonSerialize(using = ToStringSerializer::class)
    val txFee: BigInteger,
    @param:JsonProperty("tokenFees")
    @get:JsonSerialize(contentUsing = ToStringSerializer::class)
    val tokenFees: List<BigInteger>,
    @param:JsonProperty("tokenKeepFee")
    @get:JsonSerialize(using = ToStringSerializer::class)
    val tokenKeepFee: BigInteger,
    @param:JsonProperty("tokenLocked")
    @get:JsonSerialize(using = ToStringSerializer::class)
    val tokenLocked: BigInteger,
    @param:JsonProperty("uuid")
    val uuid: String,
    @param:JsonProperty("selectionMode")
    val selectionMode: String = "STANDARD",
    @param:JsonProperty("inputCount")
    val inputCount: Int = 0,
    @param:JsonProperty("outputCount")
    val outputCount: Int = 0,
    @param:JsonProperty("estimatedTxSize")
    val estimatedTxSize: Int = 0,
)
