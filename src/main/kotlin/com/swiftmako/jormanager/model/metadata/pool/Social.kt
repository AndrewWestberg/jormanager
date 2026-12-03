package com.swiftmako.jormanager.model.metadata.pool

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty

@JsonInclude(JsonInclude.Include.NON_NULL)
data class Social(
    @param:JsonProperty("twitter_handle")
    @get:JsonProperty("twitter_handle")
    val twitterHandle: String? = null,
    @param:JsonProperty("telegram_handle")
    @get:JsonProperty("telegram_handle")
    val telegramHandle: String? = null,
    @param:JsonProperty("facebook_handle")
    @get:JsonProperty("facebook_handle")
    val facebookHandle: String? = null,
    @param:JsonProperty("youtube_handle")
    @get:JsonProperty("youtube_handle")
    val youtubeHandle: String? = null,
    @param:JsonProperty("twitch_handle")
    @get:JsonProperty("twitch_handle")
    val twitchHandle: String? = null,
    @param:JsonProperty("discord_handle")
    @get:JsonProperty("discord_handle")
    val discordHandle: String? = null,
    @param:JsonProperty("github_handle")
    @get:JsonProperty("github_handle")
    val githubHandle: String? = null,
)
