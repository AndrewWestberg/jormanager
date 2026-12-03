package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigInteger

data class SubmitTransactionRequest(
    @param:JsonProperty("spendingPassword")
    val spendingPassword: String,
    @param:JsonProperty("fromId")
    val fromId: Long,
    @param:JsonProperty("fromIds")
    val fromIds: List<Long> = emptyList(),
    @param:JsonProperty("txFee")
    val txFee: BigInteger,
    @param:JsonProperty("tokenKeepFee")
    val tokenKeepFee: BigInteger,
    @param:JsonProperty("toAccounts")
    val toAccounts: List<ToAccount>,
    @param:JsonProperty("isClaim")
    val isClaim: Boolean,
    @param:JsonProperty("metadata")
    val metadata: String?,
    @param:JsonProperty("selectionMode")
    val selectionMode: String = "STANDARD",
) {
    // Get all from IDs, preferring fromIds list if not empty, otherwise falling back to single fromId
    @JsonIgnore
    fun getEffectiveFromIds(): List<Long> = fromIds.ifEmpty { listOf(fromId) }

    override fun toString(): String = "SubmitTransactionRequest(spendingPassword='************', fromId=$fromId, fromIds=$fromIds, txFee=$txFee, toAccounts=$toAccounts, isClaim=$isClaim, metadata=$metadata, selectionMode=$selectionMode)"
}
