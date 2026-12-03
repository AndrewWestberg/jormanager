package com.swiftmako.jormanager.model.metadata.pool

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

@JsonInclude(JsonInclude.Include.NON_NULL)
data class Itn(
    @param:JsonProperty("owner")
    val owner: String? = null,
    @param:JsonProperty("witness")
    val witness: String? = null,
)
