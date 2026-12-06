package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty

data class BackupRequest(
    @param:JsonProperty("spendingPassword") val spendingPassword: String = "",
) {
    override fun toString(): String = "BackupRequest(spendingPassword='************')"
}
