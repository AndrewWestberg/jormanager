package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty
import com.swiftmako.jormanager.controllers.HostController

data class JorManagerVersion(
    @param:JsonProperty("version") val version: String,
    @param:JsonProperty("mp") val mp: Boolean,
    @param:JsonProperty("minUTxOValue") val minUTxOValue: Long,
    @param:JsonProperty("localUser") val localUser: String = HostController.resolveLocalRuntimeUser(),
)
