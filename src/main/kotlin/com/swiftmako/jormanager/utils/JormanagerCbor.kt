package com.swiftmako.jormanager.utils

import java.math.BigInteger
import java.nio.ByteBuffer
import technology.westberg.kotlinx.cbor.Cbor
import technology.westberg.kotlinx.cbor.CborCodec
import technology.westberg.kotlinx.cbor.CborDecoderConfig
import technology.westberg.kotlinx.cbor.CborEncoderConfig
import technology.westberg.kotlinx.cbor.CborStreamConstraints
import technology.westberg.kotlinx.cbor.DuplicateMapKeyPolicy
import technology.westberg.kotlinx.cbor.MapKeyTracking
import technology.westberg.kotlinx.cbor.buffer.LongByteBuffer
import technology.westberg.kotlinx.cbor.cardano.CardanoCbor
import technology.westberg.kotlinx.cbor.cardano.CardanoEra
import technology.westberg.kotlinx.cbor.dsl.CborStreamWriter
import technology.westberg.kotlinx.cbor.dsl.cborBytes
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborByteString
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborMajorType
import technology.westberg.kotlinx.cbor.model.CborMap
import technology.westberg.kotlinx.cbor.model.CborSimpleValue
import technology.westberg.kotlinx.cbor.model.CborTag
import technology.westberg.kotlinx.cbor.model.CborTextString

/**
 * Shared, reusable kotlinx-cbor codecs, Cardano era helpers, and wire-preserving
 * [CborDataItem] utilities for Jormanager.
 */
object JormanagerCbor {
    val protocolConstraints: CborStreamConstraints =
        CborStreamConstraints(
            maxNestingDepth = 128,
            maxPreallocationBytes = 65_536,
            maxCollectionLength = 1_000_000L,
            maxStringBytes = 16L * 1024L * 1024L,
            maxChunks = 65_536L,
            maxDocumentBytes = 16L * 1024L * 1024L,
        )

    // Cardano ledger payloads (PlutusData, metadata, native scripts) have no consensus
    // CBOR nesting depth cap beyond transaction/block byte size limits. All ledger decoders
    // and projections are iterative, so nesting depth is bounded by maxDocumentBytes.
    val ledgerConstraints: CborStreamConstraints =
        CborStreamConstraints(
            maxNestingDepth = Int.MAX_VALUE,
            maxPreallocationBytes = 65_536,
            maxCollectionLength = 2_000_000L,
            maxStringBytes = 32L * 1024L * 1024L,
            maxChunks = 131_072L,
            maxDocumentBytes = 32L * 1024L * 1024L,
        )

    /**
     * Strict generic codec for Ouroboros mini-protocols and tracing wire frames.
     * Rejects duplicate map keys with full key tracking and bounded resource limits.
     */
    val protocolCodec: CborCodec =
        Cbor(
            decoderConfig =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    allowIndefiniteLength = true,
                    mapKeyTracking = MapKeyTracking.FULL,
                    streamConstraints = protocolConstraints,
                ),
            encoderConfig = CborEncoderConfig.DEFAULT,
        )

    /**
     * Permissive codec for external/tracing payloads that may contain duplicate map keys.
     */
    val permissiveProtocolCodec: CborCodec =
        Cbor(
            decoderConfig =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.OVERWRITE_WITH_LAST,
                    allowIndefiniteLength = true,
                    mapKeyTracking = MapKeyTracking.BOUNDED,
                    streamConstraints = protocolConstraints,
                ),
            encoderConfig = CborEncoderConfig.DEFAULT,
        )

    /**
     * Wire-preserving codec for Cardano blocks, transactions, and genesis addresses.
     * Uses [DuplicateMapKeyPolicy.KEEP_ALL] so [CborMap.entryPairs] retains every wire entry
     * in exact order for era-specific duplicate checks (including PlutusData maps and historical eras)
     * while retaining exact raw slices via [CborCodec.decodeLazyFull].
     */
    val ledgerCodec: CborCodec =
        Cbor(
            decoderConfig =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.KEEP_ALL,
                    allowIndefiniteLength = true,
                    mapKeyTracking = MapKeyTracking.NONE,
                    streamConstraints = ledgerConstraints,
                ),
            encoderConfig = CborEncoderConfig.DEFAULT,
        )

    /**
     * Canonical length-first Cardano codec (RFC 7049 section 3.9 / RFC 8949 section 4.2.3).
     */
    val canonicalCodec: CborCodec =
        Cbor(
            decoderConfig =
                CborDecoderConfig(
                    duplicateMapKeyPolicy = DuplicateMapKeyPolicy.REJECT,
                    allowIndefiniteLength = true,
                    mapKeyTracking = MapKeyTracking.FULL,
                    streamConstraints = ledgerConstraints,
                ),
            encoderConfig = CborEncoderConfig.LENGTH_FIRST_CANONICAL,
        )

    private val cardanoByEra: Map<CardanoEra, CardanoCbor> =
        CardanoEra.entries.associateWith { era ->
            CardanoCbor(
                era = era,
                decoderConfig = era.decoderConfig.copy(streamConstraints = ledgerConstraints),
                encoderConfig = era.encoderConfig,
                maxMessageBytes = ledgerConstraints.maxDocumentBytes,
            )
        }

    fun cardano(era: CardanoEra): CardanoCbor = cardanoByEra.getValue(era)

    fun cardanoForEraId(eraId: Int): CardanoCbor = cardano(CardanoEra.fromEraId(eraId))

    fun decodeProtocol(bytes: ByteArray): CborDataItem = protocolCodec.decodeFull(bytes)

    fun decodeProtocol(buffer: ByteBuffer): CborDataItem = protocolCodec.decodeFull(buffer)

    fun decodeLedger(bytes: ByteArray): CborDataItem = ledgerCodec.decodeLazyFull(bytes)

    fun decodeLedger(buffer: ByteBuffer): CborDataItem = ledgerCodec.decodeLazyFull(buffer)
}

/**
 * Streams CBOR directly into this [ByteBuffer] without materializing an intermediate AST.
 */
fun ByteBuffer.writeCbor(
    config: CborEncoderConfig = CborEncoderConfig.DEFAULT,
    block: CborStreamWriter.() -> Unit,
): ByteBuffer {
    val encoded = cborBytes(config = config, block = block)
    put(encoded)
    return this
}

/**
 * Returns the exact wire-encoded bytes retained from decoding this [CborDataItem],
 * falling back to encoding via [JormanagerCbor.ledgerCodec] if the item was constructed in memory.
 */
fun CborDataItem.rawBytes(): ByteArray = Cbor.rawBytesOrNull(this) ?: JormanagerCbor.ledgerCodec.encodeToByteArray(this)

/**
 * Returns a read-only [LongByteBuffer] slice of the exact wire bytes of this [CborDataItem].
 */
fun CborDataItem.rawSlice(): LongByteBuffer = Cbor.rawSliceOrNull(this) ?: LongByteBuffer.wrap(rawBytes())

/**
 * Returns the exact wire byte length of this [CborDataItem] without copying when a slice is retained.
 */
fun CborDataItem.rawByteLength(): Int = Cbor.rawSliceOrNull(this)?.remaining()?.toInt() ?: rawBytes().size

/**
 * Computes Blake2b-256 directly over the retained wire bytes of this [CborDataItem] without re-encoding.
 */
fun CborDataItem.hash256(): ByteArray = Blake2b.hash256(rawBytes())

fun CborDataItem.isUntagged(): Boolean = tag == null

fun CborDataItem.requireUntaggedArray(message: () -> String = { "Expected CBOR array" }): CborArray {
    require(tag == null && this is CborArray, message)
    return this
}

fun CborDataItem.requireUntaggedMap(message: () -> String = { "Expected CBOR map" }): CborMap {
    require(tag == null && this is CborMap, message)
    return this
}

fun CborDataItem.requireUntaggedEntries(message: () -> String = { "Expected CBOR map" }): List<Pair<CborDataItem, CborDataItem>> = requireUntaggedMap(message).entryPairs

fun CborDataItem.requireUntaggedByteString(message: () -> String = { "Expected CBOR byte string" }): CborByteString {
    require(tag == null && this is CborByteString, message)
    return this
}

fun CborDataItem.requireUntaggedBytes(message: () -> String = { "Expected CBOR byte string" }): ByteArray = requireUntaggedByteString(message).toByteArray()

fun CborDataItem.requireUntaggedText(message: () -> String = { "Expected CBOR text string" }): String {
    require(tag == null && this is CborTextString, message)
    return value
}

fun CborDataItem.requireUntaggedTextBytes(message: () -> String = { "Expected CBOR text string" }): ByteArray = requireUntaggedText(message).toByteArray(Charsets.UTF_8)

fun CborDataItem.requireUntaggedUnsigned(message: () -> String = { "Expected unsigned integer" }): BigInteger {
    require(tag == null && this is CborInteger && majorType == CborMajorType.POSITIVE_INTEGER, message)
    return value
}

fun CborDataItem.requireUntaggedUnsignedLong(message: () -> String = { "Expected unsigned 64-bit integer" }): Long {
    require(tag == null && this is CborInteger && majorType == CborMajorType.POSITIVE_INTEGER, message)
    return longValueExact()
}

fun CborDataItem.requireUntaggedInteger(message: () -> String = { "Expected integer" }): BigInteger {
    require(tag == null && this is CborInteger, message)
    return value
}

fun CborDataItem.requireUntaggedBoolean(message: () -> String = { "Expected boolean" }): Boolean {
    require(tag == null && this is CborSimpleValue && (this == CborSimpleValue.TRUE || this == CborSimpleValue.FALSE), message)
    return booleanValue
}

fun CborDataItem.isUntaggedNull(): Boolean = tag == null && this is CborSimpleValue && this == CborSimpleValue.NULL

fun CborDataItem.requireOutermostTag(
    expectedTag: Long,
    message: () -> String = { "Expected tag $expectedTag" },
): CborDataItem {
    require(CborTag.hasOutermostTag(this, expectedTag), message)
    return CborTag.untag(this, expectedTag)
}
