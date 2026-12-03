package com.swiftmako.jormanager.model

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigInteger

data class ToAccount(
    @param:JsonProperty("currency")
    val currency: String,
    @param:JsonProperty("account")
    val account: Long,
    @param:JsonProperty("address")
    val address: String,
    @param:JsonProperty("amount")
    val amount: BigInteger?,
    @param:JsonProperty("percent")
    val percent: Int?,
    @param:JsonProperty("tokenFee")
    val tokenFee: BigInteger,
) {
    @get:JsonIgnore
    val isAddress by lazy { account < 0 && address.isNotBlank() }
}
