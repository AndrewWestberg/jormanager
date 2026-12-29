package com.swiftmako.jormanager.controllers

import com.swiftmako.jormanager.controllers.utils.InvalidSpendingPasswordException
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.Relay
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.entities.WalletEntry
import com.swiftmako.jormanager.model.Metadata
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.ProtocolParametersRepository
import com.swiftmako.jormanager.repositories.RelayRepository
import com.swiftmako.jormanager.repositories.WalletRepository
import com.swiftmako.jormanager.services.PoolRegistrationCertificateBuilder
import com.swiftmako.jormanager.services.WalletTransactionBuilder
import io.github.oshai.kotlinlogging.KotlinLogging
import java.math.BigInteger
import java.util.UUID
import org.springframework.data.repository.findByIdOrNull
import org.springframework.messaging.handler.annotation.MessageMapping
import org.springframework.messaging.handler.annotation.SendTo
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Controller
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@Controller
class PoolRegistrationController(
    private val json: ObjectMapper,
    private val nodes: NodeRepository,
    hosts: HostRepository,
    private val files: FileRepository,
    private val wallets: WalletRepository,
    private val eras: CardanoRepository,
    parameters: ProtocolParametersRepository,
    private val walletUtils: WalletUtils,
    private val certificates: PoolRegistrationCertificateBuilder,
    builder: WalletTransactionBuilder,
    private val ledger: LedgerDao,
    private val nodeController: NodeController,
    private val relayRepository: RelayRepository,
    private val messages: SimpMessagingTemplate,
) {
    private val log = KotlinLogging.logger("PoolRegistrationController")
    private val cli = AdminCliTransactionSupport(json, nodes, hosts, files, wallets, eras, parameters, walletUtils, builder, ledger)

    data class SubmitRequest(
        val requestId: String,
        val nodeId: Long,
        val feePayerAccountId: Long,
        val keyId: Long? = null,
        val action: String,
        val changes: JsonNode? = null,
        val metadata: Metadata? = null,
        val spendingPassword: String
    ) {
        override fun toString() = "SubmitRequest(requestId=$requestId, nodeId=$nodeId, action=$action, spendingPassword='********')"
    }

    data class Result(
        val requestId: String,
        val txId: String,
        val networkKey: String,
        val era: String,
        val nodeId: Long,
        val fee: String,
        val deposit: String,
        val refund: String,
        val state: String,
        val action: String,
        val keyId: Long?,
        val publication: NodeController.PublishedPoolMetadata? = null
    )

    private fun observe(
        t: AdminCliTransactionSupport.Target,
        payerId: Long,
        action: String
    ): Triple<WalletEntry, String, JsonNode> {
        val payer = cli.resolveFeePayer(payerId, requirePayerNotDeleted = true)
        val protocol = cli.queryProtocolParameters(t)
        val missingMessage = if (action == "register") "Existing pool registration unavailable" else "Registered pool state unavailable"
        val (poolState, normalized) = cli.queryRegisteredPoolState(t, missingDepositMessage = missingMessage)
        val currentEpoch = cli.parseTipEpoch(json.readTree(cli.query(t, "tip")))
        if (action == "cancel") {
            val retirement = normalized.retiring
            require(retirement.isIntegralNumber && retirement.canConvertToLong() && retirement.asLong() > currentEpoch) {
                "Pool has no future scheduled retirement"
            }
        }
        return Triple(payer, protocol, poolState)
    }

    private fun parseRelays(
        poolNodeId: Long,
        relaysNode: JsonNode
    ): List<Relay> {
        if (relaysNode.isNull || !relaysNode.isArray) return emptyList()
        return relaysNode.values().mapNotNull { entry ->
            when {
                entry.has("single host address") && !entry.path("single host address").isNull -> {
                    val address = entry.path("single host address")
                    val ipv4 = address
                        .path("IPv4")
                        .takeIf { it.isString }
                        ?.asString()
                        ?.takeIf { it.isNotBlank() }
                    val ipv6 = address
                        .path("IPv6")
                        .takeIf { it.isString }
                        ?.asString()
                        ?.takeIf { it.isNotBlank() }
                    val addr = requireNotNull(ipv4 ?: ipv6) { "Invalid pool relay address" }
                    Relay(nodeId = poolNodeId, addr = addr, port = address.path("port").asInt())
                }
                entry.has("single host name") && !entry.path("single host name").isNull -> {
                    val single = entry.path("single host name")
                    Relay(nodeId = poolNodeId, addr = single.path("dnsName").asString(), port = single.path("port").asInt())
                }
                entry.has("multi host name") && !entry.path("multi host name").isNull -> {
                    val multi = entry.path("multi host name")
                    Relay(nodeId = poolNodeId, addr = multi.path("dnsName").asString(), port = multi.path("port").asInt(0))
                }
                else -> null
            }
        }
    }

    fun execute(input: SubmitRequest): Result {
        if (!walletUtils.isValidSpendingPassword(input.spendingPassword)) {
            throw InvalidSpendingPasswordException()
        }
        UUID.fromString(input.requestId)
        require(input.action in setOf("register", "rotate", "cancel", "update")) { "Unsupported pool action" }
        require(input.changes == null || input.changes.isObject) { "Invalid pool changes" }
        require(input.changes?.has("metadata") != true) { "Client metadata anchors are not accepted" }
        require(
            input.changes == null || input.changes.propertyNames().all {
                it in setOf("pledge", "cost", "margin", "relays", "ownerAccountIds", "rewardAccountId")
            }
        ) { "Invalid pool changes" }
        input.changes?.let { changes ->
            listOf("pledge", "cost").forEach { name ->
                changes.get(name)?.let { require(it.asString().matches(Regex("0|[1-9][0-9]*"))) { "Invalid pool amount" } }
            }
            changes.get("ownerAccountIds")?.let {
                require(
                    it.isArray && it.size() > 0 && it.all { id -> id.isIntegralNumber && id.canConvertToLong() && id.asLong() > 0 } &&
                        it
                            .values()
                            .map { id -> id.asLong() }
                            .distinct()
                            .size == it.size()
                ) { "Invalid pool owners" }
            }
            changes.get("rewardAccountId")?.let {
                require(it.isIntegralNumber && it.canConvertToLong() && it.asLong() > 0) { "Invalid reward account" }
            }
            changes.get("relays")?.let { require(it.isArray || it.isNull) { "Invalid pool relays" } }
            changes.get("margin")?.let {
                val margin = if (it.isNumber) {
                    it.decimalValue().toPlainString()
                } else if (it.isString) {
                    it.asString()
                } else {
                    ""
                }
                require(margin.matches(Regex("0|1|0\\.[0-9]+|1\\.0+"))) { "Invalid pool margin" }
            }
        }
        val observer = requireNotNull(nodes.findDefault()) { "Observer not found" }
        val pool = requireNotNull(nodes.findByIdOrNull(input.nodeId)) { "Pool not found" }
        require(!observer.isDeleted && !pool.isDeleted && !pool.poolId.isNullOrBlank()) { "Pool or observer unavailable" }
        val network = eras.networkKey(observer)
        require(eras.networkKey(pool) == network) { "Pool and observer are on different networks" }
        return ledger.withSubmissionLock(network) { submit(input, network) }
    }

    private fun submit(
        input: SubmitRequest,
        expectedNetwork: String,
    ): Result {
        val t = cli.resolveTarget(poolId = input.nodeId, requireObserverNotDeleted = true, strictGenesis = true)
        require(eras.networkKey(t.observer) == expectedNetwork) { "Observer network changed" }
        val pool = t.requiredPool
        if (t.era.equals("dijkstra", true) && input.action in setOf("register", "rotate")) require(input.keyId != null) { "Voting key required" }
        if (!t.era.equals("dijkstra", true)) require(input.keyId == null) { "Voting key is not valid for this era" }
        val (payer, protocol, poolState) = observe(t, input.feePayerAccountId, input.action)
        val inputs = cli.queryFeePayerUtxos(t, payer)
        val publication = input.metadata?.let { nodeController.publishPoolMetadata(pool, it, input.spendingPassword) }
        val changes = (input.changes as? tools.jackson.databind.node.ObjectNode)?.deepCopy() ?: json.createObjectNode()
        publication?.let { changes.set("metadata", json.readTree(json.writeValueAsString(mapOf("url" to it.url, "hash" to it.hash)))) }
        val prefix = "/tmp/jormanager-pool-registration-${UUID.randomUUID()}"
        val body = "$prefix.body"
        val protocolPath = "$prefix.protocol.json"
        val cert = certificates.build(
            t.host,
            t.observer,
            pool,
            t.era,
            t.network,
            poolState,
            input.action,
            input.keyId,
            input.spendingPassword,
            prefix,
            changes
        )
        val extraPaths = mutableListOf<String>()
        try {
            val stakeIds = (cert.ownerAccountIds + cert.rewardAccountId).distinct().sorted()
            val stakeStates = stakeIds.associateWith { id ->
                val account = requireNotNull(wallets.findByIdOrNull(id)) { "Stake account not found" }
                require(!account.deleted)
                val address = requireNotNull(account.stakingAddr) { "Stake address unavailable" }
                json.readTree(cli.query(t, "stake-address-info", "--address", address)).also { require(it.isArray && it.size() <= 1) }
            }
            // observe() requires an already-registered pool, so pool registration updates incur no pool deposit.
            check(cert.deposit == BigInteger.ZERO) { "Pool deposit does not match protocol parameters" }
            val signers = cert.signingFileIds.toMutableSet()
            val registrationCerts = mutableListOf<String>()
            val delegationCerts = mutableListOf<String>()
            var stakeDeposit = BigInteger.ZERO
            val stakeDepositPerAccount = json
                .readTree(protocol)
                .path("stakeAddressDeposit")
                .asString()
                .toBigInteger()
            stakeIds.forEach { accountId ->
                val account = requireNotNull(wallets.findByIdOrNull(accountId))
                if (requireNotNull(stakeStates[accountId]).isEmpty) {
                    val vkey = "$prefix.stake-$accountId.vkey"
                    val registration = "$prefix.stake-$accountId.cert"
                    extraPaths += listOf(vkey, registration)
                    t.connection.commandWriteFile(vkey, requireNotNull(account.stakingVkey).content)
                    cli.cmd(
                        t,
                        listOf(
                            t.host.cardanoCliPath,
                            t.era,
                            "stake-address",
                            "registration-certificate",
                            "--stake-verification-key-file",
                            vkey,
                            "--key-reg-deposit-amt",
                            stakeDepositPerAccount.toString(),
                            "--out-file",
                            registration
                        )
                    )
                    registrationCerts += registration
                    signers += requireNotNull(requireNotNull(account.stakingSkey).id)
                    stakeDeposit += stakeDepositPerAccount
                }
            }
            if (input.changes?.has("ownerAccountIds") == true) {
                val cold = "$prefix.delegate-cold.vkey"
                extraPaths += cold
                t.connection.commandWriteFile(cold, requireNotNull(files.findByIdOrNull(pool.coreVKeyId)).content)
                cert.ownerAccountIds.distinct().forEach { accountId ->
                    val owner = requireNotNull(wallets.findByIdOrNull(accountId))
                    val vkey = "$prefix.delegate-$accountId.vkey"
                    val delegation = "$prefix.delegate-$accountId.cert"
                    extraPaths += listOf(vkey, delegation)
                    t.connection.commandWriteFile(vkey, requireNotNull(owner.stakingVkey).content)
                    cli.cmd(
                        t,
                        listOf(
                            t.host.cardanoCliPath,
                            t.era,
                            "stake-address",
                            "stake-delegation-certificate",
                            "--stake-verification-key-file",
                            vkey,
                            "--cold-verification-key-file",
                            cold,
                            "--out-file",
                            delegation
                        )
                    )
                    delegationCerts += delegation
                    signers += requireNotNull(requireNotNull(owner.stakingSkey).id)
                }
            }
            val signingIds = signers.sorted()
            val certificates = registrationCerts + cert.certPath + delegationCerts
            val validUntil = cli.queryTipExpiry(t)
            val built = cli.buildAdminTransaction(
                target = t,
                payer = payer,
                utxos = inputs,
                protocolParameters = protocol,
                protocolPath = protocolPath,
                bodyPath = body,
                validUntil = validUntil,
                witnessCount = signingIds.size + 1,
                extraPayloadBytes = 400 + 128 * certificates.size,
                deposits = cert.deposit + stakeDeposit,
                extraArgs = certificates.flatMap { listOf("--certificate-file", it) },
            )
            val signingFiles = listOf(requireNotNull(payer.paymentSkey)) + signingIds.map { requireNotNull(files.findByIdOrNull(it)) }
            return cli.signAndSubmit(
                target = t,
                built = built,
                protocolParameters = protocol,
                bodyPath = body,
                signedPath = "$prefix.signed",
                keyPathPrefix = "$prefix.",
                signingKeys = signingFiles,
                spendingPassword = input.spendingPassword,
            ) { submitted ->
                val updatedPledge = changes
                    .get("pledge")
                    ?.takeUnless { it.isNull }
                    ?.asString()
                    ?.toBigInteger() ?: pool.poolPledge
                val updatedCost = changes
                    .get("cost")
                    ?.takeUnless { it.isNull }
                    ?.asString()
                    ?.toBigInteger() ?: pool.poolCost
                val updatedMargin = changes.get("margin")?.takeUnless { it.isNull }?.let {
                    if (it.isNumber) it.decimalValue().toPlainString() else it.asString()
                } ?: pool.poolMargin
                nodes.save(
                    pool.copy(
                        poolPledge = updatedPledge,
                        poolCost = updatedCost,
                        poolMargin = updatedMargin,
                        ownerStakingAccountId = cert.ownerAccountIds.firstOrNull() ?: pool.ownerStakingAccountId,
                        rewardsStakingAccountId = cert.rewardAccountId,
                        metadataUrl = publication?.url ?: pool.metadataUrl,
                        extendedMetadataUrl = publication?.extendedUrl ?: pool.extendedMetadataUrl,
                        itnPrivateKeyId = publication?.itnPrivateKeyId ?: pool.itnPrivateKeyId,
                        itnPublicKeyId = publication?.itnPublicKeyId ?: pool.itnPublicKeyId,
                    )
                )
                if (changes.has("relays")) {
                    val poolNodeId = requireNotNull(pool.id)
                    relayRepository.deleteAll(relayRepository.findByNodeId(poolNodeId))
                    val newRelays = parseRelays(poolNodeId, changes.path("relays"))
                    if (newRelays.isNotEmpty()) {
                        relayRepository.saveAll(newRelays)
                    }
                }
                messages.convertAndSend("/topic/messages", SocketResponse.Success("nodes", nodeController.activeNodesWithRelays()))
                Result(
                    input.requestId,
                    submitted.txId,
                    eras.networkKey(t.observer),
                    t.era,
                    input.nodeId,
                    submitted.fee.toString(),
                    (cert.deposit + stakeDeposit).toString(),
                    "0",
                    "submitted",
                    input.action,
                    input.keyId,
                    publication
                )
            }
        } finally {
            cli.cleanup(t, listOf(body, protocolPath) + cert.cleanupPaths + extraPaths)
        }
    }

    @MessageMapping("/leios/registration/submit")
    @SendTo("/topic/messages")
    fun submitMessage(input: SubmitRequest): SocketResponse<Result> =
        try {
            SocketResponse.Success("leios_registration_submitted", execute(input))
        } catch (e: Exception) {
            if (e !is InvalidSpendingPasswordException) {
                log.warn(e) {
                    "Pool registration submission failed for node=${input.nodeId} action=${input.action} keyId=${input.keyId} requestId=${input.requestId}"
                }
            }
            SocketResponse.errorOrInvalidPassword("leios_registration_submitted", e, input.requestId) {
                SocketResponse.PublicFailure(
                    e.javaClass.simpleName,
                    "Pool registration submission failed; inspect protected server diagnostics.",
                    "leios_registration_submitted",
                    "retry",
                    input.requestId
                )
            }
        }
}
