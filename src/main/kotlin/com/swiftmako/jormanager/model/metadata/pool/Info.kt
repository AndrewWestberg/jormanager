package com.swiftmako.jormanager.model.metadata.pool

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

@JsonInclude(JsonInclude.Include.NON_NULL)
data class Info(
    @param:JsonProperty("url_png_icon_64x64")
    @get:JsonProperty("url_png_icon_64x64")
    val urlPngIcon64x64: String? = null,
    @param:JsonProperty("url_png_logo")
    @get:JsonProperty("url_png_logo")
    val urlPngLogo: String? = null,
    @param:JsonProperty("location")
    val location: String? = null,
    @param:JsonProperty("social")
    val social: Social? = null,
    @param:JsonProperty("company")
    val company: Company? = null,
    @param:JsonProperty("about")
    val about: About? = null,
    @param:JsonProperty("rss")
    val rss: String? = null,
)
