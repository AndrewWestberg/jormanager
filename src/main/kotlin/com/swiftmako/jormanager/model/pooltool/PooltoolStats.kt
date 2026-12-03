package com.swiftmako.jormanager.model.pooltool

import com.fasterxml.jackson.annotation.JsonProperty

data class PooltoolStats(
    @param:JsonProperty("apiKey")
    val apiKey: String,
    @param:JsonProperty("poolId")
    val poolId: String,
    @param:JsonProperty("data")
    val data: Data,
) {
    override fun toString(): String = "PooltoolStats(apiKey='${apiKey.substring(0..8)}...', poolId='${poolId.substring(0..8)}...', data=$data)"
}

data class Data(
    @param:JsonProperty("nodeId")
    val nodeId: String,
    @param:JsonProperty("version")
    val version: String,
    @param:JsonProperty("at")
    val at: String,
    @param:JsonProperty("blockNo")
    val blockNo: Long,
    @param:JsonProperty("slotNo")
    val slotNo: Long,
    @param:JsonProperty("blockHash")
    val blockHash: String,
    @param:JsonProperty("parentHash")
    val parentHash: String,
    @param:JsonProperty("leaderVrf")
    val leaderVrf: String,
    @param:JsonProperty("blockVrf")
    val blockVrf: String,
    @param:JsonProperty("blockVrfProof")
    val blockVrfProof: String,
    @param:JsonProperty("platform")
    val platform: String = "JorManager",
    @param:JsonProperty("nodeVKey")
    val nodeVKey: String,
) {
    override fun toString(): String = "Data(nodeId='$nodeId', version='$version', at='$at', blockNo=$blockNo, slotNo=$slotNo, blockHash='${blockHash.substring(0..8)}...', parentHash='${parentHash.substring(0..8)}...', leaderVrf='${leaderVrf.substring(0..8)}...', nodeVKey='${nodeVKey.substring(0..8)}...', platform='$platform')"
}
