package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty
import tools.jackson.databind.json.JsonMapper

data class Config(
    @param:JsonProperty("ShelleyGenesisHash")
    @get:JsonProperty("ShelleyGenesisHash")
    val shelleyGenesisHash: String,
    @param:JsonProperty("ByronGenesisHash")
    @get:JsonProperty("ByronGenesisHash")
    val byronGenesisHash: String? = null,
    @param:JsonProperty("RequiresNetworkMagic")
    @get:JsonProperty("RequiresNetworkMagic")
    val requiresNetworkMagic: String? = null,
    @param:JsonProperty("AlonzoGenesisHash")
    @get:JsonProperty("AlonzoGenesisHash")
    val alonzoGenesisHash: String? = null,
    @param:JsonProperty("ConwayGenesisHash")
    @get:JsonProperty("ConwayGenesisHash")
    val conwayGenesisHash: String? = null,
    @param:JsonProperty("DijkstraGenesisHash")
    @get:JsonProperty("DijkstraGenesisHash")
    val dijkstraGenesisHash: String? = null,
) {
    companion object {
        fun parse(
            content: String,
            mapper: JsonMapper,
        ): Config = CardanoNodeConfig.parse(content, mapper).toConfig()
    }
}
