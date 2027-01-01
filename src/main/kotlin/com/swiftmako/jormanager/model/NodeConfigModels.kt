package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty
import com.swiftmako.jormanager.services.SchemaValidationIssue

data class NodeConfigInspectRequest(
    @param:JsonProperty("requestId") val requestId: String,
    @param:JsonProperty("nodeId") val nodeId: Long,
    @param:JsonProperty("refreshCatalog") val refreshCatalog: Boolean = false,
)

data class NodeConfigValidateRequest(
    @param:JsonProperty("requestId") val requestId: String,
    @param:JsonProperty("nodeId") val nodeId: Long,
    @param:JsonProperty("draftJson") val draftJson: String,
    @param:JsonProperty("forceRefreshSchema") val forceRefreshSchema: Boolean = false,
)

data class NodeConfigApplyRequest(
    @param:JsonProperty("requestId") val requestId: String,
    @param:JsonProperty("nodeId") val nodeId: Long,
    @param:JsonProperty("spendingPassword") val spendingPassword: String,
    @param:JsonProperty("expectedCurrentSha256") val expectedCurrentSha256: String,
    @param:JsonProperty("draftJson") val draftJson: String,
    @param:JsonProperty("deployCompanionFiles") val deployCompanionFiles: Boolean = true,
    @param:JsonProperty("targetCatalogFileId") val targetCatalogFileId: Long? = null,
) {
    override fun toString(): String = "NodeConfigApplyRequest(requestId=$requestId, nodeId=$nodeId, deployCompanionFiles=$deployCompanionFiles, credentials=[REDACTED])"
}

data class NodeConfigMigrationItem(
    val id: String,
    val sourcePath: String? = null,
    val targetPath: String? = null,
    val oldValue: String? = null,
    val newValue: String? = null,
    val description: String,
)

data class UnresolvedMigrationItem(
    val id: String,
    val sourcePath: String,
    val valueJson: String,
    val reason: String,
    val suggestedTargetPaths: List<String> = emptyList(),
)

data class CompanionFilePlan(
    val filename: String,
    val catalogFileId: Long? = null,
    val catalogFileName: String? = null,
    val expectedHash: String? = null,
    val currentHash: String? = null,
    val status: String, // ALREADY_PRESENT_MATCHING, WILL_DEPLOY, WILL_REPLACE, MISSING_IN_CATALOG
)

data class ConfigMigrationPlan(
    val proposedJson: String,
    val targetCatalogFileId: Long,
    val targetCatalogFileName: String,
    val targetSchemaUrl: String? = null,
    val targetSchemaVersion: Int? = null,
    val targetMinNodeVersion: String? = null,
    val targetSchemaJson: String? = null,
    val managedSettings: List<NodeConfigMigrationItem> = emptyList(),
    val preservedCustomizations: List<NodeConfigMigrationItem> = emptyList(),
    val upstreamUpdates: List<NodeConfigMigrationItem> = emptyList(),
    val droppedObsoleteKeys: List<NodeConfigMigrationItem> = emptyList(),
    val unresolvedItems: List<UnresolvedMigrationItem> = emptyList(),
    val companionFiles: List<CompanionFilePlan> = emptyList(),
)

data class NodeConfigInspectResponse(
    val requestId: String,
    val nodeId: Long,
    val nodeName: String,
    val nodeType: String,
    val hostId: Long,
    val hostname: String,
    val hostCardanoNodeVersion: String? = null,
    val promPort: Int,
    val prometheusListen: String,
    val tracingEnabled: Boolean,
    val configPendingRestart: Boolean,
    val rawJson: String,
    val sha256: String,
    val format: String,
    val schemaUrl: String? = null,
    val schemaVersion: Int? = null,
    val schemaJson: String? = null,
    val minNodeVersion: String? = null,
    val detectedNetwork: String? = null,
    val upgradeAvailable: Boolean,
    val upgradeReasons: List<String> = emptyList(),
    val upstreamCatalogFileId: Long? = null,
    val upstreamCatalogFileName: String? = null,
    val upstreamSchemaUrl: String? = null,
    val upstreamSchemaVersion: Int? = null,
    val upstreamMinNodeVersion: String? = null,
    val validationValid: Boolean,
    val validationSchemaFetchFailed: Boolean = false,
    val validationIssues: List<SchemaValidationIssue> = emptyList(),
    val migrationPlan: ConfigMigrationPlan? = null,
)

data class NodeConfigValidateResponse(
    val requestId: String,
    val nodeId: Long,
    val valid: Boolean,
    val schemaUrl: String? = null,
    val schemaJson: String? = null,
    val schemaFetchFailed: Boolean = false,
    val issues: List<SchemaValidationIssue> = emptyList(),
)

data class NodeConfigApplyResponse(
    val requestId: String,
    val nodeId: Long,
    val backupPath: String,
    val deployedCompanionFiles: List<String> = emptyList(),
    val newSha256: String,
    val configPendingRestart: Boolean = true,
    val message: String,
)
