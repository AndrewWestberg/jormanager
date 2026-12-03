package com.swiftmako.jormanager.model.metadata

import com.fasterxml.jackson.annotation.JsonProperty

data class MetadataPostInfo(
    @param:JsonProperty("fields")
    val fields: Fields,
    @param:JsonProperty("url")
    val url: String,
)
