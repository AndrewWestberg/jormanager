package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigInteger

data class StakeAddressInfo(
    @param:JsonProperty("address")
    val address: String,
    @param:JsonProperty("delegation")
    val delegation: String? = null,
    @param:JsonProperty("rewardAccountBalance")
    val rewardAccountBalance: BigInteger = BigInteger.ZERO,
    @param:JsonProperty("stakeRegistrationDeposit")
    @get:JsonProperty("stakeRegistrationDeposit")
    val stakeAddressDeposit: BigInteger? = null,
)
