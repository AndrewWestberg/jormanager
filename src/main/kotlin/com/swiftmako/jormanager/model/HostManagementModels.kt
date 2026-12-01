package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty
import com.swiftmako.jormanager.entities.Host

data class HostDefaultsResponse(
    @param:JsonProperty("localUser") val localUser: String,
)

data class HostPreflightRequest(
    @param:JsonProperty("requestId") val requestId: String = "",
    @param:JsonProperty("hostId") val hostId: Long? = null,
)

data class HostPreflightResult(
    @param:JsonProperty("requestId") val requestId: String,
    @param:JsonProperty("hostId") val hostId: Long? = null,
    @param:JsonProperty("checkedCount") val checkedCount: Int,
    @param:JsonProperty("skippedCount") val skippedCount: Int = 0,
    @param:JsonProperty("message") val message: String,
)

data class HostDeleteRequest(
    @param:JsonProperty("requestId") val requestId: String = "",
    @param:JsonProperty("hostId") val hostId: Long = -1L,
    @param:JsonProperty("spendingPassword") val spendingPassword: String = "",
)

data class HostDeleteResult(
    @param:JsonProperty("requestId") val requestId: String,
    @param:JsonProperty("hostId") val hostId: Long,
    @param:JsonProperty("message") val message: String,
)

data class HostPreflightSnapshot(
    val reachable: Boolean,
    val osRelease: String? = null,
    val systemdActive: Boolean? = null,
    val systemdVersion: String? = null,
    val passwordlessSudo: Boolean? = null,
    val cardanoNodeVersion: String? = null,
    val cardanoCliVersion: String? = null,
    val nodeHomeExists: Boolean? = null,
    val sshLatencyMs: Long? = null,
    val lastCheckedAt: Long,
    val preflightError: String? = null,
    val cliMissingReason: String? = null,
    val nodeMissingReason: String? = null,
) {
    fun applyTo(host: Host): Host =
        host.copy(
            reachable = reachable,
            osRelease = osRelease,
            systemdActive = systemdActive,
            systemdVersion = systemdVersion,
            passwordlessSudo = passwordlessSudo,
            cardanoNodeVersion = cardanoNodeVersion,
            cardanoCliVersion = cardanoCliVersion,
            nodeHomeExists = nodeHomeExists,
            sshLatencyMs = sshLatencyMs,
            lastCheckedAt = lastCheckedAt,
            preflightError = preflightError,
        )
}
