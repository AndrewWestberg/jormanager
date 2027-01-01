package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.CardanoNodeConfig
import com.swiftmako.jormanager.model.CompanionFilePlan
import com.swiftmako.jormanager.model.NodeConfigApplyRequest
import com.swiftmako.jormanager.model.NodeConfigApplyResponse
import com.swiftmako.jormanager.model.NodeConfigInspectRequest
import com.swiftmako.jormanager.model.NodeConfigInspectResponse
import com.swiftmako.jormanager.model.NodeConfigValidateRequest
import com.swiftmako.jormanager.model.NodeConfigValidateResponse
import com.swiftmako.jormanager.monitors.EnvironmentMonitor
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.GenesisLedgerDecoder
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.utils.Blake2b
import java.security.MessageDigest
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * Inspects, validates online against `$schema`, and safely applies config.json changes
 * (including upgrades and hash-verified companion file deployments) for standalone relay and core nodes.
 */
@Service
class NodeConfigService
    @Autowired
    constructor(
        private val nodeRepository: NodeRepository,
        private val hostRepository: HostRepository,
        private val fileRepository: FileRepository,
        private val walletUtils: WalletUtils,
        private val nodeConfigurationFiles: NodeConfigurationFiles,
        private val schemaValidator: CardanoConfigSchemaValidator,
        private val migrationService: NodeConfigMigrationService,
        private val environmentMonitor: EnvironmentMonitor?,
        @param:Qualifier("configPendingRestartNodeIds")
        private val configPendingRestartNodeIds: MutableSet<Long>,
        transactionManager: PlatformTransactionManager?,
    ) {
        constructor(
            nodeRepository: NodeRepository,
            hostRepository: HostRepository,
            fileRepository: FileRepository,
            walletUtils: WalletUtils,
            nodeConfigurationFiles: NodeConfigurationFiles,
            schemaValidator: CardanoConfigSchemaValidator,
            migrationService: NodeConfigMigrationService,
            environmentMonitor: EnvironmentMonitor?,
            configPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        ) : this(
            nodeRepository = nodeRepository,
            hostRepository = hostRepository,
            fileRepository = fileRepository,
            walletUtils = walletUtils,
            nodeConfigurationFiles = nodeConfigurationFiles,
            schemaValidator = schemaValidator,
            migrationService = migrationService,
            environmentMonitor = environmentMonitor,
            configPendingRestartNodeIds = configPendingRestartNodeIds,
            transactionManager = null,
        )

        private val transaction = transactionManager?.let(::TransactionTemplate)
        private val log by lazy { LoggerFactory.getLogger("NodeConfigService") }
        internal var clock: Clock = Clock.systemUTC()
        internal var connectionFactory: (Host, Node) -> HostConnection = { host, node -> HostConnection(host, node) }

        private val strictMapper: JsonMapper =
            JsonMapper
                .builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .build()
        private val lenientMapper: JsonMapper =
            JsonMapper
                .builder()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .build()
        private val prettyMapper: JsonMapper =
            JsonMapper
                .builder()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .build()
        private val inspectedNetworkIdentities = ConcurrentHashMap<Long, ExpectedNetworkIdentity>()

        fun inspect(request: NodeConfigInspectRequest): NodeConfigInspectResponse {
            UUID.fromString(request.requestId)
            if (request.refreshCatalog) {
                runCatching { environmentMonitor?.syncCatalogNow() }
                    .onFailure { log.warn("Catalog refresh failed during config inspect: ${it.message}") }
            }

            val (node, host, nodeFolder) = resolveStandaloneNodeContext(request.nodeId)
            val connection = connectionFactory(host, node)
            val configPath = "$nodeFolder/config.json"
            require(connection.commandFileExists(configPath)) {
                "Remote config.json not found at $configPath"
            }

            val rawJson = connection.commandReadFile(configPath)
            val sha256 = sha256Hex(rawJson)
            val currentTree =
                (lenientMapper.readTree(rawJson) as? ObjectNode)
                    ?: throw IllegalArgumentException("Remote config.json is not a valid JSON object")
            val currentParsed = CardanoNodeConfig.parse(currentTree)
            val inspectedIdentity = resolveExpectedNetworkHashes(node, onDiskConfig = currentParsed)
            node.id?.let { inspectedNetworkIdentities[it] = inspectedIdentity }

            val liveNodeVersion =
                runCatching {
                    connection
                        .commandArgs(listOf(host.cardanoNodePath, "--version"))
                        .lineSequence()
                        .firstOrNull()
                        ?.trim()
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: host.cardanoNodeVersion

            val allFiles = fileRepository.findAll().toList()
            val lookupParsed =
                currentParsed.copy(
                    byronGenesisHash = currentParsed.byronGenesisHash ?: inspectedIdentity.byronGenesisHash,
                    shelleyGenesisHash = currentParsed.shelleyGenesisHash ?: inspectedIdentity.shelleyGenesisHash,
                )
            val upstreamMatch = migrationService.detectUpstreamMatch(lookupParsed, allFiles)

            val companionFiles =
                if (upstreamMatch != null) {
                    buildCompanionPlans(currentParsed, upstreamMatch, allFiles, connection, nodeFolder)
                } else {
                    emptyList()
                }

            val (upgradeAvailable, upgradeReasons) =
                if (upstreamMatch != null) {
                    migrationService.evaluateUpgradeAvailability(currentParsed, upstreamMatch, companionFiles)
                } else {
                    false to emptyList()
                }

            val validation =
                if (currentParsed.isSchemaEnvelope) {
                    val schemaRes = schemaValidator.validate(currentTree, forceRefreshSchema = request.refreshCatalog)
                    if (!schemaRes.valid) {
                        schemaRes
                    } else {
                        val semanticIssues = validateDraftSemantics(currentTree, currentParsed, inspectedIdentity)
                        val combined = (schemaRes.issues + semanticIssues).distinctBy { Triple(it.path, it.message, it.severity) }
                        SchemaValidationResult(
                            valid = combined.none { it.severity == "error" },
                            schemaUrl = schemaRes.schemaUrl,
                            schemaFetchFailed = schemaRes.schemaFetchFailed,
                            issues = combined,
                        )
                    }
                } else {
                    SchemaValidationResult(
                        valid = false,
                        schemaUrl = null,
                        issues =
                            listOf(
                                SchemaValidationIssue(
                                    path = "/",
                                    message = "Legacy flat config format (not schema-validated). Use Plan Upgrade to migrate to schema v5.",
                                    severity = "warning",
                                ),
                            ),
                    )
                }

            val currentSchemaJson =
                if (currentParsed.isSchemaEnvelope && !validation.schemaFetchFailed) {
                    schemaValidator.getSchemaJson(validation.schemaUrl ?: currentParsed.schemaUrl, forceRefresh = false)
                } else {
                    null
                }

            val migrationPlan =
                if (upstreamMatch != null && upgradeAvailable) {
                    val basePlan = migrationService.planMigration(node, currentTree, upstreamMatch, companionFiles)
                    val targetSchemaJson =
                        if (basePlan.targetSchemaUrl != null && basePlan.targetSchemaUrl == (validation.schemaUrl ?: currentParsed.schemaUrl) && currentSchemaJson != null) {
                            currentSchemaJson
                        } else {
                            schemaValidator.getSchemaJson(
                                basePlan.targetSchemaUrl,
                                forceRefresh = request.refreshCatalog,
                            )
                        }
                    basePlan.copy(targetSchemaJson = targetSchemaJson)
                } else {
                    null
                }

            val promEndpoint = migrationService.extractPrometheusEndpoint(currentTree)
            val tracingEnabled = node.tracingPort != null

            return NodeConfigInspectResponse(
                requestId = request.requestId,
                nodeId = requireNotNull(node.id),
                nodeName = node.name,
                nodeType = node.type,
                hostId = requireNotNull(host.id),
                hostname = host.hostname,
                hostCardanoNodeVersion = liveNodeVersion,
                promPort = promEndpoint?.second ?: node.promPort,
                prometheusListen = promEndpoint?.first ?: "127.0.0.1",
                tracingEnabled = tracingEnabled,
                configPendingRestart = node.id in configPendingRestartNodeIds,
                rawJson = rawJson,
                sha256 = sha256,
                format = currentParsed.format.name,
                schemaUrl = currentParsed.schemaUrl,
                schemaVersion = currentParsed.schemaVersion,
                schemaJson = currentSchemaJson,
                minNodeVersion = currentParsed.minNodeVersion,
                detectedNetwork = upstreamMatch?.networkName,
                upgradeAvailable = upgradeAvailable,
                upgradeReasons = upgradeReasons,
                upstreamCatalogFileId = upstreamMatch?.configFile?.id,
                upstreamCatalogFileName = upstreamMatch?.configFile?.name,
                upstreamSchemaUrl = upstreamMatch?.parsedConfig?.schemaUrl,
                upstreamSchemaVersion = upstreamMatch?.parsedConfig?.schemaVersion,
                upstreamMinNodeVersion = upstreamMatch?.parsedConfig?.minNodeVersion,
                validationValid = validation.valid,
                validationSchemaFetchFailed = validation.schemaFetchFailed,
                validationIssues = validation.issues,
                migrationPlan = migrationPlan,
            )
        }

        fun validate(request: NodeConfigValidateRequest): NodeConfigValidateResponse {
            UUID.fromString(request.requestId)
            val (node, _, _) = resolveStandaloneNodeContext(request.nodeId)
            val tree =
                runCatching { strictMapper.readTree(request.draftJson) as? ObjectNode }.getOrElse { e ->
                    return NodeConfigValidateResponse(
                        requestId = request.requestId,
                        nodeId = request.nodeId,
                        valid = false,
                        issues = listOf(SchemaValidationIssue("/", "Invalid JSON: ${e.message ?: "parse error"}")),
                    )
                }
                    ?: return NodeConfigValidateResponse(
                        requestId = request.requestId,
                        nodeId = request.nodeId,
                        valid = false,
                        issues = listOf(SchemaValidationIssue("/", "config.json must be a JSON object")),
                    )

            val result = schemaValidator.validate(tree, forceRefreshSchema = request.forceRefreshSchema)
            val resolvedSchemaJson =
                if (!result.schemaFetchFailed) {
                    schemaValidator.getSchemaJson(result.schemaUrl, forceRefresh = false)
                } else {
                    null
                }
            if (!result.valid) {
                return NodeConfigValidateResponse(
                    requestId = request.requestId,
                    nodeId = request.nodeId,
                    valid = false,
                    schemaUrl = result.schemaUrl,
                    schemaJson = resolvedSchemaJson,
                    schemaFetchFailed = result.schemaFetchFailed,
                    issues = result.issues,
                )
            }

            val parsedDraft = CardanoNodeConfig.parse(tree)
            val expectedHashes =
                node.id?.let { inspectedNetworkIdentities[it] }
                    ?: resolveExpectedNetworkHashes(node, onDiskConfig = null)
            val semanticIssues = validateDraftSemantics(tree, parsedDraft, expectedHashes)
            if (semanticIssues.isNotEmpty()) {
                val combinedIssues = (result.issues + semanticIssues).distinctBy { Triple(it.path, it.message, it.severity) }
                return NodeConfigValidateResponse(
                    requestId = request.requestId,
                    nodeId = request.nodeId,
                    valid = combinedIssues.none { it.severity == "error" },
                    schemaUrl = result.schemaUrl,
                    schemaJson = resolvedSchemaJson,
                    issues = combinedIssues,
                )
            }

            return NodeConfigValidateResponse(
                requestId = request.requestId,
                nodeId = request.nodeId,
                valid = true,
                schemaUrl = result.schemaUrl,
                schemaJson = resolvedSchemaJson,
                schemaFetchFailed = result.schemaFetchFailed,
                issues = result.issues,
            )
        }

        fun apply(request: NodeConfigApplyRequest): NodeConfigApplyResponse {
            UUID.fromString(request.requestId)
            require(walletUtils.isValidSpendingPassword(request.spendingPassword)) { "Invalid spending password!" }

            val (node, host, nodeFolder) = resolveStandaloneNodeContext(request.nodeId)
            val draftTree =
                (strictMapper.readTree(request.draftJson) as? ObjectNode)
                    ?: throw IllegalArgumentException("Draft config.json must be a valid JSON object")
            val parsedDraft = CardanoNodeConfig.parse(draftTree)
            require(parsedDraft.isSchemaEnvelope) {
                "Modified/upgraded config.json must use the schema-based Configuration envelope format"
            }

            val validation = schemaValidator.validate(draftTree)
            require(validation.valid) {
                val summary = validation.issues.joinToString("; ") { "${it.path}: ${it.message}" }
                "Config failed online schema validation: $summary"
            }

            val connection = connectionFactory(host, node)
            val configPath = "$nodeFolder/config.json"
            require(connection.commandFileExists(configPath)) { "Remote config.json not found at $configPath" }

            val currentContent = connection.commandReadFile(configPath)
            val currentSha = sha256Hex(currentContent)
            require(currentSha.equals(request.expectedCurrentSha256, ignoreCase = true)) {
                "Remote config.json changed on disk since inspection. Reload and review the latest file before saving."
            }

            val currentParsed = runCatching { CardanoNodeConfig.parse(lenientMapper.readTree(currentContent)) }.getOrNull()
            val expectedHashes = resolveExpectedNetworkHashes(node, onDiskConfig = currentParsed)
            node.id?.let { inspectedNetworkIdentities[it] = expectedHashes }
            val semanticIssues = validateDraftSemantics(draftTree, parsedDraft, expectedHashes)
            require(semanticIssues.isEmpty()) {
                semanticIssues.joinToString("; ") { it.message }
            }

            val allFiles = fileRepository.findAll().toList()
            val upstreamMatch = migrationService.detectUpstreamMatch(parsedDraft, allFiles)
            val companionPlans =
                buildCompanionPlansForDraft(parsedDraft, upstreamMatch, allFiles, connection, nodeFolder)

            var updatedDijkstraFileId = node.genesisDijkstraFileId
            companionPlans
                .firstOrNull { plan ->
                    plan.status == "ALREADY_PRESENT_MATCHING" &&
                        plan.catalogFileId != null &&
                        (
                            plan.catalogFileName?.endsWith("-dijkstra-genesis.json", ignoreCase = true) == true ||
                                plan.filename.endsWith("dijkstra-genesis.json")
                        )
                }?.let { matchedDijkstra ->
                    val catalogId = matchedDijkstra.catalogFileId
                    val catalogFile = catalogId?.let { runCatching { fileRepository.findByIdOrNull(it) }.getOrNull() }
                    val expectedHash = matchedDijkstra.expectedHash?.lowercase()
                    val catalogMatches =
                        catalogFile != null &&
                            (
                                expectedHash == null ||
                                    Blake2b
                                        .hash256(catalogFile.content.toByteArray(Charsets.UTF_8))
                                        .toHexString()
                                        .equals(expectedHash, ignoreCase = true)
                            )
                    if (catalogMatches) {
                        updatedDijkstraFileId = catalogId
                    }
                }

            data class PreparedCompanion(
                val plan: CompanionFilePlan,
                val catalogFile: File,
                val destPath: String,
            )
            val preparedCompanions = mutableListOf<PreparedCompanion>()

            if (request.deployCompanionFiles) {
                val missingCompanions = companionPlans.filter { it.status == "MISSING_IN_CATALOG" }
                require(missingCompanions.isEmpty()) {
                    "Required companion file(s) missing from catalog: ${missingCompanions.joinToString(", ") { it.filename }}. Refresh upstream catalog before applying."
                }

                // Resolve and Blake2b-verify ALL companion writes in memory before touching the host
                companionPlans
                    .filter { it.status == "WILL_DEPLOY" || it.status == "WILL_REPLACE" }
                    .forEach { plan ->
                        require(!plan.filename.contains("db-sync", ignoreCase = true)) {
                            "Refusing to deploy db-sync file: ${plan.filename}"
                        }
                        val catalogId =
                            requireNotNull(plan.catalogFileId) {
                                "Required companion file ${plan.filename} is missing from catalog"
                            }
                        val catalogFile =
                            requireNotNull(fileRepository.findByIdOrNull(catalogId)) {
                                "Companion catalog file not found: $catalogId"
                            }
                        if (plan.expectedHash != null) {
                            val computed =
                                Blake2b
                                    .hash256(catalogFile.content.toByteArray(Charsets.UTF_8))
                                    .toHexString()
                                    .lowercase()
                            require(computed == plan.expectedHash.lowercase()) {
                                "Companion file ${plan.filename} hash mismatch (expected ${plan.expectedHash}, computed $computed)"
                            }
                        }
                        preparedCompanions += PreparedCompanion(plan, catalogFile, "$nodeFolder/${plan.filename}")
                    }
            }

            val timestamp = BACKUP_FORMATTER.format(clock.instant())
            val backupPath = "$nodeFolder/config.json.bak.$timestamp"
            connection.commandWriteFile(backupPath, currentContent)
            require(connection.commandFileExists(backupPath)) { "Failed to write timestamped backup at $backupPath" }

            val deployedCompanions = mutableListOf<String>()
            preparedCompanions.forEach { (plan, catalogFile, destPath) ->
                if (plan.status == "WILL_REPLACE" && connection.commandFileExists(destPath)) {
                    val existingCompanion = connection.commandReadFile(destPath)
                    connection.commandWriteFile("$destPath.bak.$timestamp", existingCompanion)
                }
                writeFileAtomically(connection, nodeFolder, plan.filename, catalogFile.content)
                deployedCompanions += plan.filename
                if (plan.catalogFileName?.endsWith("-dijkstra-genesis.json", ignoreCase = true) == true ||
                    plan.filename.endsWith("dijkstra-genesis.json")
                ) {
                    updatedDijkstraFileId = catalogFile.id
                }
            }

            val renderedConfig = prettyMapper.writeValueAsString(draftTree) + "\n"
            val nodeId = requireNotNull(node.id)
            val newSha = writeFileAtomically(connection, nodeFolder, "config.json", renderedConfig)

            val affectedChildIds = mutableListOf<Long>()
            try {
                val persistDbChanges = {
                    val savedFile =
                        fileRepository.save(
                            File(
                                name = "${node.name}-config.json-${clock.millis()}",
                                content = renderedConfig,
                            ),
                        )
                    val savedConfigId = requireNotNull(savedFile.id) { "Failed to persist node config snapshot" }

                    nodeRepository.save(
                        node.copy(
                            configFileId = savedConfigId,
                            genesisDijkstraFileId = updatedDijkstraFileId,
                        ),
                    )

                    if (node.type == "core") {
                        runCatching { nodeRepository.findByParentId(nodeId) }
                            .getOrDefault(emptyList())
                            .filter { !it.isDeleted }
                            .forEach { child ->
                                nodeRepository.save(
                                    child.copy(
                                        configFileId = savedConfigId,
                                        genesisDijkstraFileId = updatedDijkstraFileId,
                                    ),
                                )
                                child.id?.let(affectedChildIds::add)
                            }
                    }
                }
                if (transaction != null) {
                    transaction.executeWithoutResult { persistDbChanges() }
                } else {
                    persistDbChanges()
                }
            } finally {
                // Once config.json has been replaced on disk, always reflect Pending Restart in UI state.
                configPendingRestartNodeIds.add(nodeId)
                affectedChildIds.forEach(configPendingRestartNodeIds::add)
            }

            val companionSuffix =
                if (deployedCompanions.isNotEmpty()) {
                    " Deployed companion files: ${deployedCompanions.joinToString(", ")}."
                } else {
                    ""
                }

            return NodeConfigApplyResponse(
                requestId = request.requestId,
                nodeId = nodeId,
                backupPath = backupPath,
                deployedCompanionFiles = deployedCompanions,
                newSha256 = newSha,
                configPendingRestart = true,
                message = "${node.name} config.json saved atomically (backup: ${backupPath.substringAfterLast('/')}).$companionSuffix Restart node to apply changes.",
            )
        }

        private fun buildCompanionPlans(
            currentParsed: com.swiftmako.jormanager.model.ParsedNodeConfig,
            upstreamMatch: UpstreamCatalogMatch,
            allFiles: List<File>,
            connection: HostConnection,
            nodeFolder: String,
        ): List<CompanionFilePlan> =
            buildCompanionPlansForDraft(
                parsedTarget = upstreamMatch.parsedConfig,
                upstreamMatch = upstreamMatch,
                allFiles = allFiles,
                connection = connection,
                nodeFolder = nodeFolder,
                preferredCurrent = currentParsed,
            )

        private fun buildCompanionPlansForDraft(
            parsedTarget: com.swiftmako.jormanager.model.ParsedNodeConfig,
            upstreamMatch: UpstreamCatalogMatch?,
            allFiles: List<File>,
            connection: HostConnection,
            nodeFolder: String,
            preferredCurrent: com.swiftmako.jormanager.model.ParsedNodeConfig? = null,
        ): List<CompanionFilePlan> {
            val plans = mutableListOf<CompanionFilePlan>()
            val prefix = upstreamMatch?.networkName

            if (parsedTarget.dijkstraGenesisFile != null) {
                val expectedHash = parsedTarget.dijkstraGenesisHash?.lowercase()
                val targetFilename =
                    NodeConfigurationFiles.safeRelativeAssetFilename(preferredCurrent?.dijkstraGenesisFile)
                        ?: NodeConfigurationFiles.safeRelativeAssetFilename(parsedTarget.dijkstraGenesisFile)
                        ?: "dijkstra-genesis.json"
                val catalogFile =
                    prefix?.let { env ->
                        allFiles.firstOrNull { it.name.equals("$env-dijkstra-genesis.json", ignoreCase = true) }
                    }
                plans +=
                    inspectCompanionFile(
                        filename = targetFilename,
                        catalogFile = catalogFile,
                        expectedHash = expectedHash,
                        connection = connection,
                        nodeFolder = nodeFolder,
                        useBlake2b = true,
                    )
            }

            if (parsedTarget.checkpointsFile != null) {
                val expectedHash = parsedTarget.checkpointsFileHash?.lowercase()
                val targetFilename =
                    NodeConfigurationFiles.safeRelativeAssetFilename(preferredCurrent?.checkpointsFile)
                        ?: NodeConfigurationFiles.safeRelativeAssetFilename(parsedTarget.checkpointsFile)
                        ?: "checkpoints.json"
                val catalogFile =
                    prefix?.let { env ->
                        allFiles.firstOrNull { it.name.equals("$env-checkpoints.json", ignoreCase = true) }
                    }
                plans +=
                    inspectCompanionFile(
                        filename = targetFilename,
                        catalogFile = catalogFile,
                        expectedHash = expectedHash,
                        connection = connection,
                        nodeFolder = nodeFolder,
                        useBlake2b = true,
                    )
            }

            return plans
        }

        private fun inspectCompanionFile(
            filename: String,
            catalogFile: File?,
            expectedHash: String?,
            connection: HostConnection,
            nodeFolder: String,
            useBlake2b: Boolean,
        ): CompanionFilePlan {
            val destPath = "$nodeFolder/$filename"
            val exists = connection.commandFileExists(destPath)
            val currentHash =
                if (exists) {
                    val content = connection.commandReadFile(destPath).toByteArray(Charsets.UTF_8)
                    if (useBlake2b) {
                        Blake2b.hash256(content).toHexString().lowercase()
                    } else {
                        sha256Hex(content.toString(Charsets.UTF_8))
                    }
                } else {
                    null
                }

            val catalogHash =
                catalogFile?.let {
                    val bytes = it.content.toByteArray(Charsets.UTF_8)
                    if (useBlake2b) Blake2b.hash256(bytes).toHexString().lowercase() else sha256Hex(it.content)
                }

            val effectiveExpected = expectedHash ?: catalogHash
            val catalogMatchesExpected =
                catalogFile != null &&
                    (expectedHash == null || catalogHash.equals(expectedHash, ignoreCase = true))
            val status =
                when {
                    exists && (effectiveExpected == null || currentHash.equals(effectiveExpected, ignoreCase = true)) ->
                        "ALREADY_PRESENT_MATCHING"
                    !catalogMatchesExpected ->
                        "MISSING_IN_CATALOG"
                    exists ->
                        "WILL_REPLACE"
                    else ->
                        "WILL_DEPLOY"
                }

            return CompanionFilePlan(
                filename = filename,
                catalogFileId = if (catalogMatchesExpected) catalogFile.id else null,
                catalogFileName = catalogFile?.name,
                expectedHash = effectiveExpected,
                currentHash = currentHash,
                status = status,
            )
        }

        private fun writeFileAtomically(
            connection: HostConnection,
            nodeFolder: String,
            filename: String,
            content: String,
        ): String {
            val safeRelative =
                requireNotNull(NodeConfigurationFiles.safeRelativeAssetFilename(filename)) {
                    "Refusing to write unsafe target filename: $filename"
                }
            val expectedHash = sha256Hex(content)
            val parentRel = safeRelative.substringBeforeLast('/', "")
            val baseName = safeRelative.substringAfterLast('/')
            val targetDir = if (parentRel.isEmpty()) nodeFolder else "$nodeFolder/$parentRel"
            val tempPath = "$targetDir/.$baseName.tmp.${UUID.randomUUID()}"
            val finalPath = "$nodeFolder/$safeRelative"
            try {
                if (parentRel.isNotEmpty()) {
                    connection.commandArgs(listOf("mkdir", "-p", targetDir))
                }
                connection.commandWriteFile(tempPath, content)
                val stagedHash = sha256Hex(connection.commandReadFile(tempPath))
                require(stagedHash == expectedHash) {
                    "Staged $safeRelative verification failed before atomic move."
                }
                connection.commandArgs(listOf("mv", "-f", tempPath, finalPath))
                val finalHash = sha256Hex(connection.commandReadFile(finalPath))
                require(finalHash == expectedHash) {
                    "Installed $safeRelative hash mismatch after atomic move."
                }
                return finalHash
            } catch (e: Throwable) {
                try {
                    connection.commandArgs(listOf("rm", "-f", tempPath))
                } catch (_: Throwable) {
                }
                throw e
            }
        }

        private data class ExpectedNetworkIdentity(
            val byronGenesisHash: String?,
            val shelleyGenesisHash: String?,
            val requiresNetworkMagic: String?,
        )

        private fun resolveExpectedNetworkHashes(
            node: Node,
            onDiskConfig: com.swiftmako.jormanager.model.ParsedNodeConfig?,
        ): ExpectedNetworkIdentity {
            var expectedByron = onDiskConfig?.byronGenesisHash?.takeIf { HEX_64_REGEX.matches(it) }
            var expectedShelley = onDiskConfig?.shelleyGenesisHash?.takeIf { HEX_64_REGEX.matches(it) }
            var expectedMagic = onDiskConfig?.requiresNetworkMagic?.takeIf { it in VALID_NETWORK_MAGIC_POLICIES }

            if (expectedByron == null || expectedShelley == null || expectedMagic == null) {
                val dbConfig =
                    runCatching { fileRepository.findByIdOrNull(node.configFileId) }
                        .getOrNull()
                        ?.let { runCatching { CardanoNodeConfig.parse(it.content) }.getOrNull() }
                if (expectedByron == null) {
                    expectedByron = dbConfig?.byronGenesisHash?.takeIf { HEX_64_REGEX.matches(it) }
                }
                if (expectedShelley == null) {
                    expectedShelley = dbConfig?.shelleyGenesisHash?.takeIf { HEX_64_REGEX.matches(it) }
                }
                if (expectedMagic == null) {
                    expectedMagic = dbConfig?.requiresNetworkMagic?.takeIf { it in VALID_NETWORK_MAGIC_POLICIES }
                }
            }

            if (expectedByron == null && node.genesisByronFileId > 0L) {
                expectedByron =
                    runCatching { fileRepository.findByIdOrNull(node.genesisByronFileId) }
                        .getOrNull()
                        ?.let { runCatching { GenesisLedgerDecoder.byronGenesisHash(it.content).lowercase() }.getOrNull() }
            }
            if ((expectedShelley == null || expectedMagic == null) && node.genesisShelleyFileId > 0L) {
                val shelleyFile = runCatching { fileRepository.findByIdOrNull(node.genesisShelleyFileId) }.getOrNull()
                if (shelleyFile != null) {
                    if (expectedShelley == null) {
                        expectedShelley =
                            Blake2b.hash256(shelleyFile.content.toByteArray(Charsets.UTF_8)).toHexString().lowercase()
                    }
                    if (expectedMagic == null) {
                        val networkId =
                            runCatching {
                                lenientMapper
                                    .readTree(shelleyFile.content)
                                    .path("networkId")
                                    .takeIf { it.isString }
                                    ?.asString()
                            }.getOrNull()
                        expectedMagic =
                            when {
                                networkId.equals("Mainnet", ignoreCase = true) -> "RequiresNoMagic"
                                networkId.equals("Testnet", ignoreCase = true) -> "RequiresMagic"
                                else -> null
                            }
                    }
                }
            }

            return ExpectedNetworkIdentity(expectedByron, expectedShelley, expectedMagic)
        }

        private fun validateDraftSemantics(
            draftTree: ObjectNode,
            parsedDraft: com.swiftmako.jormanager.model.ParsedNodeConfig,
            expectedNetworkHashes: ExpectedNetworkIdentity,
        ): List<SchemaValidationIssue> {
            val issues = mutableListOf<SchemaValidationIssue>()

            val fileRefError =
                runCatching {
                    nodeConfigurationFiles.rejectUnsupportedFileReferences(
                        node = draftTree,
                        allowed = NodeConfigurationFiles.ALLOWED_CONFIG_FILE_REFERENCE_KEYS,
                        allowAbsoluteOperatorPaths = true,
                    )
                }.exceptionOrNull()
            if (fileRefError != null) {
                issues.add(SchemaValidationIssue("/", fileRefError.message ?: "Unsupported file reference"))
            }

            val protocolNode = draftTree.path("Configuration").get("Protocol")
            if (protocolNode == null || !protocolNode.isObject) {
                issues.add(
                    SchemaValidationIssue(
                        "/Configuration/Protocol",
                        "Configuration.Protocol is required with genesis file references and hashes",
                    ),
                )
            } else {
                listOf(
                    "ByronGenesisHash" to parsedDraft.byronGenesisHash,
                    "ShelleyGenesisHash" to parsedDraft.shelleyGenesisHash,
                    "AlonzoGenesisHash" to parsedDraft.alonzoGenesisHash,
                    "ConwayGenesisHash" to parsedDraft.conwayGenesisHash,
                ).forEach { (field, hash) ->
                    if (hash == null || !HEX_64_REGEX.matches(hash)) {
                        issues.add(
                            SchemaValidationIssue(
                                "/Configuration/Protocol/$field",
                                "$field is required and must be a 64-character hex Blake2b-256 hash",
                            ),
                        )
                    }
                }
                if (parsedDraft.dijkstraGenesisFile != null) {
                    val dijkstraHash = parsedDraft.dijkstraGenesisHash
                    if (dijkstraHash == null || !HEX_64_REGEX.matches(dijkstraHash)) {
                        issues.add(
                            SchemaValidationIssue(
                                "/Configuration/Protocol/DijkstraGenesisHash",
                                "DijkstraGenesisHash is required when DijkstraGenesisFile is set and must be a 64-character hex hash",
                            ),
                        )
                    }
                }
                parsedDraft.checkpointsFileHash?.let { cpHash ->
                    if (!HEX_64_REGEX.matches(cpHash)) {
                        issues.add(
                            SchemaValidationIssue(
                                "/Configuration/Protocol/CheckpointsFileHash",
                                "CheckpointsFileHash must be a 64-character hex Blake2b-256 hash",
                            ),
                        )
                    }
                }

                val (expectedByron, expectedShelley, expectedMagic) = expectedNetworkHashes
                if (expectedByron != null &&
                    parsedDraft.byronGenesisHash != null &&
                    !parsedDraft.byronGenesisHash.equals(expectedByron, ignoreCase = true)
                ) {
                    issues.add(
                        SchemaValidationIssue(
                            "/Configuration/Protocol/ByronGenesisHash",
                            "ByronGenesisHash does not match this node's network (expected $expectedByron)",
                        ),
                    )
                }
                if (expectedShelley != null &&
                    parsedDraft.shelleyGenesisHash != null &&
                    !parsedDraft.shelleyGenesisHash.equals(expectedShelley, ignoreCase = true)
                ) {
                    issues.add(
                        SchemaValidationIssue(
                            "/Configuration/Protocol/ShelleyGenesisHash",
                            "ShelleyGenesisHash does not match this node's network (expected $expectedShelley)",
                        ),
                    )
                }
                val draftMagic = parsedDraft.requiresNetworkMagic
                if (draftMagic == null || draftMagic !in VALID_NETWORK_MAGIC_POLICIES) {
                    issues.add(
                        SchemaValidationIssue(
                            "/Configuration/Protocol/RequiresNetworkMagic",
                            "RequiresNetworkMagic must be RequiresMagic or RequiresNoMagic",
                        ),
                    )
                } else if (expectedMagic != null && draftMagic != expectedMagic) {
                    issues.add(
                        SchemaValidationIssue(
                            "/Configuration/Protocol/RequiresNetworkMagic",
                            "RequiresNetworkMagic does not match this node's network policy (expected $expectedMagic)",
                        ),
                    )
                }
            }

            listOf(
                "ByronGenesisFile" to parsedDraft.byronGenesisFile,
                "ShelleyGenesisFile" to parsedDraft.shelleyGenesisFile,
                "AlonzoGenesisFile" to parsedDraft.alonzoGenesisFile,
                "ConwayGenesisFile" to parsedDraft.conwayGenesisFile,
                "DijkstraGenesisFile" to parsedDraft.dijkstraGenesisFile,
                "CheckpointsFile" to parsedDraft.checkpointsFile,
            ).forEach { (field, value) ->
                if (value != null && NodeConfigurationFiles.safeRelativeAssetFilename(value) == null) {
                    issues.add(
                        SchemaValidationIssue(
                            "/Configuration/Protocol/$field",
                            "Invalid relative path for $field: '$value'",
                        ),
                    )
                }
            }

            val leiosAgeLimits = draftTree.path("Configuration").path("Leios").path("AnnouncementAgeLimits")
            if (leiosAgeLimits.isObject) {
                val receiveNode = leiosAgeLimits.get("Receive")?.takeIf { it.isNumber }
                val sendNode = leiosAgeLimits.get("Send")?.takeIf { it.isNumber }
                if (receiveNode != null && sendNode != null && receiveNode.decimalValue() <= sendNode.decimalValue()) {
                    issues.add(
                        SchemaValidationIssue(
                            "/Configuration/Leios/AnnouncementAgeLimits/Receive",
                            "Leios AnnouncementAgeLimits.Receive (${receiveNode.decimalValue()}) must exceed Send (${sendNode.decimalValue()})",
                        ),
                    )
                }
            }

            return issues
        }

        private fun resolveStandaloneNodeContext(nodeId: Long): Triple<Node, Host, String> {
            val node = nodeRepository.findByIdOrNull(nodeId) ?: throw IllegalArgumentException("Node not found: $nodeId")
            require(!node.isDeleted) { "Node not found: $nodeId" }
            require(node.hasStandaloneProcess) {
                "Config management is only available for standalone relay and core nodes."
            }
            val host = hostRepository.findByIdOrNull(node.hostId) ?: throw IllegalArgumentException("Host not found: ${node.hostId}")
            val safeHome = host.nodeHomePath.trimEnd('/')
            require(
                SAFE_PATH_REGEX.matches(safeHome) &&
                    !safeHome.startsWith("-") &&
                    !safeHome.split('/').contains(".."),
            ) { "Invalid host node home path" }
            require(
                SAFE_PATH_REGEX.matches(host.cardanoNodePath) &&
                    !host.cardanoNodePath.startsWith("-") &&
                    !host.cardanoNodePath.split('/').contains(".."),
            ) {
                "Invalid host cardano-node path"
            }
            require(SAFE_NODE_NAME_REGEX.matches(node.name)) { "Invalid node name" }
            return Triple(node, host, "$safeHome/${node.name}")
        }

        private fun sha256Hex(content: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(content.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        companion object {
            private val BACKUP_FORMATTER: DateTimeFormatter =
                DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC)
            private val SAFE_PATH_REGEX = Regex("[A-Za-z0-9_./-]+")
            private val SAFE_NODE_NAME_REGEX = Regex("[A-Za-z0-9][A-Za-z0-9_-]*")
            private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")
            private val VALID_NETWORK_MAGIC_POLICIES = setOf("RequiresMagic", "RequiresNoMagic")
        }
    }
