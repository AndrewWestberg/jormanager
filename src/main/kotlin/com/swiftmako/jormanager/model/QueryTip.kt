package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty

data class QueryTip(
    val era: String?,
    val epoch: Long = 0,
    val block: Long = 0,
    val hash: String = "",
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
        @JvmStatic
        @JsonCreator
        fun fromJson(
            @JsonProperty("era") era: String? = null,
            @JsonProperty("epoch") epoch: Long? = null,
            @JsonProperty("block") block: Long? = null,
            @JsonProperty("hash") hash: String? = null,
            @JsonProperty("slot") slot: Long? = null,
        ): QueryTip =
            QueryTip(
                era = era,
                epoch = epoch ?: 0L,
                block = block ?: 0L,
                hash = hash ?: "",
                slot = slot ?: 0L,
            )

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
