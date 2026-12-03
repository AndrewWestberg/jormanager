package com.swiftmako.jormanager.model.metadata.pool

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

@JsonInclude(JsonInclude.Include.NON_NULL)
data class About(
    @param:JsonProperty("me")
    val me: String? = null,
    @param:JsonProperty("server")
    val server: String? = null,
    @param:JsonProperty("company")
    val company: String? = null,
)
