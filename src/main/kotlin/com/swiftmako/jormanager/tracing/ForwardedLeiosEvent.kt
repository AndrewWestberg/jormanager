package com.swiftmako.jormanager.tracing

sealed interface ForwardedLeiosEvent {
    val namespace: String
    val timestamp: String
    val hostname: String?

    data class BlockForged(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val ebHash: String?,
        val ebSize: Long?,
        val closureSize: Long?,
    ) : ForwardedLeiosEvent

    data class BlockAnnounced(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val rbHash: String?,
        val ebHash: String?,
    ) : ForwardedLeiosEvent

    data class Voted(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val rbHash: String?,
        val ebHash: String?,
        val voterId: String?,
        val weight: Long?,
    ) : ForwardedLeiosEvent

    data class NotVoted(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val ebHash: String?,
        val reason: String,
    ) : ForwardedLeiosEvent

    data class BlockCertified(
        override val namespace: String,
        override val timestamp: String,
        override val hostname: String?,
        val slot: Long?,
        val rbHash: String?,
        val certifiedEbHash: String?,
        val announcedEbHash: String?,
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
