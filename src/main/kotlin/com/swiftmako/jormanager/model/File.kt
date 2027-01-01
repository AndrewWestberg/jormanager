package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

@JsonInclude(JsonInclude.Include.NON_NULL)
data class File(
    @param:JsonProperty("value") val value: Long,
    @param:JsonProperty("text") val text: String,
    @param:JsonProperty("minNodeVersion") val minNodeVersion: String? = null,
)
