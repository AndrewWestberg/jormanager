package com.swiftmako.jormanager.model.pooltool

import com.fasterxml.jackson.annotation.JsonProperty

data class PooltoolResponse(
    @param:JsonProperty("success")
    val success: Boolean,
)
