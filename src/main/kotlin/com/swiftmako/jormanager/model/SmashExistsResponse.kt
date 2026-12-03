package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty

data class SmashExistsResponse(
    @param:JsonProperty("code")
    val code: String = "",
    @param:JsonProperty("description")
    val description: String = "",
    @param:JsonProperty("poolId")
    val poolId: String = "",
) {
    fun poolExists(): Boolean = poolId.isNotBlank() && code.isBlank()
}
