package com.swiftmako.jormanager.entities

import com.fasterxml.jackson.annotation.JsonIgnore
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.SequenceGenerator
import jakarta.persistence.Table
import jakarta.persistence.Transient

@Entity
@Table(name = "hosts")
data class Host(
    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "hibernate_generator")
    @SequenceGenerator(name = "hibernate_generator", sequenceName = "hibernate_sequence", allocationSize = 1)
    val id: Long? = null,
    @Column(name = "type")
    val type: String, // local, remote
    @Column(name = "cardano_cli_path")
    val cardanoCliPath: String,
    @Column(name = "cardano_node_path")
    val cardanoNodePath: String,
    @Column(name = "hostname")
    val hostname: String,
    @Column(name = "ssh_user")
    val sshUser: String,
    @Column(name = "ssh_port")
    val sshPort: Int = 22,
    @Column(name = "ssh_pem_path")
    val sshPemPath: String = "",
    @Column(name = "node_home_path")
    val nodeHomePath: String,
    @Column(name = "ssh_fingerprint")
    val sshFingerprint: String? = null,
    @Column(name = "ssh_mismatch_fingerprint")
    val sshMismatchFingerprint: String? = null,
    @Column(name = "reachable")
    val reachable: Boolean? = null,
    @Column(name = "os_release")
    val osRelease: String? = null,
    @Column(name = "systemd_active")
    val systemdActive: Boolean? = null,
    @Column(name = "systemd_version")
    val systemdVersion: String? = null,
    @Column(name = "passwordless_sudo")
    val passwordlessSudo: Boolean? = null,
    @Column(name = "cardano_node_version")
    val cardanoNodeVersion: String? = null,
    @Column(name = "cardano_cli_version")
    val cardanoCliVersion: String? = null,
    @Column(name = "node_home_exists")
    val nodeHomeExists: Boolean? = null,
    @Column(name = "ssh_latency_ms")
    val sshLatencyMs: Long? = null,
    @Column(name = "last_checked_at")
    val lastCheckedAt: Long? = null,
    @Column(name = "preflight_error")
    val preflightError: String? = null
) {
    @get:JsonIgnore
    @get:Transient
    val isRemote: Boolean
        get() = this.type == "remote"

    fun dialAddress(bindAddress: String?): String =
        if (isRemote) {
            hostname
        } else {
            bindAddress?.trim()?.takeUnless { it.isEmpty() || it == "0.0.0.0" || it == "::" } ?: "127.0.0.1"
        }
}
