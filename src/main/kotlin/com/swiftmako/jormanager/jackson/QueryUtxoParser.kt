package com.swiftmako.jormanager.jackson

import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.model.NativeAsset
import com.swiftmako.jormanager.model.Utxo
import com.swiftmako.jormanager.repositories.LedgerRepository
import com.swiftmako.jormanager.utils.Bech32
import java.io.InputStream
import java.math.BigDecimal
import java.math.BigInteger
import org.springframework.stereotype.Component
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.json.JsonFactory

@Component
class QueryUtxoParser {
    data class AddressedUtxo(
        val address: String?,
        val utxo: Utxo,
    )

    fun parse(json: String): List<Utxo>? = parseWithAddresses(json)?.map { it.utxo }

    fun parse(inputStream: InputStream): List<Utxo>? = parseWithAddresses(inputStream)?.map { it.utxo }

    fun parseWithAddresses(json: String): List<AddressedUtxo>? = JSON_FACTORY.createParser(ObjectReadContext.empty(), json).use(::parseWithAddresses)

    fun parseWithAddresses(inputStream: InputStream): List<AddressedUtxo>? = JSON_FACTORY.createParser(ObjectReadContext.empty(), inputStream).use(::parseWithAddresses)

    fun parseWithAddresses(parser: JsonParser): List<AddressedUtxo>? {
        val firstToken = parser.nextToken() ?: return null
        if (firstToken == JsonToken.VALUE_NULL) {
            return null
        }
        check(firstToken == JsonToken.START_OBJECT) { "Expected JSON object for query utxo but got $firstToken" }

        val entries = mutableListOf<AddressedUtxo>()
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val hashAndTxIx = checkNotNull(parser.currentName()) { "Missing UTxO key" }
            val hash = hashAndTxIx.substringBefore('#')
            val ix = hashAndTxIx.substringAfter('#').toLong()
            val valueToken = parser.nextToken()
            check(valueToken == JsonToken.START_OBJECT) { "Expected UTxO entry object for $hashAndTxIx but got $valueToken" }

            val nativeAssets = mutableListOf<NativeAsset>()
            var lovelace: BigInteger? = null
            var normalizedAddress: String? = null

            while (parser.nextToken() != JsonToken.END_OBJECT) {
                val fieldName = parser.currentName() ?: continue
                val fieldToken = parser.nextToken()
                when (fieldName) {
                    "value" -> {
                        check(fieldToken == JsonToken.START_OBJECT) { "Expected object for UTxO value but got $fieldToken" }
                        var parsedLovelace = BigInteger.ZERO
                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                            val policyOrCoin = checkNotNull(parser.currentName())
                            val innerToken = parser.nextToken()
                            if (policyOrCoin == "lovelace") {
                                parsedLovelace = BigDecimal(parser.string).toBigInteger()
                            } else {
                                check(innerToken == JsonToken.START_OBJECT) {
                                    "Expected asset map for policy $policyOrCoin but got $innerToken"
                                }
                                while (parser.nextToken() != JsonToken.END_OBJECT) {
                                    val assetName = parser.currentName()
                                    parser.nextToken()
                                    val amount = BigDecimal(parser.string).toBigInteger()
                                    if (assetName != null && policyOrCoin.isNotBlank() && amount > BigInteger.ZERO) {
                                        nativeAssets.add(NativeAsset(assetName, policyOrCoin, amount))
                                    }
                                }
                            }
                        }
                        lovelace = parsedLovelace
                    }
                    "address" -> {
                        normalizedAddress =
                            if (fieldToken == JsonToken.VALUE_NULL) {
                                null
                            } else {
                                normalizeAddress(parser.string)
                            }
                    }
                    else -> parser.skipChildren()
                }
            }

            if (lovelace != null) {
                entries.add(AddressedUtxo(normalizedAddress, Utxo(hash, ix, lovelace, nativeAssets)))
            }
        }
        return entries
    }

    companion object {
        private val JSON_FACTORY = JsonFactory()
        private val HEX_ADDRESS_REGEX = Regex("^[0-9a-fA-F]+$")

        fun normalizeAddress(raw: String): String {
            val trimmed = raw.trim()
            require(trimmed.isNotEmpty()) { "Empty UTxO address" }
            if (trimmed.length % 2 == 0 && HEX_ADDRESS_REGEX.matches(trimmed)) {
                return LedgerRepository.addressText(trimmed.hexToByteArray())
            }
            if (trimmed.startsWith("addr1", ignoreCase = true) || trimmed.startsWith("addr_test1", ignoreCase = true)) {
                return try {
                    val decoded = Bech32.decode(trimmed)
                    if (decoded.bytes.isNotEmpty()) {
                        LedgerRepository.addressText(decoded.bytes)
                    } else {
                        trimmed.lowercase()
                    }
                } catch (_: IllegalArgumentException) {
                    trimmed.lowercase()
                }
            }
            return trimmed
        }
    }
}
