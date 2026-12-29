package com.swiftmako.jormanager.repositories

import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.DecodedOutput
import com.swiftmako.jormanager.model.NativeAsset
import com.swiftmako.jormanager.model.Utxo
import com.swiftmako.jormanager.services.SubmittedTransactionDecoder
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

/** Only acknowledged submissions affect the live wallet; nothing is restored from disk. */
@Component
class LedgerDao internal constructor(
    private val cardano: CardanoRepository,
    private val json: ObjectMapper,
    private val jdbc: JdbcTemplate,
    private val refresh: MutableStateFlow<Long?>,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager? = null,
) {
    private val transaction = transactionManager?.let(::TransactionTemplate)

    @Autowired
    constructor(
        cardano: CardanoRepository,
        json: ObjectMapper,
        jdbc: JdbcTemplate,
        @Qualifier("refreshWalletChannel") refresh: MutableStateFlow<Long?>,
        transactionManager: PlatformTransactionManager,
    ) : this(cardano, json, jdbc, refresh, Clock.systemUTC(), transactionManager)

    internal constructor(
        cardano: CardanoRepository,
        json: ObjectMapper,
        jdbc: JdbcTemplate,
        refresh: MutableStateFlow<Long?>,
    ) : this(cardano, json, jdbc, refresh, Clock.systemUTC(), null)

    private companion object {
        const val PENDING_TTL_SECONDS = 86_400L
        const val MAX_SUBMITTED_ENTRIES = 100
    }

    private data class Submitted(
        val network: String,
        val host: Host,
        val node: Node,
        val era: String,
        val envelope: String,
        val transaction: SubmittedTransactionDecoder.Submitted,
        val at: Instant,
        var includedAt: BigInteger? = null,
    )

    private val submissionLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val stateLock = ReentrantReadWriteLock()
    private val submitted = LinkedHashMap<Pair<String, String>, Submitted>()
    private val log = LoggerFactory.getLogger(LedgerDao::class.java)

    private fun submissionLock(network: String): ReentrantLock {
        require(network.isNotBlank()) { "Network key is required" }
        return submissionLocks.computeIfAbsent(network) { ReentrantLock(true) }
    }

    fun <T> withSubmissionLock(
        network: String,
        action: () -> T
    ): T = submissionLock(network).withLock(action)

    fun recordSubmitted(
        host: Host,
        node: Node,
        era: String,
        txId: String,
        signedEnvelope: String
    ) {
        val transaction = SubmittedTransactionDecoder.decodeSubmitted(json.readTree(signedEnvelope).path("cborHex").asString(), era)
        require(transaction.id == txId.lowercase()) { "Submitted transaction ID does not match signed bytes" }
        val network = cardano.networkKey(node)
        val now = clock.instant()
        val entry = Submitted(network, host, node, era, signedEnvelope, transaction, now)
        submissionLock(network).withLock {
            stateLock.writeLock().withLock {
                submitted[network to transaction.id] = entry
                prune(now)
            }
        }
        try {
            val writeHistory: () -> Unit = {
                jdbc.update("INSERT INTO transactions (id,txid,at) VALUES (nextval('hibernate_sequence'),?,?)", transaction.id, clock.instant().toString())
            }
            if (this.transaction != null) {
                this.transaction.executeWithoutResult { writeHistory() }
            } else {
                writeHistory()
            }
        } catch (e: Exception) {
            // Submission already succeeded; a history-write failure must not invite another payment.
            log.error("Transaction {} submitted but its history record could not be saved", transaction.id, e)
        }
        refresh.update { (it ?: 0L) + 1 }
    }

    private fun prune(now: Instant = clock.instant()) {
        val cutoff = now.minusSeconds(PENDING_TTL_SECONDS)
        submitted.entries.removeIf { it.value.at.isBefore(cutoff) }
        while (submitted.size > MAX_SUBMITTED_ENTRIES) submitted.remove(submitted.keys.first())
    }

    fun liveUtxos(
        network: String,
        address: String,
        confirmed: List<Utxo>
    ): List<Utxo> {
        val pending =
            stateLock.readLock().withLock {
                val cutoff = clock.instant().minusSeconds(PENDING_TTL_SECONDS)
                submitted.values.filter { it.network == network && it.includedAt == null && !it.at.isBefore(cutoff) }
            }
        val spent = pending.flatMap { it.transaction.normalInputs }.toHashSet()
        val outputs = LinkedHashMap<Pair<String, Int>, Utxo>()
        confirmed.forEach { outputs[it.hash to Math.toIntExact(it.ix)] = it }
        pending.forEach { entry ->
            entry.transaction.outputs.forEach { (reference, output) ->
                if (LedgerRepository.addressText(output.address) == address) {
                    outputs[reference] = Utxo(
                        reference.first,
                        reference.second.toLong(),
                        output.coin,
                        output.assets.map { NativeAsset(it.name.toHexString(), it.policy.toHexString(), it.quantity) }
                    )
                }
            }
        }
        return outputs.filterKeys { it !in spent }.values.toList()
    }

    fun pendingOutput(
        network: String,
        hash: String,
        index: Int
    ): DecodedOutput? =
        stateLock.readLock().withLock {
            val cutoff = clock.instant().minusSeconds(PENDING_TTL_SECONDS)
            submitted.values.firstNotNullOfOrNull {
                if (it.network == network && it.includedAt == null && !it.at.isBefore(cutoff)) {
                    it.transaction.outputs[hash to index]
                } else {
                    null
                }
            }
        }

    fun confirmed(
        network: String,
        slot: BigInteger,
        transactionIds: Collection<String>
    ) {
        if (transactionIds.isEmpty()) return
        val normalized = transactionIds.map { it.lowercase() }
        val hasMatch =
            stateLock.readLock().withLock {
                submitted.isNotEmpty() && normalized.any { (network to it) in submitted }
            }
        if (!hasMatch) return
        stateLock.writeLock().withLock {
            normalized.forEach { submitted[network to it]?.includedAt = slot }
        }
    }

    fun rollback(
        network: String,
        slot: BigInteger?
    ) {
        val replayed =
            submissionLock(network).withLock {
                val entries =
                    stateLock.writeLock().withLock {
                        prune()
                        val rolledBack =
                            submitted.values.filter {
                                it.network == network && it.includedAt?.let { at -> slot == null || at > slot } == true
                            }
                        if (rolledBack.isEmpty()) {
                            emptyList()
                        } else {
                            rolledBack.forEach { it.includedAt = null }
                            // Retain baseline rollback replay, in submission order, for acknowledged transactions only.
                            submitted.values.filter { it.network == network && it.includedAt == null }.toList()
                        }
                    }
                if (entries.isEmpty()) return@withLock false
                entries.forEach { entry ->
                    val shouldReplay =
                        stateLock.readLock().withLock {
                            val cutoff = clock.instant().minusSeconds(PENDING_TTL_SECONDS)
                            val current = submitted[network to entry.transaction.id]
                            current != null && current.includedAt == null && !current.at.isBefore(cutoff)
                        }
                    if (!shouldReplay) return@forEach
                    val path = "/tmp/jormanager-rollback-${UUID.randomUUID()}.txsigned"
                    val connection = HostConnection(entry.host, entry.node)
                    try {
                        if (cardano.networkKey(entry.node) != network) return@forEach
                        connection.commandWriteFile(path, entry.envelope)
                        connection.commandArgs(
                            listOf(entry.host.cardanoCliPath, entry.era, "transaction", "submit", "--tx-file", path) +
                                cardano.networkArguments(entry.node) +
                                listOf("--socket-path", "${entry.host.nodeHomePath}/${entry.node.name}/db/socket")
                        )
                    } catch (e: Exception) {
                        log.warn("Unable to resubmit acknowledged transaction {} after rollback", entry.transaction.id, e)
                    } finally {
                        try {
                            connection.commandArgs(listOf("rm", "-f", path))
                        } catch (e: Exception) {
                            log.warn("Unable to remove rollback transaction file {}", path, e)
                        }
                    }
                }
                true
            }
        if (replayed) {
            refresh.update { (it ?: 0L) + 1 }
        }
    }
}
