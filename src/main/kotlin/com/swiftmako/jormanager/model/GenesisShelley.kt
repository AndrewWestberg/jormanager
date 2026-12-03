package com.swiftmako.jormanager.model

import java.math.BigDecimal

data class GenesisShelley(
    val activeSlotsCoeff: BigDecimal,
    val networkId: String,
    val networkMagic: Long? = null,
    val slotLength: Long,
    val epochLength: Long,
    val slotsPerKESPeriod: Long,
    val systemStart: String,
    val maxKESEvolutions: Long,
)
