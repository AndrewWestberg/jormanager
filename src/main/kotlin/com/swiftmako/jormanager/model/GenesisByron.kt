package com.swiftmako.jormanager.model

data class GenesisByron(
    val startTime: Long,
    val protocolConsts: ProtocolConsts,
    val blockVersionData: BlockVersionData,
)

data class ProtocolConsts(
    val k: Long,
)

data class BlockVersionData(
    val slotDuration: Long,
)
