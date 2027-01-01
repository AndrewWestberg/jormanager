package com.swiftmako.jormanager.tracing

import org.springframework.stereotype.Component
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborTextString
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Component
class TraceForwardProtocol2Extractor {
    fun decodeNodeState(batches: Iterable<TracingRawTraceObjectBatch>): ForwardedNodeState? = mergeNodeStates(batches.flatMap { batch -> batch.toMessage().traceObjectsJson() })

    fun decodeNodeState(reply: TraceForwardMessage.TraceObjectsReply): ForwardedNodeState? = mergeNodeStates(reply.traceObjectsJson())

    fun decodeNodeState(traceObjectJson: String): ForwardedNodeState? = parseTraceObject(traceObjectJson)?.toNodeState()

    fun decodeBlockEvents(batch: TracingRawTraceObjectBatch): List<ForwardedBlockEvent> = decodeBlockEvents(batch.toMessage())

    fun decodeBlockEvents(reply: TraceForwardMessage.TraceObjectsReply): List<ForwardedBlockEvent> = reply.traceObjectsJson().mapNotNull(::decodeBlockEvent)

    fun decodeBlockEvent(traceObjectJson: String): ForwardedBlockEvent? = parseTraceObject(traceObjectJson)?.toBlockEvent()

    fun decodeLeiosEvents(batch: TracingRawTraceObjectBatch): List<ForwardedLeiosEvent> = decodeLeiosEvents(batch.toMessage())

    fun decodeLeiosEvents(reply: TraceForwardMessage.TraceObjectsReply): List<ForwardedLeiosEvent> = reply.traceObjectsJson().mapNotNull(::decodeLeiosEvent)

    fun decodeLeiosEvent(traceObjectJson: String): ForwardedLeiosEvent? {
        if (!traceObjectJson.contains(LEIOS_KERNEL_PREFIX) && !traceObjectJson.contains(CERT_RB_WITHOUT_CANDIDATE_NAMESPACE)) {
            return null
        }
        val root = runCatching { leiosJsonMapper.readTree(traceObjectJson) }.getOrNull() ?: return null
        if (!root.isObject) return null
        val ns = root.path(NS_FIELD).asStringOrNull() ?: return null
        if (ns !in SUPPORTED_LEIOS_NAMESPACES) return null
        val timestamp = root.path(AT_FIELD).asStringOrNull() ?: return null
        val host = root.path(HOST_FIELD).asStringOrNull()
        val data = root.path(DATA_FIELD)

        return when (ns) {
            LEIOS_BLOCK_FORGED_NAMESPACE ->
                ForwardedLeiosEvent.BlockForged(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.extractSlot(),
                    ebHash = data.extractEbHash(),
                    ebSize = data.firstLong("ebSize", "ebBodySize", "size"),
                    closureSize = data.firstLong("closureSize", "txClosureSize"),
                )

            LEIOS_BLOCK_ANNOUNCED_NAMESPACE ->
                ForwardedLeiosEvent.BlockAnnounced(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.extractSlot(),
                    rbHash = data.extractRbHash(),
                    ebHash = data.extractEbHash(),
                )

            LEIOS_VOTED_NAMESPACE ->
                ForwardedLeiosEvent.Voted(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.extractSlot(),
                    rbHash = data.extractRbHash(),
                    ebHash = data.extractEbHash(),
                    voterId = data.firstText("voterId") ?: data.path("vote").firstText("voterId"),
                    weight = data.firstLong("weight", "tally") ?: data.path("vote").firstLong("weight"),
                )

            LEIOS_NOT_VOTED_NAMESPACE ->
                ForwardedLeiosEvent.NotVoted(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.extractSlot(),
                    ebHash = data.extractEbHash(),
                    reason = normalizeNotVotedReason(data),
                )

            LEIOS_BLOCK_CERTIFIED_NAMESPACE,
            LEIOS_CERTIFIED_NAMESPACE,
            LEIOS_CERTIFIED_AND_ANNOUNCED_NAMESPACE,
            ->
                ForwardedLeiosEvent.BlockCertified(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.extractSlot(),
                    rbHash = data.extractRbHash(),
                    certifiedEbHash =
                        data.path("certifiedPoint").firstText("hash", "ebHash")
                            ?: data.firstText("certifiedEbHash", "ebHash")
                            ?: data.path("ebPoint").firstText("hash", "ebHash"),
                    announcedEbHash = data.path("announcedEbPoint").firstText("hash", "ebHash"),
                )

            CERT_RB_WITHOUT_CANDIDATE_NAMESPACE ->
                ForwardedLeiosEvent.WarningEvent(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    kind = "CertRbWithoutCandidate",
                    slot = data.firstLong("blockSlot", "predecessorSlot", "slot"),
                    detail =
                        data.firstText("msg", "reason", "detail")
                            ?: buildList {
                                data.firstLong("blockSlot")?.let { add("blockSlot=$it") }
                                data.firstLong("predecessorSlot")?.let { add("predecessorSlot=$it") }
                                data.firstLong("immutableTipSlot")?.let { add("immutableTipSlot=$it") }
                            }.joinToString(", ").takeIf { it.isNotEmpty() },
                )

            LEIOS_BLOCK_POINT_MISSING_NAMESPACE ->
                ForwardedLeiosEvent.WarningEvent(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    kind = "BlockPointMissing",
                    slot = data.extractSlot(),
                    detail = data.firstText("msg", "reason", "ebHash", "detail"),
                )

            LEIOS_DB_EXCEPTION_NAMESPACE ->
                ForwardedLeiosEvent.WarningEvent(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    kind = "DbException",
                    slot = data.extractSlot(),
                    detail = data.firstText("exception", "error", "msg", "reason", "detail"),
                )

            else -> null
        }
    }

    private fun TraceForwardMessage.TraceObjectsReply.traceObjectsJson(): List<String> =
        buildList(traceObjects.size) {
            for (index in 0 until traceObjects.size) {
                traceObjects[index].toTraceObjectJsonOrNull()?.let(::add)
            }
        }

    private fun mergeNodeStates(traceObjectsJson: Iterable<String>): ForwardedNodeState? {
        val parsedTraceObjects = traceObjectsJson.mapNotNull(::parseTraceObject)
        val decodedStates = parsedTraceObjects.mapNotNull { it.toNodeState() }
        val mergedState = decodedStates.fold(null as ForwardedNodeState?) { acc, next -> acc?.merge(next) ?: next }
        val inferredPeers =
            parsedTraceObjects
                .mapNotNull { it.peerConnectionId }
                .distinct()
                .size
                .takeIf { it > 0 }
        val hasExplicitPeerCounters =
            parsedTraceObjects.any {
                it.namespace == CONNECTION_COUNTERS_NAMESPACE && it.kind == CONNECTION_COUNTERS_KIND
            }
        return when {
            mergedState == null && inferredPeers != null -> ForwardedNodeState(peers = inferredPeers)
            mergedState != null && inferredPeers != null && !hasExplicitPeerCounters -> mergedState.copy(peers = inferredPeers)
            else -> mergedState
        }
    }

    private fun CborDataItem.toTraceObjectJsonOrNull(): String? =
        when (this) {
            is CborArray -> elementAtOrNull(MACHINE_JSON_INDEX)?.toTraceObjectJsonOrNull()
            is CborTextString -> value
            is CborByteString -> toByteArray().decodeToString()
            else -> toDiagnosticString(includeEncodingIndicators = false)
        }

    private fun CborArray.elementAtOrNull(index: Int): CborDataItem? = if (index in 0 until size) this[index] else null

    private fun parseTraceObject(traceObjectJson: String): ParsedTraceObject? =
        runCatching {
            jsonFactory.createParser(ObjectReadContext.empty(), traceObjectJson).use { parser ->
                if (parser.nextToken() != JsonToken.START_OBJECT) {
                    return null
                }

                var namespace: String? = null
                var at: String? = null
                var host: String? = null
                var kind: String? = null
                var slot: Long? = null
                var blockHash: String? = null
                var block: String? = null
                var addedToChainSlot: Long? = null
                var addedToChainBlockHeight: Long? = null
                var outboundPeers: Int? = null
                var inboundPeers: Int? = null
                var peerConnectionId: String? = null

                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    val fieldName = parser.currentName() ?: continue
                    parser.nextToken()
                    when (fieldName) {
                        NS_FIELD -> namespace = parser.valueAsString?.takeIf(String::isNotBlank)
                        AT_FIELD -> at = parser.valueAsString?.takeIf(String::isNotBlank)
                        HOST_FIELD -> host = parser.valueAsString?.takeIf(String::isNotBlank)
                        DATA_FIELD -> {
                            if (parser.currentToken() != JsonToken.START_OBJECT) {
                                parser.skipChildren()
                                continue
                            }

                            while (parser.nextToken() != JsonToken.END_OBJECT) {
                                val dataFieldName = parser.currentName() ?: continue
                                parser.nextToken()
                                when (dataFieldName) {
                                    KIND_FIELD -> kind = parser.valueAsString?.takeIf(String::isNotBlank)
                                    SLOT_FIELD -> slot = parser.longValueOrNull()
                                    BLOCK_HASH_FIELD -> blockHash = parser.valueAsString?.takeIf(String::isNotBlank)
                                    BLOCK_FIELD -> block = parser.valueAsString?.takeIf(String::isNotBlank)
                                    NEW_SUFFIX_SELECT_VIEW_FIELD -> {
                                        if (parser.currentToken() != JsonToken.START_OBJECT) {
                                            parser.skipChildren()
                                            continue
                                        }
                                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                                            val suffixFieldName = parser.currentName() ?: continue
                                            parser.nextToken()
                                            when (suffixFieldName) {
                                                SLOT_NO_FIELD -> addedToChainSlot = parser.longValueOrNull()
                                                BLOCK_NO_FIELD -> addedToChainBlockHeight = parser.longValueOrNull()
                                                else -> parser.skipChildren()
                                            }
                                        }
                                    }

                                    STATE_FIELD -> {
                                        if (parser.currentToken() != JsonToken.START_OBJECT) {
                                            parser.skipChildren()
                                            continue
                                        }
                                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                                            val stateFieldName = parser.currentName() ?: continue
                                            parser.nextToken()
                                            when (stateFieldName) {
                                                OUTBOUND_FIELD -> outboundPeers = parser.intValueOrNull()
                                                INBOUND_FIELD -> inboundPeers = parser.intValueOrNull()
                                                else -> parser.skipChildren()
                                            }
                                        }
                                    }

                                    PEER_FIELD -> {
                                        if (parser.currentToken() != JsonToken.START_OBJECT) {
                                            parser.skipChildren()
                                            continue
                                        }
                                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                                            val peerFieldName = parser.currentName() ?: continue
                                            parser.nextToken()
                                            when (peerFieldName) {
                                                CONNECTION_ID_FIELD -> peerConnectionId = parser.valueAsString?.takeIf(String::isNotBlank)
                                                else -> parser.skipChildren()
                                            }
                                        }
                                    }

                                    else -> parser.skipChildren()
                                }
                            }
                        }

                        else -> parser.skipChildren()
                    }
                }

                ParsedTraceObject(
                    namespace = namespace,
                    at = at,
                    host = host,
                    kind = kind,
                    slot = slot,
                    blockHash = blockHash,
                    block = block,
                    addedToChainSlot = addedToChainSlot,
                    addedToChainBlockHeight = addedToChainBlockHeight,
                    outboundPeers = outboundPeers,
                    inboundPeers = inboundPeers,
                    peerConnectionId = peerConnectionId,
                )
            }
        }.getOrNull()

    private fun ParsedTraceObject.toNodeState(): ForwardedNodeState? =
        when {
            namespace == ADDED_TO_CURRENT_CHAIN_NAMESPACE && kind == ADDED_TO_CURRENT_CHAIN_KIND ->
                ForwardedNodeState(
                    slot = addedToChainSlot ?: return null,
                    blockHeight = addedToChainBlockHeight ?: return null,
                )

            namespace == CONNECTION_COUNTERS_NAMESPACE && kind == CONNECTION_COUNTERS_KIND ->
                ForwardedNodeState(
                    peers = outboundPeers,
                    incomingPeers = inboundPeers,
                )

            peerConnectionId != null -> ForwardedNodeState(peers = 1)

            else -> null
        }

    private fun ParsedTraceObject.toBlockEvent(): ForwardedBlockEvent? {
        val decoded =
            when {
                namespace in ADOPTED_BLOCK_NAMESPACES && kind == ADOPTED_BLOCK_KIND ->
                    DecodedBlockEvent(status = "completed", blockHash = blockHash ?: return null)

                namespace in FORGED_BLOCK_NAMESPACES && kind == FORGED_BLOCK_KIND ->
                    DecodedBlockEvent(status = "completed", blockHash = block ?: return null)

                else -> return null
            }

        return ForwardedBlockEvent(
            slot = slot ?: return null,
            blockHash = decoded.blockHash,
            timestamp = at ?: return null,
            hostname = host ?: return null,
            status = decoded.status,
        )
    }

    private data class ParsedTraceObject(
        val namespace: String?,
        val at: String?,
        val host: String?,
        val kind: String?,
        val slot: Long?,
        val blockHash: String?,
        val block: String?,
        val addedToChainSlot: Long?,
        val addedToChainBlockHeight: Long?,
        val outboundPeers: Int?,
        val inboundPeers: Int?,
        val peerConnectionId: String?,
    )

    private data class DecodedBlockEvent(
        val status: String,
        val blockHash: String,
    )

    private companion object {
        val jsonFactory: JsonFactory = JsonFactory()
        val leiosJsonMapper: JsonMapper = JsonMapper.builder().build()
        const val NS_FIELD = "ns"
        const val DATA_FIELD = "data"
        const val KIND_FIELD = "kind"
        const val SLOT_FIELD = "slot"
        const val BLOCK_HASH_FIELD = "blockHash"
        const val BLOCK_FIELD = "block"
        const val AT_FIELD = "at"
        const val HOST_FIELD = "host"
        const val NEW_SUFFIX_SELECT_VIEW_FIELD = "newSuffixSelectView"
        const val SLOT_NO_FIELD = "slotNo"
        const val BLOCK_NO_FIELD = "blockNo"
        const val STATE_FIELD = "state"
        const val OUTBOUND_FIELD = "outbound"
        const val INBOUND_FIELD = "inbound"
        const val PEER_FIELD = "peer"
        const val CONNECTION_ID_FIELD = "connectionId"
        const val MACHINE_JSON_INDEX = 2
        val ADOPTED_BLOCK_NAMESPACES =
            setOf(
                "Forge.AdoptedBlock",
                "Forge.Loop.AdoptedBlock",
            )
        const val ADOPTED_BLOCK_KIND = "TraceAdoptedBlock"
        val FORGED_BLOCK_NAMESPACES =
            setOf(
                "Forge.ForgedBlock",
                "Forge.Loop.ForgedBlock",
            )
        const val FORGED_BLOCK_KIND = "TraceForgedBlock"
        const val ADDED_TO_CURRENT_CHAIN_NAMESPACE = "ChainDB.AddBlockEvent.AddedToCurrentChain"
        const val ADDED_TO_CURRENT_CHAIN_KIND = "AddedToCurrentChain"
        const val CONNECTION_COUNTERS_NAMESPACE = "Net.ConnectionManager.Remote.ConnectionManagerCounters"
        const val CONNECTION_COUNTERS_KIND = "ConnectionManagerCounters"
        const val LEIOS_KERNEL_PREFIX = "Consensus.LeiosKernel."
        const val LEIOS_BLOCK_FORGED_NAMESPACE = "Consensus.LeiosKernel.BlockForged"
        const val LEIOS_BLOCK_ANNOUNCED_NAMESPACE = "Consensus.LeiosKernel.BlockAnnounced"
        const val LEIOS_VOTED_NAMESPACE = "Consensus.LeiosKernel.Voted"
        const val LEIOS_NOT_VOTED_NAMESPACE = "Consensus.LeiosKernel.NotVoted"
        const val LEIOS_BLOCK_CERTIFIED_NAMESPACE = "Consensus.LeiosKernel.BlockCertified"
        const val LEIOS_CERTIFIED_NAMESPACE = "Consensus.LeiosKernel.Certified"
        const val LEIOS_CERTIFIED_AND_ANNOUNCED_NAMESPACE = "Consensus.LeiosKernel.CertifiedAndAnnounced"
        const val LEIOS_BLOCK_POINT_MISSING_NAMESPACE = "Consensus.LeiosKernel.BlockPointMissing"
        const val LEIOS_DB_EXCEPTION_NAMESPACE = "Consensus.LeiosKernel.DbException"
        const val CERT_RB_WITHOUT_CANDIDATE_NAMESPACE = "ChainDB.AddBlockEvent.AddBlockLeiosEvent.LeiosCertRbWithoutCandidate"
        val SUPPORTED_LEIOS_NAMESPACES =
            setOf(
                LEIOS_BLOCK_FORGED_NAMESPACE,
                LEIOS_BLOCK_ANNOUNCED_NAMESPACE,
                LEIOS_VOTED_NAMESPACE,
                LEIOS_NOT_VOTED_NAMESPACE,
                LEIOS_BLOCK_CERTIFIED_NAMESPACE,
                LEIOS_CERTIFIED_NAMESPACE,
                LEIOS_CERTIFIED_AND_ANNOUNCED_NAMESPACE,
                LEIOS_BLOCK_POINT_MISSING_NAMESPACE,
                LEIOS_DB_EXCEPTION_NAMESPACE,
                CERT_RB_WITHOUT_CANDIDATE_NAMESPACE,
            )
    }
}

private fun JsonNode.asStringOrNull(): String? = if (isString) asString().takeIf { it.isNotBlank() } else null

private fun JsonNode.asLongOrNull(): Long? =
    when {
        isIntegralNumber -> longValue()
        isString -> asString().trim().toLongOrNull()
        else -> null
    }

private fun JsonNode.firstText(vararg keys: String): String? {
    if (!isObject) return null
    for (key in keys) {
        val value = get(key) ?: continue
        val text = value.asStringOrNull()
        if (text != null) return text
    }
    return null
}

private fun JsonNode.firstLong(vararg keys: String): Long? {
    if (!isObject) return null
    for (key in keys) {
        val value = get(key) ?: continue
        val number = value.asLongOrNull()
        if (number != null) return number
    }
    return null
}

private fun JsonNode.extractSlot(): Long? =
    firstLong("slot", "atSlot", "ebSlot", "blockSlot", "electionSlot")
        ?: path("ebPoint").firstLong("slot", "slotNo")
        ?: path("announcedEbPoint").firstLong("slot", "slotNo")
        ?: path("certifiedPoint").firstLong("slot", "slotNo")
        ?: path("vote").firstLong("slot", "atSlot")
        ?: path("eb").firstLong("slot", "slotNo")

private fun JsonNode.extractEbHash(): String? =
    firstText("ebHash", "ebAnnouncementHash", "hash")
        ?: path("ebPoint").firstText("hash", "ebHash", "blockHash")
        ?: path("announcedEbPoint").firstText("hash", "ebHash", "blockHash")
        ?: path("eb").firstText("ebHash", "hash")
        ?: path("vote").firstText("ebHash")

private fun JsonNode.extractRbHash(): String? =
    firstText("rbHash", "announcingRbHash", "announcingRbHashBytes", "announcingRb", "announcingHash")
        ?: path("vote").firstText("announcingRbHash", "rbHash")

private fun normalizeNotVotedReason(data: JsonNode): String {
    val reasonNode = data.get("reason")
    val raw =
        when {
            reasonNode == null || reasonNode.isNull || reasonNode.isMissingNode -> data.firstText("kind", "msg")
            reasonNode.isString -> reasonNode.asString()
            reasonNode.isObject -> reasonNode.firstText("tag", "kind", "reason", "error") ?: reasonNode.toString()
            else -> reasonNode.toString()
        }?.trim().orEmpty()
    if (raw.isEmpty()) return "unknown"
    val colonIdx = raw.indexOf(':')
    val head = if (colonIdx > 0) raw.substring(0, colonIdx).trim() else raw
    return head.ifEmpty { "unknown" }
}

private fun tools.jackson.core.JsonParser.longValueOrNull(): Long? =
    when (currentToken()) {
        JsonToken.VALUE_NUMBER_INT -> longValue
        JsonToken.VALUE_STRING -> valueAsString?.toLongOrNull()
        else -> null
    }

private fun tools.jackson.core.JsonParser.intValueOrNull(): Int? =
    when (currentToken()) {
        JsonToken.VALUE_NUMBER_INT -> valueAsInt
        JsonToken.VALUE_STRING -> valueAsString?.toIntOrNull()
        else -> null
    }
