package com.swiftmako.jormanager.model.metadata.pool

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

@JsonInclude(JsonInclude.Include.NON_NULL)
data class Company(
    @param:JsonProperty("name")
    val name: String? = null,
    @param:JsonProperty("addr")
    val addr: String? = null,
    @param:JsonProperty("city")
    val city: String? = null,
    @param:JsonProperty("country")
    val country: String? = null,
    @param:JsonProperty("company_id")
    @get:JsonProperty("company_id")
    val companyId: String? = null,
    @param:JsonProperty("vat_id")
    @get:JsonProperty("vat_id")
    val vatId: String? = null,
)
