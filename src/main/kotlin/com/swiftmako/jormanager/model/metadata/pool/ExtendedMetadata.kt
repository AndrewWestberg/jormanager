package com.swiftmako.jormanager.model.metadata.pool

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ExtendedMetadata(
    @param:JsonProperty("itn")
    val itn: Itn? = null,
    @param:JsonProperty("info")
    val info: Info? = null,
    @param:JsonProperty("telegram-admin-handle")
    @get:JsonProperty("telegram-admin-handle")
    val telegramAdminHandle: List<String>? = null,
    @param:JsonProperty("my-pool-ids")
    @get:JsonProperty("my-pool-ids")
    val myPoolIds: List<String>? = null,
    @param:JsonProperty("when-satured-then-recommend")
    @get:JsonProperty("when-satured-then-recommend")
    val whenSaturedThenRecommend: List<String>? = null,
    @param:JsonProperty("adapools-verify")
    @get:JsonProperty("adapools-verify")
    val adapoolsVerify: String? = null,
)
