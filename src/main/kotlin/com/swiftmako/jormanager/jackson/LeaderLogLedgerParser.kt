package com.swiftmako.jormanager.jackson

import com.swiftmako.jormanager.ktx.sumByBigInteger
import com.swiftmako.jormanager.model.LeaderLogLedger
import com.swiftmako.jormanager.model.StakeFraction
import java.io.InputStream
import java.math.BigDecimal
import java.math.BigInteger
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.json.JsonFactory

class LeaderLogLedgerParser(
    private val poolIds: Set<String>,
) {
    private data class EntropyResult(
        val contents: String?,
        val wasSet: Boolean,
    )

    private class ProposalAccumulator(
        var dProposalVotes: Int = 0,
        var futureDecentralizationParameter: BigDecimal = BigDecimal("-1"),
        var futureExtraPraosEntropy: String? = null,
        var isFutureEntropySet: Boolean = false,
    )

    fun parse(json: String): LeaderLogLedger = JSON_FACTORY.createParser(ObjectReadContext.empty(), json).use(::parse)

    fun parse(inputStream: InputStream): LeaderLogLedger = JSON_FACTORY.createParser(ObjectReadContext.empty(), inputStream).use(::parse)

    fun parse(parser: JsonParser): LeaderLogLedger {
        var decentralizationParameter = BigDecimal("-1")
        var extraPraosEntropy: String? = null
        val poolIdToSigma = mutableMapOf<String, StakeFraction>()
        val futurePoolIdToSigma = mutableMapOf<String, StakeFraction>()
        val proposalState = ProposalAccumulator()
        var isLedgerV2 = false
        var isLedgerV3 = false

        val rootToken = parser.nextToken()
        check(rootToken == JsonToken.START_OBJECT) { "Expected JSON object for leader log ledger but got $rootToken" }

        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val fieldName = parser.currentName() ?: continue
            val valueToken = parser.nextToken()
            when (fieldName) {
                "stateBefore" -> {
                    check(valueToken == JsonToken.START_OBJECT) { "Expected object for stateBefore but got $valueToken" }
                    isLedgerV3 = true
                }
                "nesEs" -> {
                    check(valueToken == JsonToken.START_OBJECT) { "Expected object for nesEs but got $valueToken" }
                    isLedgerV2 = true
                }
                "esPp" -> {
                    if (valueToken == JsonToken.START_OBJECT) {
                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                            val ppField = parser.currentName() ?: continue
                            val ppToken = parser.nextToken()
                            when (ppField) {
                                "decentralisationParam" -> {
                                    if (ppToken != JsonToken.VALUE_NULL) {
                                        decentralizationParameter = BigDecimal(parser.string)
                                    }
                                }
                                "extraEntropy" -> {
                                    if (ppToken == JsonToken.START_OBJECT) {
                                        extraPraosEntropy = parseExtraEntropy(parser).contents
                                    } else {
                                        parser.skipChildren()
                                    }
                                }
                                else -> parser.skipChildren()
                            }
                        }
                    } else {
                        parser.skipChildren()
                    }
                }
                "esSnapshots" -> {
                    if (valueToken == JsonToken.START_OBJECT) {
                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                            val snapField = parser.currentName() ?: continue
                            val snapToken = parser.nextToken()
                            when (snapField) {
                                "pstakeSet", "_pstakeSet" -> {
                                    check(snapToken == JsonToken.START_OBJECT) { "Expected object for $snapField" }
                                    calculateSigmaValues(parser, poolIdToSigma)
                                }
                                "pstakeMark", "_pstakeMark" -> {
                                    check(snapToken == JsonToken.START_OBJECT) { "Expected object for $snapField" }
                                    calculateSigmaValues(parser, futurePoolIdToSigma)
                                }
                                else -> parser.skipChildren()
                            }
                        }
                    } else {
                        parser.skipChildren()
                    }
                }
                "esLState" -> {
                    if (valueToken == JsonToken.START_OBJECT) {
                        parseEsLState(parser, isLedgerV3, proposalState)
                    } else {
                        parser.skipChildren()
                    }
                }
                else -> parser.skipChildren()
            }
        }

        if (isLedgerV3 || isLedgerV2) {
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                parser.nextToken()
                parser.skipChildren()
            }
        }

        val resolvedFutureDecentralization =
            if (proposalState.futureDecentralizationParameter < BigDecimal.ZERO) {
                decentralizationParameter
            } else {
                proposalState.futureDecentralizationParameter
            }

        val resolvedFutureEntropy =
            if (proposalState.futureExtraPraosEntropy == null && !proposalState.isFutureEntropySet) {
                extraPraosEntropy
            } else {
                proposalState.futureExtraPraosEntropy
            }

        return LeaderLogLedger(
            decentralizationParameter = decentralizationParameter,
            futureDecentralizationParameter = resolvedFutureDecentralization,
            poolIdToSigma = poolIdToSigma,
            futurePoolIdToSigma = futurePoolIdToSigma,
            extraPraosEntropy = extraPraosEntropy,
            futureExtraPraosEntropy = resolvedFutureEntropy,
        )
    }

    private fun parseEsLState(
        parser: JsonParser,
        isLedgerV3: Boolean,
        proposalState: ProposalAccumulator,
    ) {
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val lStateField = parser.currentName() ?: continue
            val lStateToken = parser.nextToken()
            if ((lStateField == "utxoState" || lStateField == "_utxoState") && lStateToken == JsonToken.START_OBJECT) {
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    val utxoField = parser.currentName() ?: continue
                    val utxoToken = parser.nextToken()
                    if ((utxoField == "ppups" || utxoField == "_ppups") && utxoToken == JsonToken.START_OBJECT) {
                        while (parser.nextToken() != JsonToken.END_OBJECT) {
                            val ppupsField = parser.currentName() ?: continue
                            val ppupsToken = parser.nextToken()
                            if (ppupsField == "proposals") {
                                if (isLedgerV3 && ppupsToken == JsonToken.START_ARRAY) {
                                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                                        if (parser.currentToken() == JsonToken.START_ARRAY) {
                                            while (parser.nextToken() != JsonToken.END_ARRAY) {
                                                // Consume voter id string, then proposal object
                                                val proposalToken = parser.nextToken()
                                                if (proposalToken == JsonToken.START_OBJECT) {
                                                    parseProposalObject(
                                                        parser = parser,
                                                        decentralisationField = "decentralisationParam",
                                                        entropyField = "extraEntropy",
                                                        requiredVotes = 1,
                                                        state = proposalState,
                                                    )
                                                } else if (proposalToken != JsonToken.END_ARRAY) {
                                                    parser.skipChildren()
                                                } else {
                                                    break
                                                }
                                            }
                                        } else {
                                            parser.skipChildren()
                                        }
                                    }
                                } else if (!isLedgerV3 && ppupsToken == JsonToken.START_OBJECT) {
                                    while (parser.nextToken() != JsonToken.END_OBJECT) {
                                        // Key is voter id, value is proposal object
                                        val proposalToken = parser.nextToken()
                                        if (proposalToken == JsonToken.START_OBJECT) {
                                            parseProposalObject(
                                                parser = parser,
                                                decentralisationField = "_d",
                                                entropyField = "_extraEntropy",
                                                requiredVotes = 5,
                                                state = proposalState,
                                            )
                                        } else {
                                            parser.skipChildren()
                                        }
                                    }
                                } else {
                                    parser.skipChildren()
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
    }

    private fun parseProposalObject(
        parser: JsonParser,
        decentralisationField: String,
        entropyField: String,
        requiredVotes: Int,
        state: ProposalAccumulator,
    ) {
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val propField = parser.currentName() ?: continue
            val propToken = parser.nextToken()
            when (propField) {
                decentralisationField -> {
                    if (propToken != JsonToken.VALUE_NULL) {
                        state.dProposalVotes++
                        if (state.dProposalVotes == requiredVotes) {
                            state.futureDecentralizationParameter = BigDecimal(parser.string)
                        } else {
                            parser.skipChildren()
                        }
                    }
                }
                entropyField -> {
                    if (propToken == JsonToken.START_OBJECT) {
                        val entropy = parseExtraEntropy(parser)
                        if (entropy.contents != null) {
                            state.futureExtraPraosEntropy = entropy.contents
                        }
                        if (entropy.wasSet) {
                            state.isFutureEntropySet = true
                        }
                    } else {
                        parser.skipChildren()
                    }
                }
                else -> parser.skipChildren()
            }
        }
    }

    private fun parseExtraEntropy(parser: JsonParser): EntropyResult {
        var contents: String? = null
        var wasSet = false
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName() ?: continue
            val token = parser.nextToken()
            when (field) {
                "contents" -> {
                    if (token != JsonToken.VALUE_NULL) {
                        contents = parser.string
                        wasSet = true
                    }
                }
                "tag" -> {
                    if (token != JsonToken.VALUE_NULL) {
                        parser.string
                        wasSet = true
                    }
                }
                else -> parser.skipChildren()
            }
        }
        return EntropyResult(contents = contents, wasSet = wasSet)
    }

    private fun calculateSigmaValues(
        parser: JsonParser,
        poolIdToSigma: MutableMap<String, StakeFraction>,
    ) {
        val stakeKeyToValue = mutableMapOf<String, BigInteger>()
        val stakeKeyToPoolId = mutableMapOf<String, String>()

        while (parser.nextToken() != JsonToken.END_OBJECT) {
            val field = parser.currentName() ?: continue
            val token = parser.nextToken()
            when (field) {
                "stake", "_stake" -> {
                    check(token == JsonToken.START_ARRAY) { "Expected array for $field but got $token" }
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        check(parser.currentToken() == JsonToken.START_ARRAY) { "Expected stake pair array" }
                        val stakeKey = readCredentialKeyHash(parser)
                        parser.nextToken()
                        val stakeValue = BigDecimal(parser.string).toBigInteger()
                        if (stakeValue > BigInteger.ZERO) {
                            stakeKeyToValue[stakeKey] = stakeValue
                        }
                        check(parser.nextToken() == JsonToken.END_ARRAY) { "Expected end of stake pair array" }
                    }
                }
                "delegations", "_delegations" -> {
                    check(token == JsonToken.START_ARRAY) { "Expected array for $field but got $token" }
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        check(parser.currentToken() == JsonToken.START_ARRAY) { "Expected delegation pair array" }
                        val stakeKey = readCredentialKeyHash(parser)
                        parser.nextToken()
                        val poolId = parser.string
                        stakeKeyToPoolId[stakeKey] = poolId
                        check(parser.nextToken() == JsonToken.END_ARRAY) { "Expected end of delegation pair array" }
                    }
                }
                else -> parser.skipChildren()
            }
        }

        val totalDelegatedStake = stakeKeyToValue.values.sumByBigInteger { it }
        poolIds.forEach { poolId ->
            val delegatedStake =
                stakeKeyToPoolId
                    .filter { it.value == poolId }
                    .keys
                    .sumByBigInteger { stakeKey -> stakeKeyToValue[stakeKey] ?: BigInteger.ZERO }
            poolIdToSigma[poolId] = StakeFraction(delegatedStake, totalDelegatedStake)
        }
    }

    private fun readCredentialKeyHash(parser: JsonParser): String {
        check(parser.nextToken() == JsonToken.START_OBJECT) { "Expected credential object" }
        var stakeKey: String? = null
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            parser.nextToken()
            if (stakeKey == null) {
                stakeKey = parser.string
            } else {
                parser.skipChildren()
            }
        }
        return checkNotNull(stakeKey) { "Missing credential key hash" }
    }

    companion object {
        private val JSON_FACTORY = JsonFactory()
    }
}
