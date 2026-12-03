package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty

data class CalculateFeeRequest(
    @param:JsonProperty("fromId")
    val fromId: Long,
    @param:JsonProperty("fromIds")
    val fromIds: List<Long> = emptyList(),
    @param:JsonProperty("toAccounts")
    val toAccounts: List<ToAccountFeeRequest>,
    @param:JsonProperty("txOut")
    val txOut: Int,
    @param:JsonProperty("isClaim")
    val isClaim: Boolean,
    @param:JsonProperty("metadata")
    val metadata: String?,
    @param:JsonProperty("uuid")
    val uuid: String,
    @param:JsonProperty("selectionMode")
    val selectionMode: String = "STANDARD",
) {
    // Get all from IDs, preferring fromIds list if not empty, otherwise falling back to single fromId
    @JsonIgnore
    fun getEffectiveFromIds(): List<Long> = fromIds.ifEmpty { listOf(fromId) }
}
