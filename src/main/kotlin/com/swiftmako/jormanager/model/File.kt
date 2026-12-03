package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty

data class File(
    @param:JsonProperty("value") val value: Long,
    @param:JsonProperty("text") val text: String,
)
