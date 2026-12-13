package com.swiftmako.jormanager.jackson

import com.swiftmako.jormanager.model.PoolLedger
import com.swiftmako.jormanager.model.PoolLedgerParams
import java.io.InputStream
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

class PoolLedgerParser(
    private val jsonMapper: JsonMapper,
    private val poolIds: Set<String>,
) {
    fun parse(json: String): PoolLedger = jsonMapper.createParser(json).use(::parse)

    fun parse(inputStream: InputStream): PoolLedger = jsonMapper.createParser(inputStream).use(::parse)

    fun parse(parser: JsonParser): PoolLedger {
        val poolIdToLedgerParams = mutableMapOf<String, PoolLedgerParams>()
        val poolIdToFutureLedgerParams = mutableMapOf<String, PoolLedgerParams>()

        val rootToken = parser.nextToken()
        check(rootToken == JsonToken.START_OBJECT) { "Expected JSON object for pool ledger state but got $rootToken" }

        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val rootField = parser.currentName() ?: continue
            val token = parser.nextToken()
            if ((rootField == "nesEs" || rootField == "stateBefore") && token == JsonToken.START_OBJECT) {
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    val nesField = parser.currentName() ?: continue
                    val nesToken = parser.nextToken()
                    if (nesField == "esLState" && nesToken == JsonToken.START_OBJECT) {
                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                            val lStateField = parser.currentName() ?: continue
                            val lStateToken = parser.nextToken()
                            if ((lStateField == "_delegationState" || lStateField == "certState") && lStateToken == JsonToken.START_OBJECT) {
                                while (parser.nextToken() != JsonToken.END_OBJECT) {
                                    val delField = parser.currentName() ?: continue
                                    val delToken = parser.nextToken()
                                    if ((delField == "_pstate" || delField == "pstate") && delToken == JsonToken.START_OBJECT) {
                                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                                            val pstateField = parser.currentName() ?: continue
                                            val pstateToken = parser.nextToken()
                                            when {
                                                (pstateField == "_pParams" || pstateField == "pParams" || pstateField == "stakePools") &&
                                                    pstateToken == JsonToken.START_OBJECT ->
                                                    parsePoolParamsMap(parser, poolIdToLedgerParams)
                                                (pstateField == "_fPParams" || pstateField == "fPParams" || pstateField == "futureStakePoolParams") &&
                                                    pstateToken == JsonToken.START_OBJECT ->
                                                    parsePoolParamsMap(parser, poolIdToFutureLedgerParams)
                                                else -> parser.skipChildren()
                                            }
                                        }
                                    } else {
                                        parser.skipChildren()
                                    }
                                }
                            } else {
                                parser.skipChildren()
                            }
                        }
                    } else {
                        parser.skipChildren()
                    }
                }
            } else {
                parser.skipChildren()
            }
        }

        return PoolLedger(
            poolIdToLedgerParams = poolIdToLedgerParams,
            poolIdToFutureLedgerParams = poolIdToFutureLedgerParams,
        )
    }

    private fun parsePoolParamsMap(
        parser: JsonParser,
        target: MutableMap<String, PoolLedgerParams>,
    ) {
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val poolId = parser.currentName() ?: continue
            parser.nextToken()
            if (poolId in poolIds) {
                target[poolId] =
                    jsonMapper
                        .readerFor(PoolLedgerParams::class.java)
                        .without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readValue(parser)
            } else {
                parser.skipChildren()
            }
        }
    }
}
