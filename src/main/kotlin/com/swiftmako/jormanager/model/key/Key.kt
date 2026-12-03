package com.swiftmako.jormanager.model.key

import com.fasterxml.jackson.annotation.JsonProperty

data class Key(
    @param:JsonProperty("type")
    val type: String,
    @param:JsonProperty("description")
    val description: String,
    @param:JsonProperty("cborHex")
    val cborHex: String,
)
