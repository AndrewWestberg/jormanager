package com.swiftmako.jormanager.controllers

import com.swiftmako.jormanager.controllers.utils.InvalidSpendingPasswordException
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.ProtocolParametersRepository
import com.swiftmako.jormanager.repositories.WalletRepository
import com.swiftmako.jormanager.services.WalletTransactionBuilder
import java.util.UUID
import org.springframework.data.repository.findByIdOrNull
import org.springframework.messaging.handler.annotation.MessageMapping
import org.springframework.messaging.handler.annotation.SendTo
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper

@Controller
class PoolRetirementController(
    private val json: ObjectMapper,
    private val nodes: NodeRepository,
    hosts: HostRepository,
    private val files: FileRepository,
    wallets: WalletRepository,
    private val eras: CardanoRepository,
    private val walletUtils: WalletUtils,
    builder: WalletTransactionBuilder,
    parameters: ProtocolParametersRepository,
    private val ledger: LedgerDao,
) {
    private val cli = AdminCliTransactionSupport(json, nodes, hosts, files, wallets, eras, parameters, walletUtils, builder, ledger)

    data class SubmitRequest(
        val requestId: String,
        val nodeId: Long,
        val feePayerAccountId: Long,
        val retireEpoch: String,
        val spendingPassword: String
    ) {
        override fun toString() = "SubmitRequest(requestId=$requestId, nodeId=$nodeId, spendingPassword='********')"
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
        val state: String
    )

    fun execute(input: SubmitRequest): Result {
        if (!walletUtils.isValidSpendingPassword(input.spendingPassword)) {
            throw InvalidSpendingPasswordException()
        }
        UUID.fromString(input.requestId)
        require(input.retireEpoch.matches(Regex("0|[1-9][0-9]*"))) { "Invalid retirement epoch" }
        val epoch = input.retireEpoch.toLong()
        val observer = requireNotNull(nodes.findDefault()) { "Observer not found" }
        val initialPool = requireNotNull(nodes.findByIdOrNull(input.nodeId)) { "Pool not found" }
        require(!initialPool.isDeleted && !initialPool.poolId.isNullOrBlank()) { "Target is not a managed pool" }
        val network = eras.networkKey(observer)
        require(eras.networkKey(initialPool) == network) { "Pool and observer are on different networks" }
        return ledger.withSubmissionLock(network) {
            val t = cli.resolveTarget(poolId = input.nodeId, requireObserverNotDeleted = false, strictGenesis = true)
            require(eras.networkKey(t.observer) == network) { "Observer network changed" }
            val pool = t.requiredPool
            val payer = cli.resolveFeePayer(input.feePayerAccountId, requirePayerNotDeleted = true)
            val params = cli.queryProtocolParameters(t)
            val tip = json.readTree(cli.query(t, "tip"))
            val current = cli.parseTipEpoch(tip)
            val maximum = json
                .readTree(params)
                .path("poolRetireMaxEpoch")
                .takeIf { it.isIntegralNumber && it.canConvertToLong() }
                ?.asLong()
                ?: throw IllegalStateException("Retirement limit unavailable")
            require(epoch > current && epoch - current <= maximum) { "Retirement epoch outside current permitted interval" }
            val validUntil = cli.parseValidatedTipExpiry(t, tip)
            cli.queryRegisteredPoolState(t, missingDepositMessage = "Pool registration or deposit unavailable")
            val utxos = cli.queryFeePayerUtxos(t, payer)
            val prefix = "/tmp/jormanager-pool-${UUID.randomUUID()}"
            val key = "$prefix.vkey"
            val cert = "$prefix.cert"
            val body = "$prefix.body"
            val protocolPath = "$prefix.protocol.json"
            try {
                t.connection.commandWriteFile(key, requireNotNull(files.findByIdOrNull(pool.coreVKeyId)).content)
                cli.cmd(
                    t,
                    listOf(
                        t.host.cardanoCliPath,
                        t.era,
                        "stake-pool",
                        "deregistration-certificate",
                        "--cold-verification-key-file",
                        key,
                        "--epoch",
                        input.retireEpoch,
                        "--out-file",
                        cert,
                    ),
                )
                val built = cli.buildAdminTransaction(
                    target = t,
                    payer = payer,
                    utxos = utxos,
                    protocolParameters = params,
                    protocolPath = protocolPath,
                    bodyPath = body,
                    validUntil = validUntil,
                    witnessCount = 2,
                    extraPayloadBytes = 128,
                    extraArgs = listOf("--certificate-file", cert),
                )
                val keys = listOf(requireNotNull(payer.paymentSkey), requireNotNull(files.findByIdOrNull(pool.coreSKeyId)))
                cli.signAndSubmit(
                    target = t,
                    built = built,
                    protocolParameters = params,
                    bodyPath = body,
                    signedPath = "$prefix.signed",
                    keyPathPrefix = "$prefix.",
                    signingKeys = keys,
                    spendingPassword = input.spendingPassword,
                ) { submitted ->
                    Result(input.requestId, submitted.txId, eras.networkKey(t.observer), t.era, input.nodeId, submitted.fee.toString(), "0", "0", "submitted")
                }
            } finally {
                cli.cleanup(t, listOf(key, cert, body, protocolPath))
            }
        }
    }

    @MessageMapping("/pool/retirement/submit")
    @SendTo("/topic/messages")
    fun submitMessage(input: SubmitRequest): SocketResponse<Result> =
        try {
            SocketResponse.Success("pool_retirement_submit", execute(input))
        } catch (e: Exception) {
            SocketResponse.findInvalidSpendingPassword(e)?.let {
                return SocketResponse.Error("pool_retirement_submit", SocketResponse.invalidSpendingPasswordFailure("pool_retirement_submit", input.requestId))
            }
            SocketResponse.Error(
                "pool_retirement_submit",
                SocketResponse.PublicFailure(
                    e.javaClass.simpleName,
                    "Retirement submission failed; the outcome may be unknown if submission was interrupted.",
                    "pool_retirement_submit",
                    "retry",
                    input.requestId
                )
            )
        }
}
