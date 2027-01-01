package com.swiftmako.jormanager.monitors

import com.swiftmako.jormanager.controllers.utils.SSHClientPool
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.ignoreExceptions
import com.swiftmako.jormanager.model.Config
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.monitors.utils.ChainRepositoryHelper.getChainBlocksForSyncStart
import com.swiftmako.jormanager.nodeclient.protocols.chainsync.ChainSyncProtocol
import com.swiftmako.jormanager.nodeclient.protocols.handshake.HandshakeProtocol
import com.swiftmako.jormanager.nodeclient.protocols.handshake.HandshakeRefusedException
import com.swiftmako.jormanager.nodeclient.protocols.handshake.MsgProposeVersions
import com.swiftmako.jormanager.nodeclient.protocols.keepalive.KeepAliveProtocol
import com.swiftmako.jormanager.nodeclient.protocols.mux.Mux
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.services.PooltoolService
import io.ktor.network.selector.ActorSelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.TypeOfService
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.connection
import java.io.IOException
import java.net.DatagramSocket
import java.net.ServerSocket
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.LocalPortForwarder
import net.schmizz.sshj.connection.channel.direct.Parameters
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Scope
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

@Component("pooltoolMonitor")
@Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
@Lazy(false)
class PooltoolMonitor
    @Autowired
    constructor(
        private val chainRepository: ChainRepository,
        private val hostRepository: HostRepository,
        private val fileRepository: FileRepository,
        private val jsonMapper: JsonMapper,
        @param:Qualifier("lenientJsonMapper") private val lenientJsonMapper: JsonMapper,
        @param:Qualifier("nodesChannel") private val nodesChannel: MutableSharedFlow<Node>,
        private val pooltoolService: PooltoolService,
        @param:Value("\${pooltool.apikey}") private val pooltoolApiKey: String,
    ) : SmartLifecycle,
        CoroutineScope {
        private val log by lazy { LoggerFactory.getLogger("PooltoolMonitor") }
        private val lifecycle =
            CoroutineMonitorLifecycle(
                monitorName = "PooltoolMonitor",
                autoStartup = { pooltoolApiKey.isNotBlank() },
            )

        private val mutex = Mutex()
        private val monitorJobMap: MutableMap<Long, Job> = mutableMapOf()

        override val coroutineContext: CoroutineContext
            get() = lifecycle.coroutineContext

        override fun isAutoStartup() = lifecycle.isAutoStartup()

        override fun isRunning() = lifecycle.isRunning()

        override fun start() {
            log.info("Starting PooltoolMonitor...")

            monitorCoreNodes()
        }

        private fun monitorCoreNodes() {
            launch {
                nodesChannel.collect { node ->
                    mutex.withLock {
                        val existingJob = node.id?.let(monitorJobMap::remove)
                        if (existingJob?.isActive == true) {
                            existingJob.cancel()
                        }
                        if (node.isDeleted || node.type != "core" || node.poolId.isNullOrBlank()) {
                            log.info("Skip pooltool monitoring for non-running, pool-less, or relay node: ${node.name}")
                            return@collect
                        }
                        log.info("Start pooltool monitoring for core node: ${node.name}")

                        // Start a new monitoring job for this node
                        hostRepository.findByIdOrNull(node.hostId)?.let { host ->
                            val monitoringJob =
                                launch {
                                    when (host.type) {
                                        "local" -> {
                                            monitorBlocksLocal(host, node)
                                        }

                                        "remote" -> {
                                            monitorBlocksRemote(host, node)
                                        }
                                    }
                                }
                            monitorJobMap[node.id!!] = monitoringJob
                        } ?: log.error("Host not found for id ${node.hostId}")
                    }
                }
            }
        }

        private suspend fun monitorBlocksLocal(
            host: Host,
            node: Node,
            port: Int? = null
        ) {
            coroutineScope {
                var handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                while (true) {
                    var mux: Mux? = null
                    var retryImmediately = false
                    try {
                        val byronGenesisFile =
                            fileRepository.findByIdOrNull(node.genesisByronFileId)
                                ?: throw IOException("Unable to read byron genesis file!")
                        val byron =
                            requireNotNull(jsonMapper.readValue(byronGenesisFile.content, com.swiftmako.jormanager.model.GenesisByron::class.java))
                        val byronEpochSlots = Math.multiplyExact(byron.protocolConsts.k, 10L)
                        require(byronEpochSlots > 0L) { "Invalid Byron epoch slots" }
                        val shelleyGenesisFile =
                            fileRepository.findByIdOrNull(node.genesisShelleyFileId)
                                ?: throw IOException("Unable to read shelley genesis file!")
                        val shelley =
                            requireNotNull(jsonMapper.readValue(shelleyGenesisFile.content, GenesisShelley::class.java))
                        val networkMagic = shelley.networkMagic ?: throw IOException("network magic not found!")
                        val configFile =
                            fileRepository.findByIdOrNull(node.configFileId)
                                ?: throw IOException("Unable to read config file")
                        val shelleyGenesisHash =
                            Config
                                .parse(configFile.content, lenientJsonMapper)
                                .shelleyGenesisHash
                                .hexToByteArray()

                        val listen =
                            if (host.isRemote) {
                                "127.0.0.1"
                            } else {
                                host.dialAddress(node.listen)
                            }

                        // Load intersection candidates before connecting so slow cold-start DB queries
                        // cannot exceed cardano-node's post-handshake protocolIdleTimeout.
                        val chainBlocks = getChainBlocksForSyncStart(chainRepository)

                        aSocket(ActorSelectorManager(coroutineContext))
                            .tcp()
                            .connect(InetSocketAddress(listen, port ?: node.port)) {
                                noDelay = true
                                keepAlive = true
                                lingerSeconds = 0
                                typeOfService = TypeOfService.IPTOS_LOWDELAY
                            }.use { socket ->
                                log.debug("ChainMonitor Socket connected")
                                val socketConnection = socket.connection()
                                val connectionMux = Mux(socketConnection)
                                mux = connectionMux
                                connectionMux.execute(HandshakeProtocol(networkMagic, handshakeVersions))
                                handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                                connectionMux.execute(
                                    KeepAliveProtocol(),
                                    ChainSyncProtocol(
                                        host,
                                        shelleyGenesisHash,
                                        chainBlocks,
                                        chainRepository,
                                        isPooltool = true,
                                        pooltoolService = pooltoolService,
                                        pooltoolApiKey = pooltoolApiKey,
                                        poolId = requireNotNull(node.poolId) { "Pool ID is required for pooltool monitoring" },
                                        byronEpochSlots = byronEpochSlots,
                                    )
                                )
                            }
                    } catch (e: CancellationException) {
                        mux?.shutdownGracefully()
                        throw e
                    } catch (e: HandshakeRefusedException) {
                        val steppedDown = e.refuse.stepDownVersions(handshakeVersions)
                        if (steppedDown != null) {
                            log.warn("Peer refused NodeToNodeV_${e.refuse.failedVersion} decode for pooltool on ${node.name}; retrying with $steppedDown")
                            handshakeVersions = steppedDown
                            retryImmediately = true
                        } else {
                            handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                            log.error("Error monitoring chain for pooltool!", e)
                        }
                        mux?.shutdownGracefully()
                    } catch (e: Throwable) {
                        handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                        log.error("Error monitoring chain for pooltool!", e)
                        mux?.shutdownGracefully()
                    } finally {
                        this@coroutineScope.coroutineContext.cancelChildren()
                    }

                    if (!retryImmediately) {
                        delay(RECONNECT_DELAY_MS)
                    }
                }
            }
        }

        @Suppress("BlockingMethodInNonBlockingContext")
        private suspend fun monitorBlocksRemote(
            host: Host,
            node: Node
        ) {
            coroutineScope {
                val sshClientPool = SSHClientPool.getInstance(host)
                var retry = true
                while (retry) {
                    retry = false
                    var ssh: SSHClient? = null
                    var localPortForwarder: LocalPortForwarder? = null
                    try {
                        ssh = sshClientPool.borrow()
                        val localPort = availableLocalPort()
                        val listen =
                            node.listen.trim().takeUnless { it.isEmpty() || it == "0.0.0.0" || it == "::" } ?: "127.0.0.1"
                        val params = Parameters("127.0.0.1", localPort, listen, node.port)
                        val serverSocket =
                            ServerSocket().apply {
                                reuseAddress = true
                            }
                        serverSocket.bind(java.net.InetSocketAddress(params.localHost, params.localPort))
                        localPortForwarder = ssh.newLocalPortForwarder(params, serverSocket)

                        object : Thread("port forward $localPort") {
                            override fun run() {
                                localPortForwarder.listen()
                            }
                        }.start()

                        monitorBlocksLocal(host, node, localPort)
                    } catch (e: IOException) {
                        log.error("IOException communicating with ${node.name}")
                        retry = true
                    } catch (e: IllegalStateException) {
                        log.error("IllegalStateException communicating with ${node.name}", e)
                        retry = true
                    } catch (e: CancellationException) {
                        log.warn("Monitoring job canceled: ${node.name}")
                    } catch (e: Throwable) {
                        log.error("Fatal error communicating with ${node.name}!", e)
                    } finally {
                        ignoreExceptions {
                            localPortForwarder?.close()
                        }
                        ignoreExceptions {
                            ssh?.let {
                                sshClientPool.recycle(ssh)
                            }
                        }
                    }
                }
            }
        }

        override fun stop(callback: Runnable) = lifecycle.stop(callback)

        override fun stop() = lifecycle.stop()

        /**
         * Find a local available port to bind to for port forwarding.
         */
        private fun availableLocalPort(): Int {
            val random = Random(System.currentTimeMillis())
            while (true) {
                val port = random.nextInt(23000, 65534)
                try {
                    ServerSocket(port).apply { reuseAddress = true }.use {
                        DatagramSocket(port).apply { reuseAddress = true }.use {
                            return port
                        }
                    }
                } catch (_: IOException) {
                }
            }
        }

        companion object {
            const val RECONNECT_DELAY_MS = 5000L
        }
    }
