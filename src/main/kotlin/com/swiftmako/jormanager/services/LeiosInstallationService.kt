package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.controllers.LeiosController
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.InvalidSpendingPasswordException
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.KeyInstallation
import com.swiftmako.jormanager.entities.LeiosVotingKey
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.LeiosInstallRequest
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.requireUntaggedBytes
import io.github.oshai.kotlinlogging.KotlinLogging
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.data.repository.findByIdOrNull
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ArrayNode

@Service
class LeiosInstallationService(
    private val nodes: NodeRepository,
    private val hosts: HostRepository,
    private val keys: LeiosKeyRepository,
    private val files: FileRepository,
    private val installations: KeyInstallationRepository,
    private val walletUtils: WalletUtils,
    private val eras: CardanoRepository,
    private val jdbc: JdbcTemplate,
    private val json: ObjectMapper,
    transactionManager: PlatformTransactionManager,
    @param:Qualifier("leiosPendingRestartNodeIds")
    private val leiosPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
) {
    private val log = KotlinLogging.logger("LeiosInstallationService")
    private val transaction = TransactionTemplate(transactionManager)

    data class Result(
        val requestId: String,
        val target: LeiosController.Target,
        val keyId: Long,
        val state: String,
        val installedFingerprint: String?,
        val loadedFingerprint: String?
    )

    class InstallationFailure(
        message: String,
        val disposition: String
    ) : IllegalStateException(message)

    private data class Journal(
        val id: String,
        val nodeId: Long,
        val hostId: Long,
        val keyId: Long,
        val installedFingerprint: String?,
        val intent: String,
        val state: String
    )

    private data class Context(
        val host: Host,
        val node: Node,
        val producer: Node,
        val key: LeiosVotingKey,
        val target: LeiosController.Target,
        val connection: HostConnection,
        val startup: String,
        val credential: String,
        val existingCredential: String?,
        val systemd: Boolean,
        val bulk: Boolean,
        val fingerprint: String
    )

    private val safe = Regex("[A-Za-z0-9_./-]+")
    private val shelleyBlsKeyOption = Regex("--shelley-bls-key\\s+([^\\s\\\\]+)")

    private fun parseBlsEnvelopes(node: JsonNode): List<JsonNode> {
        val values = when {
            node.isObject -> listOf(node)
            node.isArray && !node.isEmpty -> node.toList()
            else -> throw IllegalArgumentException("Invalid existing BLS signing key")
        }
        require(values.all(PoolDeploymentService::isValidBlsSigningEnvelope)) { "Invalid existing BLS signing key" }
        return values
    }

    private fun mergeBlsEnvelopes(
        existing: List<JsonNode>,
        added: JsonNode
    ): List<JsonNode> {
        val merged = mutableListOf<JsonNode>()
        for (candidate in existing + listOf(added)) {
            val hex = candidate.path("cborHex").asString()
            if (merged.none { it.path("cborHex").asString().equals(hex, ignoreCase = true) }) {
                merged.add(candidate)
            }
        }
        return merged
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private fun checkedPath(path: String): String = path.also { require(safe.matches(it) && !it.startsWith("-") && !it.split('/').contains("..")) }

    fun detectBulkCredentials(
        host: Host,
        node: Node,
        producer: Node,
    ): Boolean? {
        if (node.type == "pool") return true
        val producerId = producer.id
        if (producerId != null && nodes.findByParentId(producerId).any { !it.isDeleted }) {
            return true
        }
        return runCatching {
            val connection = HostConnection(host, producer)
            val folder = checkedPath("${host.nodeHomePath}/${producer.name}")
            val startup = checkedPath(if (connection.hasSystemd) "/etc/systemd/system/${producer.name}-node.service" else "$folder/startNode.sh")
            connection.command(listOf("cat", startup)).contains("--bulk-credentials-file")
        }.getOrNull()
    }

    private fun hashFile(
        connection: HostConnection,
        path: String
    ): String {
        if (!connection.commandFileExists(path)) return "absent"
        val hash = connection
            .command(listOf("sha256sum", path))
            .trim()
            .substringBefore(' ')
            .lowercase()
        require(hash.matches(Regex("[0-9a-f]{64}")))
        return hash
    }

    private fun context(
        target: LeiosController.Target,
        keyId: Long
    ): Context {
        val node = requireNotNull(nodes.findByIdOrNull(target.nodeId)) { "Node ${target.nodeId} not found" }
        val host = requireNotNull(hosts.findByIdOrNull(target.hostId)) { "Host ${target.hostId} not found" }
        require(!node.isDeleted && node.hostId == host.id && node.type in setOf("core", "pool")) {
            "Node ${node.id} is not an active core/pool on host ${host.id}"
        }
        val producer =
            if (node.type == "pool") {
                requireNotNull(node.parentId?.let(nodes::findByIdOrNull)) { "Parent core node ${node.parentId} not found" }
            } else {
                node
            }
        require(producer.type == "core" && !producer.isDeleted && producer.hostId == host.id) {
            "Producer node ${producer.id} is not an active core node on host ${host.id}"
        }
        val network = eras.networkKey(node)
        require(eras.networkKey(producer) == network) { "Producer network differs from target node network" }
        val pool = requireNotNull(node.poolId) { "Node ${node.id} has no poolId" }
        require(target.poolId == null || target.poolId == pool) { "Target poolId does not match node poolId" }
        require(target.networkKey == null || target.networkKey == network) { "Target networkKey does not match node networkKey" }
        val key = requireNotNull(keys.findByIdOrNull(keyId)) { "Leios voting key $keyId not found" }
        require(key.networkKey == network && key.poolId == pool && key.signingFileId != null) {
            "Leios voting key $keyId does not match pool/network or lacks signing key material"
        }
        val era =
            LeiosObserverResolver
                .resolve(
                    primaryObserver = producer,
                    primaryHost = host,
                    network = network,
                    nodes = nodes,
                    hosts = hosts,
                    eras = eras,
                    reestablishPreferDefault = true,
                ).evidence
        require(era != null && era.freshness == "current" && era.era == "dijkstra" && era.networkKey == network) {
            "Current Dijkstra era evidence unavailable for node ${producer.id} (observed=${era?.era}/${era?.freshness})"
        }
        checkedPath(host.cardanoCliPath)
        val connection = HostConnection(host, producer)
        val folder = checkedPath("${host.nodeHomePath}/${producer.name}")
        val systemd = connection.hasSystemd
        val startup = checkedPath(if (systemd) "/etc/systemd/system/${producer.name}-node.service" else "$folder/startNode.sh")
        val text = connection.command(listOf("cat", startup))
        if (systemd) {
            val user = Regex("(?m)^User=([^\\r\\n]+)$").find(text)?.groupValues?.get(1)
            require(user != null && user == connection.command(listOf("id", "-un")).trim()) {
                "Producer service user differs from the credential owner"
            }
        }
        val bulk = text.contains("--bulk-credentials-file")
        require(bulk || text.contains("--shelley-operational-certificate")) { "Unsupported producer startup configuration" }
        require(node.type != "pool" || bulk) { "Pool child requires bulk credentials" }
        val existingCredential = if (!bulk && text.contains("--shelley-bls-key")) {
            val matches = shelleyBlsKeyOption.findAll(text).toList()
            require(matches.size == 1) { "Unsupported producer startup configuration" }
            checkedPath(matches.single().groupValues[1])
        } else {
            null
        }
        val credential = checkedPath(if (bulk) "$folder/credentials.json" else "$folder/leios-${key.id}.skey")
        val paths = (listOf(startup, "$folder/env", "$folder/config.json", credential) + listOfNotNull(existingCredential)).distinct().map(::checkedPath)
        val fingerprint = digest(paths.joinToString("\n") { "$it:${hashFile(connection, it)}" }.toByteArray())
        return Context(
            host,
            node,
            producer,
            key,
            LeiosController.Target(target.hostId, target.nodeId, pool, network),
            connection,
            startup,
            credential,
            existingCredential,
            systemd,
            bulk,
            fingerprint
        )
    }

    private fun journal(requestId: String): Journal? =
        jdbc
            .query(
                "SELECT id,node_id,host_id,key_id,installed_fingerprint,disruption,state FROM leios_install_previews WHERE request_id=?",
                { rs, _ -> Journal(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getString(5), rs.getString(6), rs.getString(7)) },
                requestId,
            ).singleOrNull()

    private fun recorded(
        request: LeiosInstallRequest,
        row: Journal
    ): Result {
        require(
            row.nodeId == request.target.nodeId && row.hostId == request.target.hostId && row.keyId == request.keyId &&
                row.intent.startsWith("direct:")
        ) { "Installation request ID belongs to another action" }
        val intent = json.readTree(row.intent.removePrefix("direct:"))

        fun value(index: Int): String? = if (intent[index].isNull) null else intent[index].asString()
        require(value(0) == request.target.poolId && value(1) == request.target.networkKey) {
            "Installation request ID belongs to another target"
        }
        val node = requireNotNull(nodes.findByIdOrNull(row.nodeId))
        val host = requireNotNull(hosts.findByIdOrNull(row.hostId))
        val key = requireNotNull(keys.findByIdOrNull(row.keyId))
        require(
            !node.isDeleted && node.hostId == host.id && node.poolId == value(2) &&
                key.poolId == value(2) && key.networkKey == value(3) && eras.networkKey(node) == value(3)
        ) {
            "Installation target has changed"
        }
        if (row.state != "installed") {
            throw InstallationFailure("Installation outcome is uncertain; inspect the producer configuration before retrying", "wait")
        }
        return Result(
            request.requestId,
            LeiosController.Target(row.hostId, row.nodeId, value(2), value(3)),
            row.keyId,
            "installed",
            row.installedFingerprint,
            null
        )
    }

    fun install(request: LeiosInstallRequest): Result {
        require(request.requestId.isNotBlank()) { "Authorization required" }
        if (!walletUtils.isValidSpendingPassword(request.spendingPassword)) {
            throw InvalidSpendingPasswordException("Authorization required")
        }
        journal(request.requestId)?.let { return recorded(request, it) }
        val c = context(request.target, request.keyId)
        val secret = walletUtils.getSKeyContent(requireNotNull(files.findByIdOrNull(requireNotNull(c.key.signingFileId))), request.spendingPassword)
        val envelope = json.readTree(secret)
        require(PoolDeploymentService.isValidBlsSigningEnvelope(envelope)) { "Invalid signing key" }
        val id = UUID.randomUUID().toString()
        val intent = "direct:" + json.writeValueAsString(listOf(request.target.poolId, request.target.networkKey, c.target.poolId, c.target.networkKey))
        // HikariCP runs with isAutoCommit=false, so each journal transition must commit explicitly.
        val claimed =
            requireNotNull(
                transaction.execute {
                    val inserted =
                        jdbc.update(
                            "INSERT INTO leios_install_previews(id,request_id,node_id,host_id,key_id,configuration_fingerprint,installed_fingerprint,disruption,created_at,state) VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT (request_id) DO NOTHING",
                            id,
                            request.requestId,
                            c.node.id,
                            c.host.id,
                            c.key.id,
                            c.fingerprint,
                            digest(c.key.publicKey),
                            intent,
                            java.sql.Timestamp.from(Instant.now()),
                            "prepared",
                        )
                    if (inserted == 0) {
                        false
                    } else {
                        require(jdbc.update("UPDATE leios_install_previews SET state='installing' WHERE id=? AND state='prepared'", id) == 1)
                        true
                    }
                },
            )
        if (!claimed) return recorded(request, requireNotNull(journal(request.requestId)))
        var writesStarted = false
        try {
            require(context(request.target, request.keyId).fingerprint == c.fingerprint) { "Installation target configuration changed" }
            val verifyKey = "/tmp/jormanager-leios-verify-${UUID.randomUUID()}"
            val verifyPublic = "$verifyKey.vkey"
            try {
                c.connection.commandWriteSecret(verifyKey, secret)
                c.connection.command(listOf(c.host.cardanoCliPath, "dijkstra", "key", "verification-key", "--signing-key-file", verifyKey, "--verification-key-file", verifyPublic))
                val hex = json.readTree(c.connection.command(listOf("cat", verifyPublic))).path("cborHex").asString()
                require(hex.matches(Regex("[0-9a-fA-F]+")) && hex.length % 2 == 0)
                require(JormanagerCbor.decodeLedger(hex.hexToByteArray()).requireUntaggedBytes().contentEquals(c.key.publicKey)) { "Signing key does not match the selected public key" }
            } finally {
                c.connection.command(listOf("rm", "-f", verifyKey, verifyPublic))
            }
            val connection = c.connection
            val content = if (c.bulk) {
                val oldContent = connection.command(listOf("cat", c.credential))
                val existing = json.readTree(oldContent)
                require(existing is ArrayNode)
                existing.forEach { item ->
                    require(item.isArray && item.size() in 3..4 && item[1].path("cborHex").asString().isNotBlank())
                    if (item.size() == 4 && !item[3].isNull) {
                        val values = if (item[3].isArray) item[3].toList() else listOf(item[3])
                        require(values.all(PoolDeploymentService::isValidBlsSigningEnvelope))
                    }
                }
                val vrfSecret = walletUtils.getSKeyContent(requireNotNull(files.findByIdOrNull(c.node.vrfSKeyId)), request.spendingPassword)
                val vrfHex = json.readTree(vrfSecret).path("cborHex").asString()
                require(vrfHex.isNotBlank())
                val matches = existing.filter {
                    it.isArray && it.size() in 3..4 && it[1].path("cborHex").asString().equals(vrfHex, ignoreCase = true)
                }
                require(matches.size == 1) { "Cannot identify the target pool in bulk credentials" }
                val entry = matches.single() as ArrayNode
                val existingBls = when {
                    entry.size() == 3 || entry[3].isNull -> emptyList()
                    entry[3].isArray -> entry[3].toList()
                    else -> listOf(entry[3])
                }
                val merged = mergeBlsEnvelopes(existingBls, envelope)
                val updatedBls: JsonNode =
                    if (merged.size == 1) {
                        merged.single()
                    } else {
                        json.createArrayNode().apply { merged.forEach(::add) }
                    }
                if (entry.size() == 3) entry.add(updatedBls) else entry.set(3, updatedBls)
                val oldStage = "/tmp/jormanager-leios-backup-${UUID.randomUUID()}"
                try {
                    connection.commandWriteSecret(oldStage, oldContent)
                    writesStarted = true
                    connection.command(listOf("cp", oldStage, "${c.credential}.jormanager-backup-$id"))
                } finally {
                    connection.command(listOf("rm", "-f", oldStage))
                }
                json.writeValueAsString(existing)
            } else {
                val existingEnvelopes = if (c.existingCredential != null && connection.commandFileExists(c.existingCredential)) {
                    parseBlsEnvelopes(json.readTree(connection.command(listOf("cat", c.existingCredential))))
                } else {
                    emptyList()
                }
                val merged = mergeBlsEnvelopes(existingEnvelopes, envelope)
                when {
                    existingEnvelopes.isEmpty() -> secret
                    merged.size == 1 -> json.writeValueAsString(merged.single())
                    else -> json.writeValueAsString(json.createArrayNode().apply { merged.forEach(::add) })
                }
            }
            val staged = "/tmp/jormanager-leios-install-${UUID.randomUUID()}"
            val adjacent = "${c.credential}.jormanager-stage-${UUID.randomUUID()}"
            try {
                if (!c.bulk && connection.commandFileExists(c.credential)) {
                    val backupCredential = "${c.credential}.jormanager-backup-$id"
                    writesStarted = true
                    connection.command(listOf("cp", c.credential, backupCredential))
                    connection.command(listOf("chmod", "600", backupCredential))
                }
                connection.commandWriteSecret(staged, content)
                writesStarted = true
                connection.command(listOf("cp", staged, adjacent))
                connection.command(listOf("chmod", "600", adjacent))
                connection.command(listOf("mv", "-f", adjacent, c.credential))
            } finally {
                connection.command(listOf("rm", "-f", staged, adjacent))
            }
            if (!c.bulk) {
                val original = connection.command(listOf("cat", c.startup))
                val replacement = if (original.contains("--shelley-bls-key")) {
                    original.replace(Regex("--shelley-bls-key\\s+[^\\s\\\\]+"), "--shelley-bls-key ${c.credential}")
                } else {
                    original.replace("--shelley-operational-certificate", "--shelley-bls-key ${c.credential} \\\n  --shelley-operational-certificate")
                }
                require(replacement.contains("--shelley-bls-key ${c.credential}"))
                val temp = "/tmp/jormanager-leios-startup-${UUID.randomUUID()}"
                val backup = "${c.startup}.jormanager-backup-$id"
                val adjacentStartup = "${c.startup}.jormanager-stage-${UUID.randomUUID()}"
                try {
                    connection.commandWriteSecret(temp, replacement)
                    if (c.systemd) {
                        connection.sudoCommand(listOf("cp", c.startup, backup), request.sudoPassword)
                        connection.sudoCommand(listOf("install", "-m", "644", temp, adjacentStartup), request.sudoPassword)
                        connection.sudoCommand(listOf("mv", "-f", adjacentStartup, c.startup), request.sudoPassword)
                        connection.sudoCommand(listOf("systemctl", "daemon-reload"), request.sudoPassword)
                    } else {
                        connection.command(listOf("cp", c.startup, backup))
                        connection.command(listOf("cp", temp, adjacentStartup))
                        connection.command(listOf("chmod", "555", adjacentStartup))
                        connection.command(listOf("mv", "-f", adjacentStartup, c.startup))
                    }
                } finally {
                    connection.command(listOf("rm", "-f", temp))
                }
            }
            val actualHash = hashFile(connection, c.credential)
            require(actualHash == digest(content.toByteArray())) { "Installed credential differs from selected key material" }
            val ownerMode = connection.command(listOf("stat", "-c", "%U:%a", c.credential)).trim()
            val owner = connection.command(listOf("id", "-un")).trim()
            require(ownerMode == "$owner:600") { "Installed credential ownership or permissions are incorrect" }
            val publicFingerprint = digest(c.key.publicKey)
            transaction.executeWithoutResult {
                installations.save(
                    KeyInstallation(
                        keyId = request.keyId,
                        nodeId = request.target.nodeId,
                        hostId = request.target.hostId,
                        configurationFingerprint = c.fingerprint,
                        installedFingerprint = publicFingerprint,
                        permissionResult = ownerMode,
                        state = "installed",
                        observedAt = Instant.now(),
                    ),
                )
                jdbc.update("UPDATE leios_install_previews SET state='installed' WHERE id=?", id)
            }
            c.node.id?.let(leiosPendingRestartNodeIds::add)
            c.producer.id?.let(leiosPendingRestartNodeIds::add)
            return Result(request.requestId, c.target, request.keyId, "installed", publicFingerprint, null)
        } catch (error: Exception) {
            log.warn(error) {
                "Leios key install execution failed for node=${request.target.nodeId} host=${request.target.hostId} keyId=${request.keyId} requestId=${request.requestId} writesStarted=$writesStarted"
            }
            val safeReasons = setOf(
                "Installation target configuration changed",
                "Signing key does not match the selected public key",
                "Cannot identify the target pool in bulk credentials",
                "Installed credential differs from selected key material",
                "Installed credential ownership or permissions are incorrect"
            )
            val reason = error.message?.takeIf { it in safeReasons } ?: "Installation failed; inspect the producer configuration before retrying"
            transaction.executeWithoutResult {
                jdbc.update("UPDATE leios_install_previews SET state='failed' WHERE id=?", id)
                installations.save(
                    KeyInstallation(
                        keyId = request.keyId,
                        nodeId = request.target.nodeId,
                        hostId = request.target.hostId,
                        configurationFingerprint = c.fingerprint,
                        state = "failed",
                        observedAt = Instant.now(),
                        sanitizedError = reason,
                    ),
                )
            }
            throw InstallationFailure(reason, if (writesStarted) "wait" else "retry")
        }
    }
}
