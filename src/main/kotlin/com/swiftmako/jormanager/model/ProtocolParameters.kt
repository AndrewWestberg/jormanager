package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigDecimal
import java.math.BigInteger

data class ProtocolParameters(
    @param:JsonProperty("stakePoolDeposit")
    val stakePoolDeposit: BigInteger,
    @param:JsonProperty("protocolVersion")
    val protocolVersion: ProtocolVersion,
    @param:JsonProperty("minUTxOValue")
    val minUTxOValue: Long? = null,
    @param:JsonProperty("utxoCostPerWord")
    val utxoCostPerWord: Long? = null,
    @param:JsonProperty("utxoCostPerByte")
    val utxoCostPerByte: Long? = null,
    @param:JsonProperty("decentralization")
    @get:JsonProperty("decentralization")
    val decentralisationParam: BigDecimal? = null,
    @param:JsonProperty("maxTxSize")
    val maxTxSize: Long,
    @param:JsonProperty("minPoolCost")
    val minPoolCost: BigInteger,
    @param:JsonProperty("txFeePerByte")
    val txFeePerByte: BigInteger,
    @param:JsonProperty("maxBlockBodySize")
    val maxBlockBodySize: Long,
    @param:JsonProperty("txFeeFixed")
    val txFeeFixed: BigInteger,
    @param:JsonProperty("poolRetireMaxEpoch")
    val poolRetireMaxEpoch: Long,
    @param:JsonProperty("maxBlockHeaderSize")
    val maxBlockHeaderSize: Long,
    @param:JsonProperty("stakeAddressDeposit")
    val stakeAddressDeposit: BigInteger,
    @param:JsonProperty("stakePoolTargetNum")
    val stakePoolTargetNum: Long,
    @param:JsonProperty("monetaryExpansion")
    val monetaryExpansion: BigDecimal,
    @param:JsonProperty("treasuryCut")
    val treasuryCut: BigDecimal,
    @param:JsonProperty("poolPledgeInfluence")
    val poolPledgeInfluence: BigDecimal,
    @param:JsonProperty("minFeeRefScriptCostPerByte")
    val minFeeRefScriptCostPerByte: BigDecimal? = null,
) {
    companion object {
        fun conwayDefaults(): ProtocolParameters =
            ProtocolParameters(
                stakePoolDeposit = BigInteger.valueOf(500_000_000L),
                protocolVersion = ProtocolVersion(major = 10, minor = 0),
                minUTxOValue = null,
                utxoCostPerWord = null,
                utxoCostPerByte = 4310L,
                decentralisationParam = null,
                maxTxSize = 16384L,
                minPoolCost = BigInteger.valueOf(170_000_000L),
                txFeePerByte = BigInteger.valueOf(44L),
                maxBlockBodySize = 90112L,
                txFeeFixed = BigInteger.valueOf(155_381L),
                poolRetireMaxEpoch = 18L,
                maxBlockHeaderSize = 1100L,
                stakeAddressDeposit = BigInteger.valueOf(2_000_000L),
                stakePoolTargetNum = 500L,
                monetaryExpansion = BigDecimal("0.003"),
                treasuryCut = BigDecimal("0.2"),
                poolPledgeInfluence = BigDecimal("0.3"),
                minFeeRefScriptCostPerByte = BigDecimal.valueOf(15L),
            )
    }
}
