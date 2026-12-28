package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.data.repository.findByIdOrNull

object LeiosObserverResolver {
    private val log = KotlinLogging.logger("LeiosObserverResolver")

    data class ResolvedObserver(
        val observer: Node,
        val host: Host,
        val evidence: CardanoRepository.EraEvidence?,
    )

    fun validCurrentEvidence(
        candidate: Node,
        candidateHost: Host,
        network: String,
        eras: CardanoRepository,
    ): CardanoRepository.EraEvidence? {
        if (candidate.isDeleted || candidate.type == "pool" || eras.networkKey(candidate) != network) return null
        val evidence = eras.evidence(candidate)
        return evidence.takeIf {
            it.freshness == "current" &&
                it.networkKey == network &&
                it.source == "host:${candidateHost.id}/node:${candidate.id}"
        }
    }

    fun resolve(
        primaryObserver: Node,
        primaryHost: Host,
        network: String,
        nodes: NodeRepository,
        hosts: HostRepository,
        eras: CardanoRepository,
        reestablishPreferDefault: Boolean = false,
    ): ResolvedObserver {
        val primaryEvidence = validCurrentEvidence(primaryObserver, primaryHost, network, eras)
        if (primaryEvidence != null) {
            return ResolvedObserver(primaryObserver, primaryHost, primaryEvidence)
        }
        val defaultObserver =
            nodes
                .findDefault()
                ?.takeIf { !it.isDeleted && it.type != "pool" && it.id != primaryObserver.id && eras.networkKey(it) == network }
        val defaultHost =
            defaultObserver?.let {
                if (it.hostId == primaryHost.id) primaryHost else hosts.findByIdOrNull(it.hostId)
            }
        if (defaultObserver != null && defaultHost != null) {
            val defaultEvidence = validCurrentEvidence(defaultObserver, defaultHost, network, eras)
            if (defaultEvidence != null) {
                return ResolvedObserver(defaultObserver, defaultHost, defaultEvidence)
            }
        }
        val (reestablishNode, reestablishHost) =
            if (reestablishPreferDefault && defaultObserver != null && defaultHost != null) {
                defaultObserver to defaultHost
            } else {
                primaryObserver to primaryHost
            }
        if (!reestablishNode.isDeleted && reestablishNode.type != "pool" && eras.networkKey(reestablishNode) == network) {
            try {
                eras.reestablishTarget(reestablishHost, reestablishNode)
            } catch (e: Exception) {
                log.warn(e) { "Unable to reestablish era evidence for observer node ${reestablishNode.id} on host ${reestablishHost.id}" }
            }
            return ResolvedObserver(
                reestablishNode,
                reestablishHost,
                validCurrentEvidence(reestablishNode, reestablishHost, network, eras),
            )
        }
        return ResolvedObserver(primaryObserver, primaryHost, null)
    }
}
