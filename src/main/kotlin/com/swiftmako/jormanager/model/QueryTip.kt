package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty

data class QueryTip(
    @param:JsonProperty("era")
    val era: String?,
    @param:JsonProperty("epoch")
    val epoch: Long = 0,
    @param:JsonProperty("block")
    val block: Long = 0,
    @param:JsonProperty("hash")
    val hash: String = "",
    @param:JsonProperty("slot")
    val slot: Long = 0,
) {
    @get:JsonIgnore
    val eraNumber: Int
        get() =
            when (era?.lowercase()) {
                "byron" -> ERA_BYRON
                "shelley" -> ERA_SHELLEY
                "allegra" -> ERA_ALLEGRA
                "mary" -> ERA_MARY
                "alonzo" -> ERA_ALONZO
                "babbage" -> ERA_BABBAGE
                "conway" -> ERA_CONWAY
                "dijkstra" -> ERA_DIJKSTRA
                else -> -1
            }

    companion object {
        const val ERA_BYRON = 0
        const val ERA_SHELLEY = 1
        const val ERA_ALLEGRA = 2
        const val ERA_MARY = 3
        const val ERA_ALONZO = 4
        const val ERA_BABBAGE = 5
        const val ERA_CONWAY = 6
        const val ERA_DIJKSTRA = 7
    }
}
