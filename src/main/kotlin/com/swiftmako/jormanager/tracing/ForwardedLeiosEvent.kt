package com.swiftmako.jormanager.tracing

sealed interface ForwardedLeiosEvent {
    val namespace: String
    val timestamp: String
    val hostname: String?

    data class EndorserBlockForged(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val rbHash: String?,
        val ebHash: String?,
        val txCount: Long?,
        val ebSize: Long?,
        val txReferencesSize: Long?,
    ) : ForwardedLeiosEvent

    data class CertifyingBlock(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val rbHash: String?,
        val ebHash: String?,
    ) : ForwardedLeiosEvent

    data class CertRbForged(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val rbHash: String?,
        val certifiedEbHash: String,
    ) : ForwardedLeiosEvent

    data class Voted(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val rbHash: String?,
        val ebHash: String?,
        val seat: Long?,
    ) : ForwardedLeiosEvent

    data class NotVoted(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val ebHash: String?,
        val reason: String,
    ) : ForwardedLeiosEvent

    data class VoteStateCertified(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val rbHash: String?,
    ) : ForwardedLeiosEvent

    data class WarningEvent(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val kind: String,
        val slot: Long?,
        val detail: String?,
    ) : ForwardedLeiosEvent
}
