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
        if (!traceObjectJson.contains(LEIOS_VOTING_PREFIX) &&
            !traceObjectJson.contains(LEIOS_VOTE_STATE_PREFIX) &&
            !traceObjectJson.contains(LEIOS_DB_PREFIX) &&
            !traceObjectJson.contains(FORGE_ENDORSER_BLOCK_NAMESPACE) &&
            !traceObjectJson.contains(FORGE_CERTIFYING_NAMESPACE) &&
            !traceObjectJson.contains(CERTIFIED_ENDORSER_BLOCK_FIELD)
        ) {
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
            FORGE_ENDORSER_BLOCK_NAMESPACE -> {
                val ebNode = data.get("endorserBlock")
                ForwardedLeiosEvent.EndorserBlockForged(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.firstLong("slot", "atSlot"),
                    rbHash = data.firstText("rankingBlock", "rbHash"),
                    ebHash = ebNode?.get("hash")?.asStringOrNull() ?: data.firstText("endorserBlock", "ebHash"),
                    txCount = ebNode?.get("references")?.asLongOrNull() ?: data.firstLong("references", "txCount"),
                    ebSize = ebNode?.get("size")?.asLongOrNull() ?: data.firstLong("size", "ebSize"),
                    txReferencesSize = data.firstLong("txReferencesSize"),
                )
            }

            FORGE_CERTIFYING_NAMESPACE ->
                ForwardedLeiosEvent.CertifyingBlock(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.firstLong("slot", "atSlot"),
                    rbHash = data.firstText("announcingBlock", "rbHash"),
                    ebHash = data.firstText("endorserBlock", "ebHash"),
                )

            in FORGED_BLOCK_NAMESPACES -> {
                val certifiedEb = data.firstText(CERTIFIED_ENDORSER_BLOCK_FIELD) ?: return null
                ForwardedLeiosEvent.CertRbForged(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.firstLong("slot", "atSlot"),
                    rbHash = data.firstText("block", "blockHash"),
                    certifiedEbHash = certifiedEb,
                )
            }

            LEIOS_VOTING_VOTED_NAMESPACE ->
                ForwardedLeiosEvent.Voted(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.firstLong("slot", "atSlot"),
                    rbHash = data.firstText("rbHash", "announcingBlock"),
                    ebHash = data.firstText("ebHash", "endorserBlock"),
                    seat = data.firstLong("seat"),
                )

            LEIOS_VOTING_NOT_VOTED_NAMESPACE ->
                ForwardedLeiosEvent.NotVoted(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.firstLong("slot", "atSlot"),
                    ebHash = data.firstText("ebHash", "endorserBlock"),
                    reason = normalizeNotVotedReason(data),
                )

            LEIOS_VOTE_STATE_CERTIFIED_NAMESPACE ->
                ForwardedLeiosEvent.VoteStateCertified(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    slot = data.firstLong("slot", "atSlot"),
                    rbHash = data.firstText("rbHash"),
                )

            LEIOS_VOTE_STATE_QUORUM_MISSED_NAMESPACE ->
                ForwardedLeiosEvent.WarningEvent(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    kind = "QuorumMissed",
                    slot = data.firstLong("slot", "atSlot"),
                    detail =
                        buildList {
                            data.firstText("rbHash")?.let { add("rb=${it.take(8)}…") }
                            data.firstNumberText("weight")?.let { add("weight=$it") }
                        }.joinToString(", ").takeIf { it.isNotEmpty() } ?: "QuorumMissed",
                )

            LEIOS_VOTE_STATE_AGGREGATION_FAILED_NAMESPACE ->
                ForwardedLeiosEvent.WarningEvent(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    kind = "AggregationFailed",
                    slot = data.firstLong("slot", "atSlot"),
                    detail =
                        data.firstText("error", "reason", "msg")
                            ?: data.firstText("rbHash")?.let { "rb=${it.take(8)}…" }
                            ?: "AggregationFailed",
                )

            LEIOS_DB_WRITE_ABANDONED_NAMESPACE ->
                ForwardedLeiosEvent.WarningEvent(
                    namespace = ns,
                    timestamp = timestamp,
                    hostname = host,
                    kind = "LeiosDbWarning",
                    slot = data.firstLong("slot", "atSlot"),
                    detail = data.firstText("job", "reason", "msg", "kind") ?: ns.substringAfterLast('.'),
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
        const val CERTIFIED_ENDORSER_BLOCK_FIELD = "certifiedEndorserBlock"
        const val LEIOS_VOTING_PREFIX = "Leios.Voting."
        const val LEIOS_VOTE_STATE_PREFIX = "Leios.VoteState."
        const val LEIOS_DB_PREFIX = "LeiosDB."
        const val FORGE_ENDORSER_BLOCK_NAMESPACE = "Forge.Loop.ForgedEndorserBlock"
        const val FORGE_CERTIFYING_NAMESPACE = "Forge.Loop.Certifying"
        const val LEIOS_VOTING_VOTED_NAMESPACE = "Leios.Voting.Voted"
        const val LEIOS_VOTING_NOT_VOTED_NAMESPACE = "Leios.Voting.NotVoted"
        const val LEIOS_VOTE_STATE_CERTIFIED_NAMESPACE = "Leios.VoteState.Certified"
        const val LEIOS_VOTE_STATE_QUORUM_MISSED_NAMESPACE = "Leios.VoteState.QuorumMissed"
        const val LEIOS_VOTE_STATE_AGGREGATION_FAILED_NAMESPACE = "Leios.VoteState.AggregationFailed"
        const val LEIOS_DB_WRITE_ABANDONED_NAMESPACE = "LeiosDB.WriteAbandoned"
        val SUPPORTED_LEIOS_NAMESPACES =
            setOf(
                FORGE_ENDORSER_BLOCK_NAMESPACE,
                FORGE_CERTIFYING_NAMESPACE,
                LEIOS_VOTING_VOTED_NAMESPACE,
                LEIOS_VOTING_NOT_VOTED_NAMESPACE,
                LEIOS_VOTE_STATE_CERTIFIED_NAMESPACE,
                LEIOS_VOTE_STATE_QUORUM_MISSED_NAMESPACE,
                LEIOS_VOTE_STATE_AGGREGATION_FAILED_NAMESPACE,
                LEIOS_DB_WRITE_ABANDONED_NAMESPACE,
            ) + FORGED_BLOCK_NAMESPACES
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

private fun JsonNode.firstNumberText(vararg keys: String): String? {
    if (!isObject) return null
    for (key in keys) {
        val value = get(key) ?: continue
        when {
            value.isNumber -> return value.decimalValue().stripTrailingZeros().toPlainString()
            value.isString ->
                value
                    .asString()
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?.let { return it }
        }
    }
    return null
}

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
    // cardano-node 12.0.1 emits Haskell Show strings like "Superseded 555123" or "AnnouncedLate 0.0123".
    val constructor =
        raw
            .substringBefore(':')
            .substringBefore(' ')
            .substringBefore('(')
            .trim()
    return constructor.ifEmpty { "unknown" }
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
