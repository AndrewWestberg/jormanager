package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.model.pooltool.PooltoolResponse
import com.swiftmako.jormanager.model.pooltool.PooltoolStats
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.client.RestClient

interface PooltoolService {
    fun sendStats(pooltoolStats: PooltoolStats): ResponseEntity<PooltoolResponse>
}

class RestClientPooltoolService(
    private val restClient: RestClient,
) : PooltoolService {
    override fun sendStats(pooltoolStats: PooltoolStats): ResponseEntity<PooltoolResponse> =
        restClient
            .post()
            .uri("/v1/sendstats")
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON)
            .body(pooltoolStats)
            .retrieve()
            .onStatus(HttpStatusCode::isError) { _, _ -> }
            .toEntity(PooltoolResponse::class.java)
}
