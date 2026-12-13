package com.swiftmako.jormanager.monitors

import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jsoup.Jsoup
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Scope
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient

/**
 * Monitors https://hydra.iohk.io/job/Cardano/cardano-node/cardano-deployment/latest-finished/download/1/index.html
 * for new or updated environment files.
 */
@Component("environmentMonitor")
@Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
@Lazy(false)
class EnvironmentMonitor
    @Autowired
    constructor(
        @Qualifier("noRedirectRestClientBuilder")
        noRedirectRestClientBuilder: RestClient.Builder,
        private val fileRepository: FileRepository,
        private val nodeRepository: NodeRepository?,
    ) : SmartLifecycle,
        CoroutineScope {
        constructor(
            noRedirectRestClientBuilder: RestClient.Builder,
            fileRepository: FileRepository,
        ) : this(noRedirectRestClientBuilder, fileRepository, null)

        private val log by lazy { LoggerFactory.getLogger("EnvironmentMonitor") }
        private val restClient: RestClient =
            noRedirectRestClientBuilder
                .clone()
                .build()
        private val origin = URI(URL)
        private val originPort = if (origin.port == -1) 443 else origin.port

        private val isRunning = AtomicBoolean(false)
        private val lifecycle =
            CoroutineMonitorLifecycle(
                monitorName = "EnvironmentMonitor",
                onStop = { isRunning.set(false) },
            )

        override val coroutineContext: CoroutineContext
            get() = lifecycle.coroutineContext

        override fun isAutoStartup(): Boolean = lifecycle.isAutoStartup()

        override fun isRunning(): Boolean = lifecycle.isRunning()

        override fun start() {
            log.info("Starting EnvironmentMonitor...")
            launch {
                isRunning.set(true)
                while (isRunning.get()) {
                    try {
                        log.info("Fetching environments...")
                        val index =
                            restClient
                                .get()
                                .uri(origin)
                                .exchange { _, response ->
                                    response.use {
                                        require(it.statusCode.is2xxSuccessful) { "Catalog returned HTTP ${it.statusCode.value()}" }
                                        it.body.use { stream -> stream.bufferedReader(Charsets.UTF_8).readText() }
                                    }
                                }.orEmpty()
                        val links =
                            Jsoup
                                .parse(index, URL)
                                .select("a[href]")
                                .mapNotNull { element ->
                                    if (runCatching { URI(element.attr("href")) }.getOrNull()?.rawUserInfo != null) {
                                        null
                                    } else {
                                        element.attr("abs:href")
                                    }
                                }
                        links.forEach { url ->
                            val (parsed, remoteFileName) = resolveCatalogFileUri(url) ?: return@forEach
                            val remoteContent =
                                restClient
                                    .get()
                                    .uri(parsed)
                                    .exchange { _, response ->
                                        response.use {
                                            require(it.statusCode.is2xxSuccessful) { "$remoteFileName returned HTTP ${it.statusCode.value()}" }
                                            it.body.use { stream -> stream.bufferedReader(Charsets.UTF_8).readText() }
                                        }
                                    }.orEmpty()
                            val existing = fileRepository.findByName(remoteFileName)
                            if (existing == null) {
                                fileRepository.save(File(name = remoteFileName, content = remoteContent))
                                log.info("Saved: $remoteFileName")
                            } else if (existing.content != remoteContent) {
                                val existingId = existing.id
                                if (nodeRepository == null || existingId == null) {
                                    log.warn("Catalog file $remoteFileName changed; retaining existing node selections")
                                } else if (nodeRepository.existsReferencingFileId(existingId)) {
                                    val archivedName = "$remoteFileName.$existingId.bak"
                                    fileRepository.save(existing.copy(name = archivedName))
                                    fileRepository.save(File(name = remoteFileName, content = remoteContent))
                                    log.info("Archived referenced catalog file as $archivedName and saved updated $remoteFileName")
                                } else {
                                    fileRepository.save(existing.copy(content = remoteContent))
                                    log.info("Updated unreferenced catalog file: $remoteFileName")
                                }
                            }
                        }
                        log.info("Fetching environments done.")
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        log.error("Error fetching environments!", e)
                    }
                    delay(RECONNECT_DELAY_MS)
                }
            }
        }

        internal fun resolveCatalogFileUri(url: String): Pair<URI, String>? {
            val parsed = runCatching { URI(url) }.getOrNull() ?: return null
            val parsedPort = if (parsed.port == -1) 443 else parsed.port
            if (parsed.scheme != "https" ||
                parsed.host != origin.host ||
                parsedPort != originPort ||
                parsed.rawUserInfo != null ||
                parsed.rawFragment != null
            ) {
                return null
            }
            val remoteFileName = parsed.path?.substringAfterLast('/').orEmpty()
            if (remoteFileName.isEmpty()) {
                return null
            }
            return parsed to remoteFileName
        }

        override fun stop(callback: Runnable) = lifecycle.stop(callback)

        override fun stop() = lifecycle.stop()

        companion object {
            const val RECONNECT_DELAY_MS = 14_400_000L // 4 hours

            // const val URL = "https://hydra.iohk.io/job/Cardano/cardano-node/cardano-deployment/latest-finished/download/1/index.html"
            const val URL = "https://bluecheesestakehouse.com/jormanager/index.html"
        }
    }
