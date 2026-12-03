package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty

data class ProtocolVersion(
    @param:JsonProperty("minor")
    val minor: Int,
    @param:JsonProperty("major")
    val major: Int,
)
