package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.swiftmako.jormanager.utils.toLocalTimeString
import java.time.OffsetDateTime

data class TraceAdoptedBlock(
    @param:JsonProperty("at") val at: OffsetDateTime,
    @param:JsonProperty("env") val env: String,
    @param:JsonProperty("data") val data: AdoptedBlockVal,
    @param:JsonProperty("host") val host: String,
) {
    fun localTimeString(): String = at.toLocalTimeString()

    override fun toString(): String = "AdoptedBlock(at=${localTimeString()}, env='$env', data=$data, host='$host')"
}

data class AdoptedBlockVal(
    @param:JsonProperty("val")
    @get:JsonProperty("val")
    val block: Block,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class Block(
    @param:JsonProperty("slot") val slot: Long,
    @param:JsonProperty("blockHash")
    @get:JsonProperty("blockHash")
    val _hash: String? = null,
    @param:JsonProperty("block hash")
    @get:JsonProperty("block hash")
    val _oldHash: String? = null,
) {
    @get:JsonIgnore
    val hash: String
        get() = _hash ?: _oldHash!!

    /**
     * Returns just the raw hash string
     */
    fun rawHash() = hash.split(" ", "}").last { it.isNotBlank() }

    override fun toString(): String = "Block(slot=$slot, hash='${rawHash()}')"
}
