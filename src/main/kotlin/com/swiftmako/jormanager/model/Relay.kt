package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty

data class Relay(
    @param:JsonProperty("addr") val addr: String,
    @param:JsonProperty("port") val port: Int,
)
