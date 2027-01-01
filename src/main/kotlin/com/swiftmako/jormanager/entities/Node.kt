package com.swiftmako.jormanager.entities

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.PostLoad
import jakarta.persistence.SequenceGenerator
import jakarta.persistence.Table
import jakarta.persistence.Transient
import java.math.BigInteger

@Entity
@Table(name = "nodes")
data class Node(
    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "hibernate_generator")
    @SequenceGenerator(name = "hibernate_generator", sequenceName = "hibernate_sequence", allocationSize = 1)
    val id: Long? = null,
    @Column(name = "host_id")
    val hostId: Long,
    @Column(name = "parent_id")
    val parentId: Long? = null,
    @Column(name = "color")
    val color: String, // the color of the node for charts/graphs
    @Column(name = "type")
    val type: String, // relay, core
    @Column(name = "processor_threads")
    val processorThreads: Int,
    @Column(name = "name")
    val name: String, // ticker
    @Column(name = "listen")
    val listen: String, // 127.0.0.1, 0.0.0.0
    @Column(name = "port")
    val port: Int,
    @Column(name = "prom_port")
    val promPort: Int,
    @Column(name = "tracing_host")
    val tracingHost: String? = null,
    @Column(name = "genesis_byron_file_id")
    val genesisByronFileId: Long,
    @Column(name = "genesis_shelley_file_id")
    val genesisShelleyFileId: Long,
    @Column(name = "genesis_alonzo_file_id")
    val genesisAlonzoFileId: Long,
    @Column(name = "genesis_conway_file_id")
    val genesisConwayFileId: Long,
    @Column(name = "config_file_id")
    val configFileId: Long,
    @Column(name = "pool_id")
    val poolId: String? = null,
    @Column(name = "pool_pledge")
    val poolPledge: BigInteger? = null,
    @Column(name = "pool_cost")
    val poolCost: BigInteger? = null,
    @Column(name = "pool_margin")
    val poolMargin: String? = null,
    @Column(name = "is_default")
    val isDefault: Boolean,
    @Column(name = "owner_staking_account_id")
    val ownerStakingAccountId: Long = -1,
    @Column(name = "rewards_staking_account_id")
    val rewardsStakingAccountId: Long = -1,
    @Column(name = "core_skey_id")
    val coreSKeyId: Long = -1,
    @Column(name = "core_vkey_id")
    val coreVKeyId: Long = -1,
    @Column(name = "core_counter_id")
    val coreCounterId: Long = -1,
    @Column(name = "vrf_skey_id")
    val vrfSKeyId: Long = -1,
    @Column(name = "vrf_vkey_id")
    val vrfVKeyId: Long = -1,
    @Column(name = "kes_skey_id")
    val kesSKeyId: Long = -1,
    @Column(name = "kes_vkey_id")
    val kesVKeyId: Long = -1,
    @Column(name = "kes_expire_time_sec")
    val kesExpireTimeSec: Long = -1,
    @Column(name = "kes_expire_date")
    val kesExpireDate: String = "---",
    @Column(name = "opcert_id")
    val opcertId: Long = -1,
    @Column(name = "itn_private_key_id")
    val itnPrivateKeyId: Long = -1,
    @Column(name = "itn_public_key_id")
    val itnPublicKeyId: Long = -1,
    @Column(name = "metadata_url")
    val metadataUrl: String? = null,
    @Column(name = "extended_metadata_url")
    val extendedMetadataUrl: String? = null,
    @Column(name = "deleted")
    val isDeleted: Boolean = false,
    @Column(name = "tracing_port")
    val tracingPort: Int? = null,
    @Column(name = "genesis_dijkstra_file_id")
    val genesisDijkstraFileId: Long? = null,
    @Column(name = "topology_file_id")
    val topologyFileId: Long? = null,
    @Column(name = "peer_snapshot_file_id")
    val peerSnapshotFileId: Long? = null,
    @Column(name = "public_address")
    val publicAddress: String? = null,
    @Column(name = "public_port")
    val publicPort: Int? = null,
    @Column(name = "network_key_discriminator")
    @get:JsonIgnore
    val networkKeyDiscriminator: String? = null,
    @Transient
    @get:JsonProperty("relays")
    var relays: List<Relay> = emptyList(),
    @Transient
    @get:JsonProperty("kesPendingRestart")
    val kesPendingRestart: Boolean = false,
    @Transient
    @get:JsonProperty("topologyPendingReload")
    val topologyPendingReload: Boolean = false,
    @Transient
    @get:JsonProperty("leiosPendingRestart")
    val leiosPendingRestart: Boolean = false,
    @Transient
    @get:JsonProperty("configPendingRestart")
    val configPendingRestart: Boolean = false,
    @Transient
    @get:JsonProperty("leiosKeyStatus")
    val leiosKeyStatus: String? = null,
    @Transient
    @get:JsonProperty("scheduledRetirementEpoch")
    val scheduledRetirementEpoch: Long? = null,
) {
    init {
        ensureTransientDefaults()
    }

    @PostLoad
    private fun ensureTransientDefaults() {
        // Hibernate's synthetic no-arg constructor does not apply primary-constructor defaults
        // and skips @Transient fields during hydration, leaving reference fields null unless initialized here.
        if ((relays as Any?) == null) {
            relays = emptyList()
        }
    }

    @get:JsonIgnore
    @get:Transient
    val hasStandaloneProcess: Boolean
        get() = !isDeleted && type in STANDALONE_PROCESS_TYPES

    companion object {
        private val STANDALONE_PROCESS_TYPES = setOf("relay", "core")

        val OBSERVER_PRIORITY: Comparator<Node> =
            compareByDescending<Node> { it.isDefault }
                .thenBy { it.type != "relay" }
                .thenBy { it.id ?: Long.MAX_VALUE }
    }
}
