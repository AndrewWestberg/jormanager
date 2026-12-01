package com.swiftmako.jormanager.controllers

import com.squareup.moshi.JsonAdapter
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.WalletEntry
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.model.QueryTip
import com.swiftmako.jormanager.model.Utxo
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.ProtocolParametersRepository
import com.swiftmako.jormanager.repositories.WalletRepository
import com.swiftmako.jormanager.services.PoolStateParser
import com.swiftmako.jormanager.services.WalletTransactionBuilder
import java.math.BigInteger
import org.springframework.data.repository.findByIdOrNull
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

internal class AdminCliTransactionSupport(
    private val json: ObjectMapper,
    private val nodes: NodeRepository,
    private val hosts: HostRepository,
    private val files: FileRepository,
    private val wallets: WalletRepository,
    private val eras: CardanoRepository,
    private val parameters: ProtocolParametersRepository,
    private val walletUtils: WalletUtils,
    private val builder: WalletTransactionBuilder,
    private val ledger: LedgerDao,
    private val genesisAdapter: JsonAdapter<GenesisShelley>? = null,
    private val tipAdapter: JsonAdapter<QueryTip>? = null,
) {
    data class Target(
        val observer: Node,
        val pool: Node? = null,
        val host: Host,
        val connection: HostConnection,
        val era: String,
        val network: List<String>,
        val magic: String,
        val socketArgs: List<String>,
        val socket: String,
    ) {
        val requiredPool: Node get() = requireNotNull(pool) { "Pool target unavailable" }
    }

    data class RegisteredPoolQuery(
        val rawState: JsonNode,
        val normalized: PoolStateParser.NormalizedPoolState,
    )

    fun resolveTarget(
        poolId: Long? = null,
        observerId: Long? = null,
        requireObserverNotDeleted: Boolean = false,
        strictGenesis: Boolean = true,
    ): Target {
        val observerCandidate = if (observerId == null) nodes.findDefault() else nodes.findByIdOrNull(observerId)
        val observer = if (poolId == null && !strictGenesis) observerCandidate ?: error("Default node not found") else requireNotNull(observerCandidate) { "Observer not found" }
        if (requireObserverNotDeleted && poolId == null) require(!observer.isDeleted) { "Observer unavailable" }
        val pool = poolId?.let { id ->
            val found = requireNotNull(nodes.findByIdOrNull(id)) { "Pool not found" }
            if (requireObserverNotDeleted) {
                require(!observer.isDeleted && !found.isDeleted && !found.poolId.isNullOrBlank()) { "Pool or observer unavailable" }
            } else {
                require(!found.isDeleted && !found.poolId.isNullOrBlank()) { "Target is not a managed pool" }
            }
            require(eras.networkKey(found) == eras.networkKey(observer)) { "Pool and observer are on different networks" }
            found
        }
        val hostCandidate = hosts.findByIdOrNull(observer.hostId)
        val host = if (poolId == null && !strictGenesis) hostCandidate ?: error("Node host not found") else requireNotNull(hostCandidate) { "Observer host not found" }
        val genesisContent = requireNotNull(files.findByIdOrNull(observer.genesisShelleyFileId)).content
        val network = parseGenesisNetwork(genesisContent, strictGenesis)
        val magic = network.joinToString(" ")
        val socketArgs = listOf("--socket-path", "${host.nodeHomePath}/${observer.name}/db/socket")
        val socket = socketArgs.joinToString(" ")
        val era = eras.getEra(host, observer, magic, socket)
        return Target(observer, pool, host, HostConnection(host, observer), era, network, magic, socketArgs, socket)
    }

    private fun parseGenesisNetwork(
        genesisContent: String,
        strictGenesis: Boolean,
    ): List<String> {
        if (strictGenesis) {
            val genesis = json.readTree(genesisContent)
            return when (genesis.path("networkId").asString().lowercase()) {
                "mainnet" -> listOf("--mainnet")
                "testnet" -> {
                    val magic = genesis.path("networkMagic").asString()
                    require(magic.matches(Regex("[0-9]+"))) { "Invalid testnet network magic" }
                    listOf("--testnet-magic", magic)
                }
                else -> throw IllegalArgumentException("Network ID unavailable")
            }
        }
        if (genesisAdapter != null) {
            val genesis = genesisAdapter.fromJson(genesisContent) ?: error("Invalid Shelley genesis")
            return if (genesis.networkId.equals("testnet", true)) listOf("--testnet-magic", genesis.networkMagic.toString()) else listOf("--mainnet")
        }
        val genesis = json.readTree(genesisContent)
        return if (genesis.path("networkId").asString().equals("testnet", true)) listOf("--testnet-magic", genesis.path("networkMagic").asString()) else listOf("--mainnet")
    }

    fun cmd(
        target: Target,
        args: List<String>,
    ): String = target.connection.commandArgs(args).trim()

    fun query(
        target: Target,
        vararg args: String,
    ): String = cmd(target, listOf(target.host.cardanoCliPath, target.era, "query") + args + target.network + target.socketArgs + "--output-json")

    fun ttlFromSlot(slot: Long): Long = Math.addExact(slot, ADMIN_TTL_SLOTS)

    fun parseTipEpoch(tip: JsonNode): Long =
        tip.path("epoch").takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()
            ?: throw IllegalStateException("Current epoch unavailable")

    fun parseValidatedTipExpiry(
        target: Target,
        tip: JsonNode,
    ): Long {
        val slot = tip.path("slot")
        require(
            slot.isIntegralNumber && slot.canConvertToLong() && slot.asLong() >= 0 &&
                tip.path("era").asString().equals(target.era, true) &&
                tip.path("hash").asString().matches(Regex("[0-9a-fA-F]{64}")),
        ) { "Current slot unavailable" }
        return ttlFromSlot(slot.asLong())
    }

    fun queryTipExpiry(
        target: Target,
        validateTipMetadata: Boolean = true,
    ): Long {
        val raw = query(target, "tip")
        if (!validateTipMetadata && tipAdapter != null) return ttlFromSlot(requireNotNull(tipAdapter.fromJson(raw)).slot)
        val tip = json.readTree(raw)
        if (validateTipMetadata) return parseValidatedTipExpiry(target, tip)
        val slot = tip.path("slot")
        require(slot.isIntegralNumber && slot.canConvertToLong()) { "Current slot unavailable" }
        return ttlFromSlot(slot.asLong())
    }

    fun queryRegisteredPoolState(
        target: Target,
        missingDepositMessage: String = "Registered pool state unavailable",
    ): RegisteredPoolQuery {
        val expectedPoolId = requireNotNull(target.requiredPool.poolId)
        val poolState = json
            .reader()
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .readTree(query(target, "pool-state", "--stake-pool-id", expectedPoolId))
        return RegisteredPoolQuery(poolState, PoolStateParser.parseRegistered(poolState, expectedPoolId, missingDepositMessage))
    }

    fun resolveFeePayer(
        payerAccountId: Long,
        requirePayerNotDeleted: Boolean,
    ): WalletEntry {
        val candidate = wallets.findByIdOrNull(payerAccountId)
        val payer = if (requirePayerNotDeleted) requireNotNull(candidate) { "Fee payer not found" } else candidate ?: error("Fee payer not found")
        if (requirePayerNotDeleted) {
            require(!payer.deleted && payer.paymentSkey != null) { "Fee payer cannot sign" }
        } else {
            requireNotNull(payer.paymentSkey) { "Fee payer signing key unavailable" }
        }
        return payer
    }

    fun queryProtocolParameters(target: Target): String = parameters.query(target.host, target.observer, target.connection, target.era, target.magic, target.socket)

    fun queryFeePayerUtxos(
        target: Target,
        payer: WalletEntry,
        emptyMessage: String = "Available fee payer inputs unavailable",
    ): List<Utxo> =
        walletUtils
            .getUtxos(target.host, target.connection, target.magic, target.socket, target.era, payer.paymentAddr)
            .also { require(it.isNotEmpty()) { emptyMessage } }

    fun buildAdminTransaction(
        target: Target,
        payer: WalletEntry,
        utxos: List<Utxo>,
        protocolParameters: String,
        protocolPath: String,
        bodyPath: String,
        validUntil: Long,
        witnessCount: Int,
        extraPayloadBytes: Int,
        deposits: BigInteger = BigInteger.ZERO,
        extraArgs: List<String> = emptyList(),
    ): WalletTransactionBuilder.CliBody {
        val selectedInputs = builder.selectAdminInputs(utxos, payer.paymentAddr, protocolParameters, validUntil, witnessCount, extraPayloadBytes, deposits)
        target.connection.commandWriteFile(protocolPath, protocolParameters)
        val refScriptSize = walletUtils.queryReferenceScriptSize(target.host, target.connection, target.magic, target.socket, target.era, selectedInputs)
        return builder.build(
            host = target.host,
            connection = target.connection,
            era = target.era,
            inputs = selectedInputs,
            outputs = emptyList(),
            changeAddress = payer.paymentAddr,
            deposits = deposits,
            extraArgs = extraArgs,
            protocolParameters = protocolParameters,
            protocolPath = protocolPath,
            witnessCount = witnessCount,
            bodyPath = bodyPath,
            validUntil = validUntil,
            referenceScriptSize = refScriptSize,
        )
    }

    fun <R> signAndSubmit(
        target: Target,
        built: WalletTransactionBuilder.CliBody,
        protocolParameters: String,
        bodyPath: String,
        signedPath: String,
        keyPathPrefix: String,
        signingKeys: List<File>,
        spendingPassword: String,
        onSubmitted: (WalletTransactionBuilder.CliBody) -> R,
    ): R {
        val secretPaths = mutableListOf<String>()
        try {
            signingKeys.forEachIndexed { index, key ->
                val path = "$keyPathPrefix$index.skey"
                secretPaths += path
                target.connection.commandWriteSecret(path, walletUtils.getSKeyContent(key, spendingPassword))
            }
            val signArgs = mutableListOf(target.host.cardanoCliPath, target.era, "transaction", "sign", "--tx-body-file", bodyPath)
            secretPaths.forEach { signArgs += listOf("--signing-key-file", it) }
            signArgs += target.network
            signArgs += listOf("--out-file", signedPath)
            cmd(target, signArgs)
            val envelope = target.connection.commandReadFile(signedPath)
            builder.validateSignedEnvelopeSize(envelope, protocolParameters)
            cmd(target, listOf(target.host.cardanoCliPath, target.era, "transaction", "submit", "--tx-file", signedPath) + target.network + target.socketArgs)
            ledger.recordSubmitted(target.host, target.observer, target.era, built.txId, envelope)
            return onSubmitted(built)
        } finally {
            cleanup(target, listOf(signedPath) + secretPaths)
        }
    }

    fun cleanup(
        target: Target,
        paths: List<String>,
    ) {
        if (paths.isNotEmpty()) cmd(target, listOf("rm", "-f") + paths)
    }

    companion object {
        const val ADMIN_TTL_SLOTS = 21600L
    }
}
