package com.swiftmako.jormanager.services

import tools.jackson.databind.ObjectMapper
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.InvalidSpendingPasswordException
import com.swiftmako.jormanager.controllers.utils.SSHClientPool
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.LeiosVotingKey
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.DijkstraBlockDecoder
import com.swiftmako.jormanager.model.LeiosKeyRequest
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.WalletRepository
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.requireUntaggedArray
import com.swiftmako.jormanager.utils.requireUntaggedBytes
import com.swiftmako.jormanager.utils.requireUntaggedInteger
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit
import org.springframework.data.repository.findByIdOrNull
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@Service
class LeiosKeyService(
    private val walletUtils: WalletUtils,
    private val wallets: WalletRepository,
    private val files: FileRepository,
    private val keys: LeiosKeyRepository,
    private val nodes: NodeRepository,
    private val hosts: HostRepository,
    private val eras: CardanoRepository,
    private val json: ObjectMapper,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)
    private val safePath = Regex("[A-Za-z0-9_./-]+")

    // The secret is sent over stdin, never in a command line or the shared SCP temporary file.
    private fun writeSecret(
        host: Host,
        path: String,
        value: String
    ) {
        if (!host.isRemote) {
            java.nio.file.Files
                .writeString(
                    java.nio.file.Path
                        .of(path),
                    value
                )
        } else {
            val pool = SSHClientPool.getInstance(host)
            val ssh = pool.borrow()
            try {
                ssh.startSession().use { session ->
                    session.exec("umask 077; cat > $path").use { command ->
                        command.outputStream.bufferedWriter().use { it.write(value) }
                        command.join(10, TimeUnit.SECONDS)
                        check(command.exitStatus == 0) { "Unable to transfer signing key" }
                    }
                }
            } finally {
                pool.recycle(ssh)
            }
        }
    }

    private fun bytesFromEnvelope(value: String): ByteArray {
        val hex = json.readTree(value).path("cborHex").asString()
        require(hex.isNotEmpty() && hex.length % 2 == 0 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
        return JormanagerCbor.decodeLedger(hex.hexToByteArray()).requireUntaggedBytes()
    }

    fun prepare(
        request: LeiosKeyRequest,
        host: Host,
        node: Node
    ): LeiosVotingKey {
        require(request.intent == "prepare" || request.intent == "import")
        if (!walletUtils.isValidSpendingPassword(request.spendingPassword)) {
            throw InvalidSpendingPasswordException("Authorization required")
        }
        require(node.hostId == host.id && !node.isDeleted && node.type in setOf("core", "pool"))
        val poolId = requireNotNull(node.poolId)
        val network = eras.networkKey(node)
        require(request.target.poolId == null || request.target.poolId == poolId)
        require(request.target.networkKey == null || request.target.networkKey == network)
        val primaryObserver = when {
            request.observerNodeId != null -> requireNotNull(nodes.findByIdOrNull(request.observerNodeId))
            node.type == "pool" -> node.parentId?.let(nodes::findByIdOrNull) ?: nodes.findDefault() ?: node
            else -> node
        }
        val primaryObserverHost = if (primaryObserver.id != node.id) requireNotNull(hosts.findByIdOrNull(primaryObserver.hostId)) else host
        val (observer, observerHost, initialEvidence) =
            if (request.observerNodeId != null) {
                Triple(primaryObserver, primaryObserverHost, null)
            } else {
                val primaryEvidence =
                    if (!primaryObserver.isDeleted && primaryObserver.type != "pool" && eras.networkKey(primaryObserver) == network) {
                        eras.evidence(primaryObserver)
                    } else {
                        null
                    }
                val hasPrimary =
                    primaryEvidence != null &&
                        primaryEvidence.freshness == "current" &&
                        primaryEvidence.source == "host:${primaryObserverHost.id}/node:${primaryObserver.id}" &&
                        primaryEvidence.networkKey == network
                if (hasPrimary) {
                    Triple(primaryObserver, primaryObserverHost, primaryEvidence)
                } else {
                    val defaultObserver =
                        nodes
                            .findDefault()
                            ?.takeIf { !it.isDeleted && it.type != "pool" && it.id != primaryObserver.id && eras.networkKey(it) == network }
                    val defaultHost = defaultObserver?.let { hosts.findByIdOrNull(it.hostId) }
                    val defaultEvidence = defaultObserver?.let { eras.evidence(it) }
                    if (defaultObserver != null &&
                        defaultHost != null &&
                        defaultEvidence != null &&
                        defaultEvidence.freshness == "current" &&
                        defaultEvidence.source == "host:${defaultHost.id}/node:${defaultObserver.id}" &&
                        defaultEvidence.networkKey == network
                    ) {
                        Triple(defaultObserver, defaultHost, defaultEvidence)
                    } else {
                        if (!primaryObserver.isDeleted && primaryObserver.type != "pool" && eras.networkKey(primaryObserver) == network) {
                            try {
                                eras.reestablishTarget(primaryObserverHost, primaryObserver)
                            } catch (_: Exception) {
                            }
                        }
                        Triple(primaryObserver, primaryObserverHost, null)
                    }
                }
            }

        fun validateTarget(preloadedEvidence: CardanoRepository.EraEvidence? = null): CardanoRepository.EraEvidence {
            check(!observer.isDeleted && eras.networkKey(observer) == network)
            val currentNode = requireNotNull(nodes.findByIdOrNull(requireNotNull(node.id)))
            check(
                !currentNode.isDeleted && currentNode.hostId == node.hostId && currentNode.poolId == poolId &&
                    currentNode.configFileId == node.configFileId && currentNode.coreVKeyId == node.coreVKeyId &&
                    currentNode.vrfVKeyId == node.vrfVKeyId && currentNode.ownerStakingAccountId == node.ownerStakingAccountId &&
                    currentNode.rewardsStakingAccountId == node.rewardsStakingAccountId
            )
            val era = preloadedEvidence ?: eras.evidence(observer)
            check(
                era.freshness == "current" && era.era == "dijkstra" &&
                    era.source == "host:${observerHost.id}/node:${observer.id}" && era.networkKey == network
            )
            return era
        }
        val evidence = validateTarget(initialEvidence)
        require(safePath.matches(host.cardanoCliPath) && !host.cardanoCliPath.startsWith("-"))
        val connection = HostConnection(host, node)
        val directory = connection.command(listOf("mktemp", "-d", "/tmp/jormanager-leios-XXXXXXXXXX")).trim()
        require(directory.matches(Regex("/tmp/jormanager-leios-[A-Za-z0-9]+")))
        val skey = "$directory/bls.skey"
        try {
            if (request.intent == "prepare") {
                require(request.signingKey == null)
                connection.command(listOf(host.cardanoCliPath, "dijkstra", "node", "key-gen-BLS", "--verification-key-file", "$directory/generated.vkey", "--signing-key-file", skey))
                connection.command(listOf("chmod", "600", skey))
            } else {
                val secret = requireNotNull(request.signingKey)
                require(secret.length <= 16384)
                writeSecret(host, skey, secret)
            }
            connection.command(listOf(host.cardanoCliPath, "dijkstra", "key", "verification-key", "--signing-key-file", skey, "--verification-key-file", "$directory/derived.vkey"))
            val derived = bytesFromEnvelope(connection.command(listOf("cat", "$directory/derived.vkey")))
            require(DijkstraBlockDecoder.isValidBlsPublicKeySize(derived.size))
            if (request.intent == "prepare") require(derived.contentEquals(bytesFromEnvelope(connection.command(listOf("cat", "$directory/generated.vkey")))))
            val owner = requireNotNull(wallets.findByIdOrNull(node.ownerStakingAccountId)?.stakingVkey?.content)
            val reward = requireNotNull(wallets.findByIdOrNull(node.rewardsStakingAccountId)?.stakingVkey?.content)
            val cold = requireNotNull(files.findByIdOrNull(node.coreVKeyId)?.content)
            val vrf = requireNotNull(files.findByIdOrNull(node.vrfVKeyId)?.content)
            listOf("owner" to owner, "reward" to reward, "cold" to cold, "vrf" to vrf).forEach { (name, content) -> connection.commandWriteFile("$directory/$name.vkey", content) }
            val genesis = json.readTree(requireNotNull(files.findByIdOrNull(node.genesisShelleyFileId)).content)
            val networkArgs = if (genesis.path("networkId").asString().equals("Mainnet", true)) {
                listOf("--mainnet")
            } else {
                val magic = genesis.path("networkMagic").asString()
                require(magic.matches(Regex("[0-9]+")))
                listOf("--testnet-magic", magic)
            }
            connection.command(
                listOf(
                    host.cardanoCliPath,
                    "dijkstra",
                    "stake-pool",
                    "registration-certificate",
                    "--cold-verification-key-file",
                    "$directory/cold.vkey",
                    "--vrf-verification-key-file",
                    "$directory/vrf.vkey",
                    "--bls-signing-key-file",
                    skey,
                    "--pool-pledge",
                    "0",
                    "--pool-cost",
                    "0",
                    "--pool-margin",
                    "0",
                    "--pool-reward-account-verification-key-file",
                    "$directory/reward.vkey",
                    "--pool-owner-stake-verification-key-file",
                    "$directory/owner.vkey"
                ) + networkArgs + listOf("--out-file", "$directory/pool.cert")
            )
            val certHex = json.readTree(connection.command(listOf("cat", "$directory/pool.cert"))).path("cborHex").asString()
            require(certHex.isNotEmpty() && certHex.length % 2 == 0 && certHex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
            val certificate = JormanagerCbor.decodeLedger(certHex.hexToByteArray()).requireUntaggedArray()
            require(certificate.size == 11 && certificate[0].requireUntaggedInteger().toInt() == 3)
            val bls = certificate[3].requireUntaggedArray()
            require(bls.size == 2)
            val public = bls[0].requireUntaggedBytes()
            val proof = bls[1].requireUntaggedBytes()
            require(DijkstraBlockDecoder.isValidBlsKeyAndProof(public, proof) && public.contentEquals(derived))
            require(request.publicKeyHex == null || request.publicKeyHex.equals(public.toHexString(), true))
            require(request.proofOfPossessionHex == null || request.proofOfPossessionHex.equals(proof.toHexString(), true))
            val secret = connection.command(listOf("cat", skey))
            val encrypted = walletUtils.encryptSKeyContent(secret, request.spendingPassword)
            val after = validateTarget()
            check(
                after.networkKey == evidence.networkKey && after.era == evidence.era &&
                    after.generation == evidence.generation && after.source == evidence.source
            ) { "Key target evidence changed" }
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(public)
            val provenance = "cli-derived-key-and-certificate:" + digest.digest(proof).toHexString()
            return requireNotNull(
                transaction.execute {
                    val file = files.save(File(name = "leios-${node.id}-${UUID.randomUUID()}.skey", content = encrypted))
                    keys.save(
                        LeiosVotingKey(
                            networkKey = network,
                            poolId = poolId,
                            publicKey = public,
                            proof = proof,
                            signingFileId = requireNotNull(file.id),
                            preparedAt = Instant.now(),
                            validationProvenance = provenance
                        )
                    )
                }
            )
        } finally {
            connection.command(listOf("rm", "-rf", directory))
        }
    }
}
