package com.swiftmako.jormanager.monitors

import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.CardanoNodeConfig
import com.swiftmako.jormanager.model.CardanoVersionComparator
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.utils.Blake2b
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
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * Monitors https://book.play.dev.cardano.org/ for updated Cardano environment files
 * (mainnet, preprod, preview) targeting cardano-config v5+ schema configurations.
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
        transactionManager: PlatformTransactionManager?,
    ) : SmartLifecycle,
        CoroutineScope {
        constructor(
            noRedirectRestClientBuilder: RestClient.Builder,
            fileRepository: FileRepository,
            nodeRepository: NodeRepository?,
        ) : this(noRedirectRestClientBuilder, fileRepository, nodeRepository, null)

        constructor(
            noRedirectRestClientBuilder: RestClient.Builder,
            fileRepository: FileRepository,
        ) : this(noRedirectRestClientBuilder, fileRepository, null, null)

        private val transaction = transactionManager?.let(::TransactionTemplate)
        private val log by lazy { LoggerFactory.getLogger("EnvironmentMonitor") }
        private val restClient: RestClient =
            noRedirectRestClientBuilder
                .clone()
                .build()
        private val origin = URI(BASE_URL)
        private val originPort = if (origin.port == -1) 443 else origin.port
        private val prettyMapper: JsonMapper =
            JsonMapper
                .builder()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .build()

        private val isRunning = AtomicBoolean(false)
        private val isSyncing = AtomicBoolean(false)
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
                        syncCatalogNow()
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        log.error("Error fetching environments!", e)
                    }
                    delay(RECONNECT_DELAY_MS)
                }
            }
        }

        fun syncCatalogNow(): Boolean {
            if (!isSyncing.compareAndSet(false, true)) {
                return false
            }
            try {
                log.info("Fetching environments from $BASE_URL...")
                runCatching {
                    val previewFiles = fetchEnvironmentFiles(PREVIEW_PAGE, "preview")
                    persistEnvironmentFiles("preview", previewFiles)
                }.onFailure { log.error("Error syncing preview environment", it) }

                val preprodFiles =
                    runCatching {
                        resolvePreprodFiles().also { persistEnvironmentFiles("preprod", it) }
                    }.onFailure { log.error("Error syncing preprod environment", it) }
                        .getOrElse { loadCachedPreprodFiles() }

                runCatching {
                    val mainnetFiles = resolveMainnetFiles(preprodFiles)
                    persistEnvironmentFiles("mainnet", mainnetFiles)
                }.onFailure { log.error("Error syncing mainnet environment", it) }

                log.info("Fetching environments done.")
                return true
            } finally {
                isSyncing.set(false)
            }
        }

        private fun loadCachedPreprodFiles(): Map<String, String> =
            buildMap {
                fileRepository.findByName("preprod-config.json")?.let { put("config.json", it.content) }
                fileRepository.findByName("preprod-dijkstra-genesis.json")?.let { put("dijkstra-genesis.json", it.content) }
            }

        private fun resolvePreprodFiles(): Map<String, String> {
            val standard = fetchEnvironmentFiles(PREPROD_STANDARD_PAGE, "preprod", allowPreRelease = false)
            val standardVersion =
                standard["config.json"]?.let { runCatching { CardanoNodeConfig.parse(it).schemaVersion }.getOrNull() }
            if (standardVersion != null && standardVersion >= TARGET_SCHEMA_VERSION) {
                return standard
            }
            log.info(
                "Standard preprod config is v${standardVersion ?: "unknown"} (< v$TARGET_SCHEMA_VERSION); " +
                    "using $PREPROD_PRERELEASE_PAGE until standard preprod adopts v$TARGET_SCHEMA_VERSION.",
            )
            return runCatching {
                fetchEnvironmentFiles(PREPROD_PRERELEASE_PAGE, "preprod", allowPreRelease = true).let { pre ->
                    val preConfig =
                        requireNotNull(pre["config.json"]) {
                            "$PREPROD_PRERELEASE_PAGE did not yield a valid config.json"
                        }
                    val preVersion = runCatching { CardanoNodeConfig.parse(preConfig).schemaVersion }.getOrNull()
                    require(preVersion != null && preVersion >= TARGET_SCHEMA_VERSION) {
                        "$PREPROD_PRERELEASE_PAGE config.json is v${preVersion ?: "unknown"}, expected >= v$TARGET_SCHEMA_VERSION"
                    }
                    LinkedHashMap(standard).apply { putAll(pre) }
                }
            }.getOrElse { e ->
                val cached = loadCachedPreprodFiles()
                val cachedVersion =
                    cached["config.json"]?.let { runCatching { CardanoNodeConfig.parse(it).schemaVersion }.getOrNull() }
                if (cachedVersion != null && cachedVersion >= TARGET_SCHEMA_VERSION) {
                    log.warn(
                        "Failed to fetch $PREPROD_PRERELEASE_PAGE (${e.message}); " +
                            "retaining cached v$cachedVersion preprod catalog instead of downgrading to standard v${standardVersion ?: "unknown"}.",
                    )
                    cached
                } else {
                    log.warn("Failed to fetch $PREPROD_PRERELEASE_PAGE; falling back to standard preprod files: ${e.message}")
                    standard
                }
            }
        }

        private fun resolveMainnetFiles(preprodFiles: Map<String, String>): Map<String, String> {
            val rawMainnet = fetchEnvironmentFiles(MAINNET_PAGE, "mainnet", allowPreRelease = false)
            val configContent = rawMainnet["config.json"] ?: return rawMainnet
            val parsed = runCatching { CardanoNodeConfig.parse(configContent) }.getOrNull()
            if (parsed == null || !parsed.isSchemaEnvelope || (parsed.schemaVersion ?: 0) >= TARGET_SCHEMA_VERSION) {
                return rawMainnet
            }

            val existingMainnetDijkstra = rawMainnet["dijkstra-genesis.json"]
            val preprodDijkstra = preprodFiles["dijkstra-genesis.json"]
            val preprodConfig = preprodFiles["config.json"]?.let { runCatching { CardanoNodeConfig.parse(it) }.getOrNull() }
            val dijkstraSource = existingMainnetDijkstra ?: preprodDijkstra
            if (dijkstraSource == null) {
                log.warn("Unable to promote mainnet config to v$TARGET_SCHEMA_VERSION: dijkstra-genesis.json unavailable")
                return rawMainnet
            }

            val actualHash = Blake2b.hash256(dijkstraSource.toByteArray(Charsets.UTF_8)).toHexString().lowercase()
            if (existingMainnetDijkstra == null) {
                val expectedHash = preprodConfig?.dijkstraGenesisHash?.lowercase()
                require(expectedHash != null && actualHash == expectedHash) {
                    "Preprod dijkstra-genesis.json hash mismatch (expected $expectedHash, computed $actualHash)"
                }
            } else if (parsed.dijkstraGenesisHash != null) {
                val expectedHash = parsed.dijkstraGenesisHash.lowercase()
                require(actualHash == expectedHash) {
                    "Mainnet dijkstra-genesis.json hash mismatch (expected $expectedHash, computed $actualHash)"
                }
            }

            val promotedConfig = promoteConfigToV5(configContent, actualHash)
            val merged = LinkedHashMap(rawMainnet)
            merged["config.json"] = promotedConfig
            merged["dijkstra-genesis.json"] = dijkstraSource
            log.info(
                "Promoted mainnet config from v${parsed.schemaVersion ?: "unknown"} to v$TARGET_SCHEMA_VERSION " +
                    "using verified dijkstra-genesis.json ($actualHash).",
            )
            return merged
        }

        internal fun promoteConfigToV5(
            configContent: String,
            dijkstraGenesisHash: String,
        ): String {
            val root = (prettyMapper.readTree(configContent) as ObjectNode).deepCopy()
            root.put("\$schema", V5_SCHEMA_URL)
            root.put("Version", TARGET_SCHEMA_VERSION)
            val currentMin = root.get("MinNodeVersion")?.takeIf { it.isString }?.asString()
            if (!CardanoVersionComparator.isAtLeast(currentMin, V5_MIN_NODE_VERSION)) {
                root.put("MinNodeVersion", V5_MIN_NODE_VERSION)
            }

            val configuration = (root.get("Configuration") as? ObjectNode) ?: root.putObject("Configuration")
            val protocol = (configuration.get("Protocol") as? ObjectNode) ?: configuration.putObject("Protocol")
            protocol.put("DijkstraGenesisFile", "dijkstra-genesis.json")
            protocol.put("DijkstraGenesisHash", dijkstraGenesisHash.lowercase())

            val testing = configuration.get("Testing") as? ObjectNode
            if (testing != null) {
                testing.remove("DijkstraGenesisFile")
                testing.remove("DijkstraGenesisHash")
                if (testing.isEmpty) {
                    configuration.remove("Testing")
                }
            }

            val network = configuration.get("Network") as? ObjectNode
            if (network != null && network.has("TxSubmissionLogicVersion")) {
                val legacyLogic = network.remove("TxSubmissionLogicVersion")
                if (!network.has("TxSubmissionLogic") && legacyLogic != null && legacyLogic.isString) {
                    when (legacyLogic.asString()) {
                        "TxSubmissionLogicV1" -> network.put("TxSubmissionLogic", "V1")
                        "TxSubmissionLogicV2" -> network.putObject("TxSubmissionLogic").putObject("V2")
                    }
                }
            }

            return prettyMapper.writeValueAsString(root) + "\n"
        }

        private fun fetchEnvironmentFiles(
            pagePath: String,
            expectedEnv: String,
            allowPreRelease: Boolean = false,
        ): Map<String, String> {
            val pageUri = origin.resolve(pagePath)
            val html = fetchText(pageUri, pagePath)
            val links =
                Jsoup
                    .parse(html, pageUri.toString())
                    .select("a[href]")
                    .mapNotNull { element ->
                        if (runCatching { URI(element.attr("href")) }.getOrNull()?.rawUserInfo != null) {
                            null
                        } else {
                            element.attr("abs:href")
                        }
                    }

            val resolved = LinkedHashMap<String, URI>()
            links.forEach { url ->
                val (parsed, baseName) = resolveCatalogFileUri(url, expectedEnv, allowPreRelease) ?: return@forEach
                val existing = resolved[baseName]
                if (existing == null ||
                    (allowPreRelease && parsed.path.startsWith("/environments-pre/") && !existing.path.startsWith("/environments-pre/"))
                ) {
                    resolved[baseName] = parsed
                }
            }

            val files = LinkedHashMap<String, String>()
            resolved.forEach { (baseName, uri) ->
                files[baseName] = fetchText(uri, baseName)
            }
            return files
        }

        private fun persistEnvironmentFiles(
            envPrefix: String,
            filesByBaseName: Map<String, String>,
        ) {
            filesByBaseName.forEach { (baseName, remoteContent) ->
                val catalogFileName = "$envPrefix-$baseName"
                upsertCatalogFile(catalogFileName, remoteContent)
            }
        }

        private fun upsertCatalogFile(
            remoteFileName: String,
            remoteContent: String,
        ) {
            val existing = fileRepository.findByName(remoteFileName)
            if (existing == null) {
                fileRepository.save(File(name = remoteFileName, content = remoteContent))
                log.info("Saved: $remoteFileName")
            } else if (existing.content != remoteContent) {
                if (remoteFileName.endsWith("-config.json", ignoreCase = true)) {
                    val existingVersion =
                        runCatching { CardanoNodeConfig.parse(existing.content).schemaVersion }.getOrNull() ?: 0
                    val incomingVersion =
                        runCatching { CardanoNodeConfig.parse(remoteContent).schemaVersion }.getOrNull() ?: 0
                    if (existingVersion >= TARGET_SCHEMA_VERSION && incomingVersion < TARGET_SCHEMA_VERSION) {
                        log.warn(
                            "Refusing to downgrade catalog config $remoteFileName from v$existingVersion to v$incomingVersion",
                        )
                        return
                    }
                }
                val existingId = existing.id
                if (nodeRepository == null || existingId == null) {
                    log.warn("Catalog file $remoteFileName changed; retaining existing node selections")
                } else if (nodeRepository.existsReferencingFileId(existingId)) {
                    val archivedName = "$remoteFileName.$existingId.bak"
                    val writeArchiveAndReplacement = {
                        fileRepository.save(existing.copy(name = archivedName))
                        fileRepository.save(File(name = remoteFileName, content = remoteContent))
                        Unit
                    }
                    if (transaction != null) {
                        transaction.executeWithoutResult { writeArchiveAndReplacement() }
                    } else {
                        writeArchiveAndReplacement()
                    }
                    log.info("Archived referenced catalog file as $archivedName and saved updated $remoteFileName")
                } else {
                    fileRepository.save(existing.copy(content = remoteContent))
                    log.info("Updated unreferenced catalog file: $remoteFileName")
                }
            }
        }

        private fun fetchText(
            uri: URI,
            label: String,
        ): String =
            restClient
                .get()
                .uri(uri)
                .exchange { _, response ->
                    response.use {
                        require(it.statusCode.is2xxSuccessful) { "$label returned HTTP ${it.statusCode.value()}" }
                        it.body.use { stream ->
                            val bytes = stream.readNBytes(MAX_CATALOG_BYTES + 1)
                            require(bytes.size <= MAX_CATALOG_BYTES) {
                                "$label response exceeds maximum size ($MAX_CATALOG_BYTES bytes)"
                            }
                            bytes.toString(Charsets.UTF_8)
                        }
                    }
                }.orEmpty()

        internal fun resolveCatalogFileUri(
            url: String,
            expectedEnv: String? = null,
            allowPreRelease: Boolean = true,
        ): Pair<URI, String>? {
            val parsed = runCatching { URI(url) }.getOrNull() ?: return null
            val parsedPort = if (parsed.port == -1) 443 else parsed.port
            if (parsed.scheme != "https" ||
                parsed.host != origin.host ||
                parsedPort != originPort ||
                parsed.rawUserInfo != null ||
                parsed.rawQuery != null ||
                parsed.rawFragment != null
            ) {
                return null
            }
            val path = parsed.path.orEmpty()
            val remoteFileName = path.substringAfterLast('/')
            if (remoteFileName !in ALLOWED_NODE_FILES) {
                return null
            }
            val matchesEnvPrefix =
                if (expectedEnv != null) {
                    path == "/environments/$expectedEnv/$remoteFileName" ||
                        (allowPreRelease && path == "/environments-pre/$expectedEnv/$remoteFileName")
                } else {
                    path.startsWith("/environments/") || (allowPreRelease && path.startsWith("/environments-pre/"))
                }
            if (!matchesEnvPrefix) {
                return null
            }
            return parsed to remoteFileName
        }

        override fun stop(callback: Runnable) = lifecycle.stop(callback)

        override fun stop() = lifecycle.stop()

        companion object {
            const val RECONNECT_DELAY_MS = 14_400_000L // 4 hours
            const val BASE_URL = "https://book.play.dev.cardano.org/"
            const val MAINNET_PAGE = "env-mainnet.html"
            const val PREPROD_STANDARD_PAGE = "env-preprod.html"
            const val PREPROD_PRERELEASE_PAGE = "adv-preprod.html"
            const val PREVIEW_PAGE = "env-preview.html"
            const val TARGET_SCHEMA_VERSION = 5
            const val MAX_CATALOG_BYTES = 16 * 1024 * 1024
            const val V5_SCHEMA_URL = "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json"
            const val V5_MIN_NODE_VERSION = "12.0.0"

            val ALLOWED_NODE_FILES: Set<String> =
                setOf(
                    "config.json",
                    "byron-genesis.json",
                    "shelley-genesis.json",
                    "alonzo-genesis.json",
                    "conway-genesis.json",
                    "dijkstra-genesis.json",
                    "topology.json",
                    "peer-snapshot.json",
                    "checkpoints.json",
                )
        }
    }
