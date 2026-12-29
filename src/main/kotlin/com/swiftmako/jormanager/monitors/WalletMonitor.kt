package com.swiftmako.jormanager.monitors

import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel.Factory.CONFLATED
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Scope
import org.springframework.data.repository.findByIdOrNull
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

@Component("walletMonitor")
@Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
@Lazy(false)
class WalletMonitor
    @Autowired
    constructor(
        private val nodeRepository: NodeRepository,
        private val fileRepository: FileRepository,
        private val walletUtils: WalletUtils,
        private val webSocketTemplate: SimpMessagingTemplate,
        @param:Qualifier("refreshWalletChannel") private val refreshWalletChannel: MutableStateFlow<Long?>,
        private val jsonMapper: JsonMapper,
        private val hostRepository: HostRepository,
        private val cardanoRepository: CardanoRepository,
    ) : SmartLifecycle,
        CoroutineScope {
        private val log by lazy { LoggerFactory.getLogger("WalletMonitor") }
        private val lifecycle =
            CoroutineMonitorLifecycle(
                monitorName = "WalletMonitor",
                shutdownMode = MonitorShutdownMode.CancelAndJoinRoot,
            )

        override val coroutineContext: CoroutineContext
            get() = lifecycle.coroutineContext

        override fun isAutoStartup() = lifecycle.isAutoStartup()

        override fun isRunning() = lifecycle.isRunning()

        override fun start() {
            log.info("Starting WalletMonitor...")

            monitorWallet()
        }

        private fun monitorWallet() {
            launch {
                refreshWalletChannel.filterNotNull().buffer(capacity = CONFLATED).collect {
                    try {
                        val defaultNode = nodeRepository.findDefault()
                            ?: throw IOException("No default node")
                        val genesisFile = fileRepository.findByIdOrNull(defaultNode.genesisShelleyFileId)
                            ?: throw IOException("Genesis file not found for default node")
                        val genesis =
                            runCatching { jsonMapper.readValue(genesisFile.content, GenesisShelley::class.java) }
                                .getOrNull()
                                ?: throw IOException("Invalid Shelley genesis")
                        val magicString = if (genesis.networkId.equals("testnet", ignoreCase = true)) {
                            "--testnet-magic ${genesis.networkMagic}"
                        } else {
                            "--mainnet"
                        }
                        val defaultHost = hostRepository.findByIdOrNull(defaultNode.hostId)
                            ?: throw IOException("Host not found for default node")
                        val socketPath = "--socket-path ${defaultHost.nodeHomePath}/${defaultNode.name}/db/socket"
                        val era = cardanoRepository.getEra(defaultHost, defaultNode, magicString, socketPath)
                        if (magicString.isNotBlank() && era.isNotBlank()) {
                            val result =
                                walletUtils.getWalletItems(
                                    magicString = magicString,
                                    era = era,
                                    node = defaultNode,
                                    host = defaultHost,
                                    allowCliFallback = false,
                                )
                            runCatching { walletUtils.walletChainReadState(defaultNode) }.getOrNull()?.let { chainState ->
                                webSocketTemplate.convertAndSend(
                                    "/topic/messages",
                                    SocketResponse.Success(
                                        type = "chainstatus",
                                        data =
                                            mapOf(
                                                "networkKey" to chainState.networkKey,
                                                "status" to chainState.status,
                                                "reason" to chainState.reason,
                                                "observedTip" to chainState.observedTip,
                                                "lastCompletePoint" to chainState.lastCompletePoint,
                                                "walletReady" to chainState.walletReady,
                                                "generation" to chainState.generation,
                                                "syncedBlockHeight" to chainState.syncedBlockHeight,
                                                "observedTipHeight" to chainState.observedTipHeight,
                                                "defaultNetwork" to true,
                                            ),
                                    ),
                                )
                            }
                            webSocketTemplate.convertAndSend(
                                "/topic/messages",
                                SocketResponse.Success(type = "wallet", data = result)
                            )
                        }
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        if (!lifecycle.isShuttingDown) {
                            log.error("Error monitoring wallet!", e)
                            try {
                                webSocketTemplate.convertAndSend(
                                    "/topic/messages",
                                    SocketResponse.Error("wallet", e)
                                )
                            } catch (failure: Exception) {
                                if (failure is CancellationException) throw failure
                                log.warn("Unable to publish wallet refresh failure", failure)
                            }
                        }
                    }
                }
            }
        }

        override fun stop(callback: Runnable) = lifecycle.stop(callback)

        override fun stop() = lifecycle.stop()
    }
