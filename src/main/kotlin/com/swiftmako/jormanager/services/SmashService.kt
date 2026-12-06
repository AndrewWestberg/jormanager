package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.model.SmashExistsResponse
import com.swiftmako.jormanager.spring.config.Configuration
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient

class SmashService(
    private val restClient: RestClient,
) {
    fun exists(poolId: String): SmashExistsResponse? =
        restClient
            .get()
            .uri("/api/v1/exists/{poolId}", poolId)
            .accept(MediaType.APPLICATION_JSON)
            .retrieve()
            .onStatus({ it.value() == 404 }) { _, _ -> }
            .body(SmashExistsResponse::class.java)

    companion object {
        fun create(
            baseUrl: String,
            restClientBuilder: RestClient.Builder = Configuration.createRestClientBuilder(),
        ): SmashService =
            SmashService(
                restClientBuilder
                    .clone()
                    .baseUrl(baseUrl)
                    .build(),
            )
    }
}
