package com.swiftmako.jormanager.model.tx

import com.fasterxml.jackson.annotation.JsonProperty

data class TxSigned(
    @param:JsonProperty("cborHex")
    val cborHex: String,
)
