package com.swiftmako.jormanager.controllers

import com.fasterxml.jackson.annotation.JsonProperty
import com.swiftmako.jormanager.controllers.utils.InvalidSpendingPasswordException
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.NodeVoteSelection
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.ProtocolParametersRepository
import com.swiftmako.jormanager.repositories.WalletRepository
import com.swiftmako.jormanager.services.WalletTransactionBuilder
import com.swiftmako.jormanager.utils.Bech32
import java.util.UUID
import org.springframework.data.repository.findByIdOrNull
import org.springframework.messaging.handler.annotation.MessageMapping
import org.springframework.messaging.handler.annotation.SendTo
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper

@Controller
class GovernanceController(
    private val nodes: NodeRepository,
    hosts: HostRepository,
    private val files: FileRepository,
    wallets: WalletRepository,
    private val walletUtils: WalletUtils,
    private val eras: CardanoRepository,
    parameters: ProtocolParametersRepository,
    builder: WalletTransactionBuilder,
    private val ledger: LedgerDao,
    private val nodeController: NodeController,
    json: ObjectMapper,
) {
    private val cli = AdminCliTransactionSupport(json, nodes, hosts, files, wallets, eras, parameters, walletUtils, builder, ledger)

    data class VoteRequest(
        val govActionId: String,
        val votes: List<NodeVoteSelection>,
        val feesAccountId: Long,
        val rationale: String? = null
    )

    data class SubmitRequest(
        val requestId: String,
        val request: VoteRequest,
        @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val spendingPassword: String
    ) {
        override fun toString() = "SubmitRequest(requestId=$requestId, spendingPassword=********)"
    }

    data class Result(
        val requestId: String,
        val txId: String,
        val networkKey: String,
        val era: String,
        val fee: String,
        val deposit: String,
        val refund: String,
        val state: String
    )

    private fun poolNodes(
        target: AdminCliTransactionSupport.Target,
        request: VoteRequest
    ): List<Node> {
        require(
            request.votes.isNotEmpty() && request.votes
                .map { it.nodeId }
                .distinct()
                .size == request.votes.size
        ) { "Select distinct pools" }
        return request.votes.map { vote ->
            require(vote.vote in setOf("YES", "NO", "ABSTAIN")) { "Invalid vote" }
            val node = nodes.findByIdOrNull(vote.nodeId) ?: error("Pool not found")
            require(!node.isDeleted && node.type != "relay" && eras.networkKey(node) == eras.networkKey(target.observer)) {
                "Pool is not on the target network"
            }
            requireNotNull(files.findByIdOrNull(node.coreVKeyId)) { "Pool verification key unavailable" }
            requireNotNull(files.findByIdOrNull(node.coreSKeyId)) { "Pool signing key unavailable" }
            node
        }
    }

    @MessageMapping("/governancesubmit")
    @SendTo("/topic/messages")
    fun receiveSubmit(input: SubmitRequest): SocketResponse<Result> =
        try {
            SocketResponse.Success("governancesubmit", execute(input))
        } catch (e: Exception) {
            SocketResponse.findInvalidSpendingPassword(e)?.let {
                return SocketResponse.Error("governancesubmit", SocketResponse.invalidSpendingPasswordFailure("governancesubmit", input.requestId))
            }
            SocketResponse.Error(
                "governancesubmit",
                SocketResponse.PublicFailure(
                    "OPERATION_UNAVAILABLE",
                    "The governance action could not be completed; the outcome may be unknown if submission was interrupted.",
                    "governancesubmit",
                    "retry",
                    input.requestId
                )
            )
        }

    fun execute(input: SubmitRequest): Result {
        UUID.fromString(input.requestId)
        if (!walletUtils.isValidSpendingPassword(input.spendingPassword)) {
            throw InvalidSpendingPasswordException()
        }
        val defaultNode = nodes.findDefault() ?: error("Default node not found")
        val network = eras.networkKey(defaultNode)
        return ledger.withSubmissionLock(network) {
            val request = input.request
            val target = cli.resolveTarget(requireObserverNotDeleted = true, strictGenesis = false)
            require(eras.networkKey(target.observer) == network) { "Default node network changed" }
            val decoded = Bech32.decode(request.govActionId)
            require(decoded.prefix == "gov_action" && decoded.bytes.size == 33) { "Invalid governance action ID" }
            val actionId = decoded.bytes.copyOfRange(0, 32).toHexString()
            val actionIndex = (decoded.bytes[32].toInt() and 255).toString()
            val pools = poolNodes(target, request)
            val payer = cli.resolveFeePayer(request.feesAccountId, requirePayerNotDeleted = true)
            val params = cli.queryProtocolParameters(target)
            val utxos = cli.queryFeePayerUtxos(target, payer, emptyMessage = "No available fee payer inputs")
            val anchor = nodeController.uploadGovernanceRationale(request.rationale)
            val base = "/tmp/jormanager-gov-${UUID.randomUUID()}"
            val paths = mutableListOf<String>()

            fun path(suffix: String): String = "$base-$suffix".also { paths.add(it) }
            val body = path("body")
            val paramsPath = path("params")
            try {
                val votes = pools.mapIndexed { index, pool ->
                    val vkey = path("$index.vkey")
                    val vote = path("$index.vote")
                    target.connection.commandWriteFile(vkey, requireNotNull(files.findByIdOrNull(pool.coreVKeyId)).content)
                    val args = mutableListOf(target.host.cardanoCliPath, target.era, "governance", "vote", "create", "--${request.votes[index].vote.lowercase()}", "--governance-action-tx-id", actionId, "--governance-action-index", actionIndex, "--cold-verification-key-file", vkey)
                    anchor?.let { args.addAll(listOf("--anchor-url", it.first, "--anchor-data-hash", it.second)) }
                    args.addAll(listOf("--out-file", vote))
                    cli.cmd(target, args)
                    vote
                }
                val ttl = cli.queryTipExpiry(target, validateTipMetadata = false)
                val built = cli.buildAdminTransaction(
                    target = target,
                    payer = payer,
                    utxos = utxos,
                    protocolParameters = params,
                    protocolPath = paramsPath,
                    bodyPath = body,
                    validUntil = ttl,
                    witnessCount = pools.size + 1,
                    extraPayloadBytes = pools.size * (if (anchor == null) 120 else 240),
                    extraArgs = votes.flatMap { listOf("--vote-file", it) },
                )
                val keys = listOf(requireNotNull(payer.paymentSkey)) + pools.map { requireNotNull(files.findByIdOrNull(it.coreSKeyId)) }
                cli.signAndSubmit(
                    target = target,
                    built = built,
                    protocolParameters = params,
                    bodyPath = body,
                    signedPath = "$base-signed",
                    keyPathPrefix = "$base-",
                    signingKeys = keys,
                    spendingPassword = input.spendingPassword,
                ) { submitted ->
                    Result(input.requestId, submitted.txId, eras.networkKey(target.observer), target.era, submitted.fee.toString(), "0", "0", "submitted")
                }
            } finally {
                cli.cleanup(target, paths)
            }
        }
    }
}
