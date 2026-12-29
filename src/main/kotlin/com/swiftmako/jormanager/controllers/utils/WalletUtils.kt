package com.swiftmako.jormanager.controllers.utils

import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.WalletEntry
import com.swiftmako.jormanager.jackson.QueryUtxoParser
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.sumByBigInteger
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.model.ProtocolParameters
import com.swiftmako.jormanager.model.QueryTip
import com.swiftmako.jormanager.model.RegCert
import com.swiftmako.jormanager.model.StakeAddressInfo
import com.swiftmako.jormanager.model.Utxo
import com.swiftmako.jormanager.model.WalletItem
import com.swiftmako.jormanager.model.toNativeAssetMap
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.repositories.LedgerRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.WalletRepository
import com.swiftmako.jormanager.services.ChainIngestionCoordinator
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.rawByteLength
import com.swiftmako.jormanager.utils.requireUntaggedArray
import com.swiftmako.jormanager.utils.requireUntaggedBytes
import java.io.IOException
import java.math.BigInteger
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.context.annotation.Scope
import org.springframework.data.repository.findByIdOrNull
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder
import org.springframework.security.crypto.codec.Hex
import org.springframework.security.crypto.codec.Utf8
import org.springframework.security.crypto.encrypt.AesGcmBytesEncryptor
import org.springframework.security.crypto.encrypt.TextEncryptor
import org.springframework.stereotype.Component
import technology.westberg.kotlinx.cbor.dsl.cborBytes
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper

@Component
@Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
class WalletUtils
    @Autowired
    constructor(
        private val hostRepository: HostRepository,
        private val nodeRepository: NodeRepository,
        private val walletRepository: WalletRepository,
        private val fileRepository: FileRepository,
        private val argon2PasswordEncoder: Argon2PasswordEncoder,
        @param:Value("\${jormanager.spendingpassword}") private val spendingPasswordHash: String,
        private val jsonMapper: JsonMapper,
        private val queryUtxoParser: QueryUtxoParser,
        private val chainIngestionCoordinator: ChainIngestionCoordinator,
        private val ledgerDao: LedgerDao,
        private val cardanoRepository: CardanoRepository,
    ) {
        private val log by lazy { LoggerFactory.getLogger("WalletUtils") }
        private val stakeAddressInfoListType = object : TypeReference<List<StakeAddressInfo>>() {}

        suspend fun getWalletItems(
            magicString: String,
            era: String
        ): List<WalletItem> {
            val entries = walletRepository.findAllNotDeleted()
            if (entries.isEmpty()) return emptyList()
            val node = nodeRepository.findDefault() ?: throw IOException("No default node")
            val host = hostRepository.findByIdOrNull(node.hostId) ?: throw IOException("Host for default node not found")
            return getWalletItems(magicString, era, node, host, entries = entries)
        }

        fun walletChainReadState(node: Node) = chainIngestionCoordinator.walletIndexState(cardanoRepository.networkKey(node)).readState

        suspend fun getWalletItems(
            magicString: String,
            era: String,
            node: Node,
            host: Host,
            connection: HostConnection = HostConnection(host, node),
            entries: List<WalletEntry> = walletRepository.findAllNotDeleted(),
            allowCliFallback: Boolean = true,
        ): List<WalletItem> {
            if (entries.isEmpty()) return emptyList()
            val socket = "--socket-path ${host.nodeHomePath}/${node.name}/db/socket"
            val network = cardanoRepository.networkKey(node)
            val utxosByAddress =
                getUtxosByAddressOrNull(
                    host = host,
                    hostConnection = connection,
                    magicString = magicString,
                    socketPath = socket,
                    era = era,
                    paymentAddresses = entries.map { it.paymentAddr },
                    node = node,
                    networkKey = network,
                    allowCliFallback = allowCliFallback,
                ) ?: return entries.map(::buildUnsyncedWalletItem)
            val stakeAddresses =
                entries
                    .filter { it.type == "stake" || it.type == "pledge" }
                    .mapTo(LinkedHashSet()) { requireNotNull(it.stakingAddr) }
            val stakeInfoByAddress =
                getStakeAddressInfoByAddress(
                    host = host,
                    hostConnection = connection,
                    magicString = magicString,
                    socketPath = socket,
                    era = era,
                    addresses = stakeAddresses,
                )
            return entries.map { entry ->
                val utxos = utxosByAddress[entry.paymentAddr].orEmpty()
                val stakingInfo =
                    if (entry.type == "stake" || entry.type == "pledge") {
                        stakeInfoByAddress[requireNotNull(entry.stakingAddr)].orEmpty()
                    } else {
                        emptyList()
                    }
                buildWalletItem(entry, utxos, stakingInfo)
            }
        }

        fun getWalletItem(
            host: Host,
            hostConnection: HostConnection,
            magicString: String,
            socketPath: String,
            era: String,
            walletEntry: WalletEntry,
            preloadedConfirmedUtxos: List<Utxo>? = null,
            preloadedNetwork: String? = null,
        ): WalletItem {
            val utxos =
                if (preloadedConfirmedUtxos != null && preloadedNetwork != null) {
                    val normalizedAddr = QueryUtxoParser.normalizeAddress(walletEntry.paymentAddr)
                    ledgerDao.liveUtxos(preloadedNetwork, normalizedAddr, preloadedConfirmedUtxos)
                } else {
                    getUtxos(host, hostConnection, magicString, socketPath, era, walletEntry.paymentAddr)
                }

            val stakingInfo =
                if (walletEntry.type == "stake" || walletEntry.type == "pledge") {
                    queryTimedStakeAddressInfo(
                        host,
                        hostConnection,
                        magicString,
                        socketPath,
                        era,
                        requireNotNull(walletEntry.stakingAddr),
                    )
                } else {
                    emptyList()
                }
            return buildWalletItem(walletEntry, utxos, stakingInfo)
        }

        private fun buildUnsyncedWalletItem(walletEntry: WalletEntry): WalletItem =
            WalletItem(
                id = walletEntry.id!!,
                name = walletEntry.name,
                type = walletEntry.type,
                paymentAddr = walletEntry.paymentAddr,
                hasPaymentKeys = walletEntry.paymentSkey != null,
                paymentAddrUtxoCount = null,
                paymentAddrLovelace = null,
                stakingAddr = walletEntry.stakingAddr,
                stakingAddrRegistered = null,
                stakingAddrLovelace = null,
                nativeAssetMap = null,
            )

        private fun buildWalletItem(
            walletEntry: WalletEntry,
            utxos: List<Utxo>,
            stakingInfo: List<StakeAddressInfo>,
        ): WalletItem {
            val stakingAddrLovelace = stakingInfo.takeIf { it.isNotEmpty() }?.sumByBigInteger { it.rewardAccountBalance }
            val stakingAddrRegistered = stakingAddrLovelace != null
            return WalletItem(
                walletEntry.id!!,
                walletEntry.name,
                walletEntry.type,
                walletEntry.paymentAddr,
                walletEntry.paymentSkey != null,
                utxos.size.toLong(),
                utxos.sumByBigInteger { it.lovelace },
                walletEntry.stakingAddr,
                stakingAddrRegistered,
                stakingAddrLovelace ?: BigInteger.ZERO,
                utxos.toNativeAssetMap(),
            )
        }

        private fun queryTimedStakeAddressInfo(
            host: Host,
            hostConnection: HostConnection,
            magicString: String,
            socketPath: String,
            era: String,
            address: String,
        ): List<StakeAddressInfo> {
            val start = System.currentTimeMillis()
            val stakingInfo = getStakeAddressInfo(host, hostConnection, magicString, socketPath, era, address)
            (System.currentTimeMillis() - start).takeIf { it > 1000L }?.let {
                log.warn("stakeAddressInfo: $address, ${it}ms")
            }
            return stakingInfo
        }

        suspend fun getStakeAddressInfoByAddress(
            host: Host,
            hostConnection: HostConnection,
            magicString: String,
            socketPath: String,
            era: String,
            addresses: Collection<String>,
        ): Map<String, List<StakeAddressInfo>> {
            val uniqueAddresses = addresses.toCollection(LinkedHashSet())
            if (uniqueAddresses.isEmpty()) return emptyMap()
            if (uniqueAddresses.size == 1) {
                val single = uniqueAddresses.single()
                return mapOf(single to queryTimedStakeAddressInfo(host, hostConnection, magicString, socketPath, era, single))
            }
            val semaphore = Semaphore(STAKE_QUERY_CONCURRENCY)
            return coroutineScope {
                uniqueAddresses
                    .map { address ->
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                address to queryTimedStakeAddressInfo(host, hostConnection, magicString, socketPath, era, address)
                            }
                        }
                    }.awaitAll()
                    .toMap()
            }
        }

        fun getStakeAddressInfo(
            host: Host,
            hostConnection: HostConnection,
            magicString: String,
            socketPath: String,
            era: String,
            address: String,
        ): List<StakeAddressInfo> {
            val args = listOf(host.cardanoCliPath, era, "query", "stake-address-info", "--address", address) +
                magicString.split(" ") + socketPath.split(" ") + listOf("--output-json")
            return runCatching {
                jsonMapper.readValue(hostConnection.commandArgs(args), stakeAddressInfoListType)
            }.getOrNull()
                ?: throw IOException("Invalid stake address information")
        }

        data class AccountSnapshot(
            val networkKey: String,
            val nodeId: Long,
            val hostId: Long,
            val address: String,
            val point: ChainPoint,
            val registered: Boolean,
            val rewardAccountBalance: String?,
            val stakeRegistrationDeposit: String?,
        )

        /** Query only at the requested, completely indexed point; never infer rewards from history. */
        fun getAccountSnapshot(
            node: Node,
            address: String,
            expectedPoint: ChainPoint
        ): AccountSnapshot {
            val networkKey = cardanoRepository.networkKey(node)
            val host = hostRepository.findByIdOrNull(node.hostId) ?: throw IOException("Node host unavailable")
            val genesisFile = fileRepository.findByIdOrNull(node.genesisShelleyFileId) ?: throw IOException("Genesis unavailable")
            val genesis =
                runCatching { jsonMapper.readValue(genesisFile.content, GenesisShelley::class.java) }
                    .getOrNull()
                    ?: throw IOException("Invalid genesis")
            val magic = if (genesis.networkId.equals("testnet", true)) "--testnet-magic ${genesis.networkMagic}" else "--mainnet"
            val socket = "--socket-path ${host.nodeHomePath}/${node.name}/db/socket"
            val era = cardanoRepository.getEra(host, node, magic, socket)
            val connection = HostConnection(host, node)

            fun checkIndexedPoint() {
                val state = chainIngestionCoordinator.status(networkKey)
                check(
                    state.status == "complete" && state.lastCompletePoint == expectedPoint && state.observedTip == expectedPoint &&
                        cardanoRepository.networkKey(node) == networkKey
                ) { "Account state is not available at the requested indexed point" }
            }

            fun tip(): ChainPoint {
                val args = listOf(host.cardanoCliPath, era, "query", "tip") + magic.split(" ") + socket.split(" ") + "--output-json"
                val value =
                    runCatching { jsonMapper.readValue(connection.commandArgs(args), QueryTip::class.java) }
                        .getOrNull()
                        ?: throw IOException("Invalid node tip")
                return ChainPoint(value.slot.toString(), value.hash.lowercase())
            }
            checkIndexedPoint()
            check(tip() == expectedPoint) { "Node is not at the requested indexed point" }
            val info = getStakeAddressInfo(host, connection, magic, socket, era, address)
            require(info.size <= 1 && info.all { it.address == address }) { "Invalid account query response" }
            check(tip() == expectedPoint) { "Node point changed during account query" }
            checkIndexedPoint()
            val account = info.singleOrNull()
            return AccountSnapshot(
                networkKey,
                requireNotNull(node.id),
                requireNotNull(host.id),
                address,
                expectedPoint,
                account != null,
                account?.rewardAccountBalance?.toString(),
                account?.stakeAddressDeposit?.toString()
            )
        }

        fun getUtxos(
            host: Host,
            hostConnection: HostConnection,
            magicString: String,
            socketPath: String,
            era: String,
            paymentAddr: String,
        ): List<Utxo> =
            getUtxosByAddress(
                host = host,
                hostConnection = hostConnection,
                magicString = magicString,
                socketPath = socketPath,
                era = era,
                paymentAddresses = listOf(paymentAddr),
            )[paymentAddr].orEmpty()

        fun getUtxosByAddress(
            host: Host,
            hostConnection: HostConnection,
            magicString: String,
            socketPath: String,
            era: String,
            paymentAddresses: Collection<String>,
            node: Node? = null,
            networkKey: String? = null,
        ): Map<String, List<Utxo>> =
            requireNotNull(
                getUtxosByAddressOrNull(
                    host = host,
                    hostConnection = hostConnection,
                    magicString = magicString,
                    socketPath = socketPath,
                    era = era,
                    paymentAddresses = paymentAddresses,
                    node = node,
                    networkKey = networkKey,
                    allowCliFallback = true,
                )
            )

        private fun getUtxosByAddressOrNull(
            host: Host,
            hostConnection: HostConnection,
            magicString: String,
            socketPath: String,
            era: String,
            paymentAddresses: Collection<String>,
            node: Node? = null,
            networkKey: String? = null,
            allowCliFallback: Boolean = true,
        ): Map<String, List<Utxo>>? {
            if (paymentAddresses.isEmpty()) return emptyMap()
            val targetNode = node ?: (nodeRepository.findDefault() ?: throw IOException("No default node"))
            require(
                targetNode.hostId == host.id &&
                    socketPath == "--socket-path ${host.nodeHomePath}/${targetNode.name}/db/socket"
            ) { "Wallet target node changed" }
            val network = networkKey ?: cardanoRepository.networkKey(targetNode)
            val normalizedByRaw = paymentAddresses.associateWith { QueryUtxoParser.normalizeAddress(it) }
            val uniqueNormalized = LinkedHashSet(normalizedByRaw.values)
            val indexed =
                indexedUtxosIfCurrent(
                    network = network,
                    host = host,
                    hostConnection = hostConnection,
                    magicString = magicString,
                    socketPath = socketPath,
                    era = era,
                    addresses = uniqueNormalized,
                )
            if (indexed != null) {
                val liveByNormalized =
                    uniqueNormalized.associateWith { normAddr ->
                        ledgerDao.liveUtxos(network, normAddr, indexed[normAddr].orEmpty())
                    }
                return normalizedByRaw.mapValues { (_, normAddr) -> liveByNormalized[normAddr].orEmpty() }
            }
            if (!allowCliFallback) {
                return null
            }
            val addressArgs = uniqueNormalized.flatMap { listOf("--address", it) }
            val args = listOf(host.cardanoCliPath, era, "query", "utxo") +
                addressArgs +
                magicString.split(" ") + socketPath.split(" ") + "--output-json"
            val rawJson = hostConnection.commandArgs(args)
            val addressed =
                runCatching { queryUtxoParser.parseWithAddresses(rawJson) }
                    .getOrElse { throw IOException("Invalid UTxO response", it) }
                    ?: throw IOException("Invalid UTxO response")
            val confirmedByNormalized: Map<String, List<Utxo>> =
                run {
                    val grouped = LinkedHashMap<String, MutableList<Utxo>>()
                    uniqueNormalized.forEach { grouped[it] = mutableListOf() }
                    for (entry in addressed) {
                        val ownerAddress =
                            entry.address
                                ?: if (uniqueNormalized.size == 1) {
                                    uniqueNormalized.single()
                                } else {
                                    throw IOException("Multi-address UTxO response omitted output address for ${entry.utxo.hash}#${entry.utxo.ix}")
                                }
                        grouped.getOrPut(ownerAddress) { mutableListOf() }.add(entry.utxo)
                    }
                    grouped
                }
            val liveByNormalized =
                uniqueNormalized.associateWith { normAddr ->
                    ledgerDao.liveUtxos(network, normAddr, confirmedByNormalized[normAddr].orEmpty())
                }
            return normalizedByRaw.mapValues { (_, normAddr) -> liveByNormalized[normAddr].orEmpty() }
        }

        /**
         * Reads confirmed UTxOs from the local PostgreSQL projection when the chain index is wallet-ready
         * and within [MAX_INDEX_LAG_BLOCKS] block(s) of the live node tip, avoiding slow per-address CLI
         * scans while falling back to `cardano-cli query utxo` whenever the index is further behind or unavailable.
         */
        private fun indexedUtxosIfCurrent(
            network: String,
            host: Host,
            hostConnection: HostConnection,
            magicString: String,
            socketPath: String,
            era: String,
            addresses: Set<String>,
        ): Map<String, List<Utxo>>? {
            if (addresses.isEmpty()) return emptyMap()
            return try {
                val before = chainIngestionCoordinator.walletIndexState(network)
                val beforeState = before.readState
                val completePoint = beforeState.lastCompletePoint
                if (!beforeState.walletReady || completePoint == null) {
                    return null
                }
                val tipArgs = listOf(host.cardanoCliPath, era, "query", "tip") +
                    magicString.split(" ") + socketPath.split(" ") + "--output-json"
                val tipJson =
                    runCatching { jsonMapper.readValue(hostConnection.commandArgs(tipArgs), QueryTip::class.java) }
                        .getOrNull()
                        ?: return null
                if (tipJson.hash.isBlank()) return null
                val tipPoint = ChainPoint(tipJson.slot.toString(), tipJson.hash.lowercase())
                val completeSlot = completePoint.slot.toLongOrNull()
                val withinTolerance =
                    tipPoint == completePoint ||
                        (
                            tipJson.block > 0L &&
                                before.lastCompleteHeight != null &&
                                completeSlot != null &&
                                tipJson.block >= before.lastCompleteHeight &&
                                tipJson.block - before.lastCompleteHeight <= MAX_INDEX_LAG_BLOCKS &&
                                tipJson.slot >= completeSlot
                        )
                if (!withinTolerance) {
                    return null
                }
                val indexed = LedgerRepository.queryUtxos(network, addresses)
                val after = chainIngestionCoordinator.walletIndexState(network).readState
                if (!after.walletReady || after.generation != beforeState.generation) {
                    return null
                }
                indexed
            } catch (e: Exception) {
                log.debug("Falling back to CLI UTxO query because local index lookup was unavailable", e)
                null
            }
        }

        fun queryReferenceScriptSize(
            host: Host,
            hostConnection: HostConnection,
            magicString: String,
            socketPath: String,
            era: String,
            utxos: Collection<Utxo>,
        ): Long {
            if (utxos.isEmpty()) {
                return 0L
            }
            val node = nodeRepository.findDefault() ?: throw IOException("No default node")
            val network = cardanoRepository.networkKey(node)

            var pendingSize = 0L
            val confirmed = utxos.filter { utxo ->
                val pending = ledgerDao.pendingOutput(network, utxo.hash, Math.toIntExact(utxo.ix))
                pending?.referenceScriptDetails?.let { script ->
                    val size = if (script.language == 0) script.raw.rawByteLength() else script.raw.requireUntaggedBytes().size
                    pendingSize = Math.addExact(pendingSize, size.toLong())
                }
                pending == null
            }
            if (confirmed.isEmpty()) return pendingSize
            val args = listOf(host.cardanoCliPath, era, "query", "ref-script-size") +
                confirmed.flatMap { listOf("--tx-in", "${it.hash}#${it.ix}") } +
                magicString.split(" ") + socketPath.split(" ") + "--output-text"
            val output = hostConnection.commandArgs(args).trim()
            val confirmedSize = REFERENCE_SCRIPT_SIZE_REGEX
                .matchEntire(output)
                ?.groupValues
                ?.get(1)
                ?.toLongOrNull()
                ?: throw IOException("Unable to determine reference script size: $output")
            return Math.addExact(pendingSize, confirmedSize)
        }

        fun upgradeShelleyRegcertToConway(
            regCertFile: File,
            protocolParameters: ProtocolParameters
        ): File {
            log.info("Upgrading Shelley staking reg cert to Conway")
            val regCert = requireNotNull(jsonMapper.readValue(regCertFile.content, RegCert::class.java))
            val array =
                JormanagerCbor.protocolCodec
                    .decodeFull(regCert.cborHex.hexToByteArray())
                    .requireUntaggedArray()[1]
                    .requireUntaggedArray()
            val regCertConwayJson =
                jsonMapper.writeValueAsString(
                    RegCert(
                        type = "CertificateConway",
                        description = "Stake Address Registration Certificate",
                        cborHex =
                            cborBytes {
                                array(3) {
                                    int(7)
                                    item(array)
                                    int(protocolParameters.stakeAddressDeposit)
                                }
                            }.toHexString()
                    )
                )

            return fileRepository.save(
                regCertFile.copy(
                    content = regCertConwayJson
                )
            )
        }

        fun getSKeyContent(
            skey: File,
            spendingPassword: String
        ): String =
            if (skey.content.isHex) {
                decryptSKeyContent(skey, spendingPassword)
            } else {
                val cipherText = encryptSKeyContent(skey.content, spendingPassword)
                fileRepository.save(skey.copy(content = cipherText))
                skey.content
            }

        fun isValidSpendingPassword(spendingPassword: String): Boolean = argon2PasswordEncoder.matches(spendingPassword, spendingPasswordHash)

        fun decryptSKeyContentForRepair(
            ciphertext: String,
            spendingPassword: String
        ): String? =
            try {
                currentTextEncryptor(spendingPassword).decrypt(ciphertext)
            } catch (e: Exception) {
                try {
                    legacyCompatibleTextEncryptor(spendingPassword).decrypt(ciphertext)
                } catch (e: Exception) {
                    null
                }
            }

        fun encryptSKeyContentForRepair(
            cleartext: String,
            spendingPassword: String
        ): String {
            val textEncryptor = currentTextEncryptor(spendingPassword)
            return textEncryptor.encrypt(cleartext)
        }

        fun encryptSKeyContent(
            cleartext: String,
            spendingPassword: String
        ): String {
            if (!isValidSpendingPassword(spendingPassword)) {
                throw InvalidSpendingPasswordException()
            }
            val textEncryptor = currentTextEncryptor(spendingPassword)
            return textEncryptor.encrypt(cleartext)
        }

        private fun decryptSKeyContent(
            skey: File,
            spendingPassword: String
        ): String {
            if (!isValidSpendingPassword(spendingPassword)) {
                throw InvalidSpendingPasswordException()
            }

            val textEncryptor = currentTextEncryptor(spendingPassword)
            return try {
                textEncryptor.decrypt(skey.content)
            } catch (e: Exception) {
                val cleartext = legacyCompatibleTextEncryptor(spendingPassword).decrypt(skey.content)
                fileRepository.save(skey.copy(content = textEncryptor.encrypt(cleartext)))
                cleartext
            }
        }

        private fun currentTextEncryptor(password: String): TextEncryptor = textEncryptor(AesGcmBytesEncryptor.withPassword(password, S).build())

        private fun legacyCompatibleTextEncryptor(password: String): TextEncryptor {
            // Matches Encryptors.delux so existing keys can be decrypted and re-encrypted.
            val keySpec = PBEKeySpec(password.toCharArray(), Hex.decode(S), 1024, 256)
            val secretKey = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(keySpec)
            return textEncryptor(AesGcmBytesEncryptor.withSecretKey(secretKey).build())
        }

        private fun textEncryptor(encryptor: AesGcmBytesEncryptor): TextEncryptor =
            object : TextEncryptor {
                override fun encrypt(text: String): String = String(Hex.encode(encryptor.encrypt(Utf8.encode(text))))

                override fun decrypt(encryptedText: String): String = Utf8.decode(encryptor.decrypt(Hex.decode(encryptedText)))
            }

        companion object {
            const val S = "4b38652a506b513742655764375270794e3273473961596266670a"
            const val STAKE_QUERY_CONCURRENCY = 4
            private const val MAX_INDEX_LAG_BLOCKS = 1L
            private val HEX_REGEX = Regex("^[0-9a-fA-F]+$")
            private val REFERENCE_SCRIPT_SIZE_REGEX = Regex("Reference inputs scripts size is ([0-9]+) bytes\\.")
            val String.isHex: Boolean
                get() = this.matches(HEX_REGEX)
        }
    }
