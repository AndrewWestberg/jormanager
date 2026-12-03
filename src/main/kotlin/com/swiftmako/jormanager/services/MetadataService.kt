package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.jackson.JorManagerJackson
import com.swiftmako.jormanager.model.metadata.MetadataPostInfo
import java.io.IOException
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Service
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.client.RestClient

@Service
class MetadataService(
    restClientBuilder: RestClient.Builder,
    postInfoBaseUrl: String,
    uploadBaseUrl: String,
) {
    @Autowired
    constructor(restClientBuilder: RestClient.Builder) : this(
        restClientBuilder = restClientBuilder,
        postInfoBaseUrl = DEFAULT_POST_INFO_BASE_URL,
        uploadBaseUrl = DEFAULT_UPLOAD_BASE_URL,
    )

    private val postInfoClient: RestClient =
        restClientBuilder
            .clone()
            .baseUrl(postInfoBaseUrl)
            .build()

    private val uploadClient: RestClient =
        restClientBuilder
            .clone()
            .baseUrl(uploadBaseUrl)
            .build()

    fun getMetadataPostInfo(): MetadataPostInfo =
        postInfoClient
            .get()
            .uri("/default/generatePutS3Object")
            .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
            .header("x-api-key", API_KEY)
            .retrieve()
            .body(MetadataPostInfo::class.java)
            ?: throw IOException("Empty MetadataPostInfo response")

    fun saveMetadataFile(
        metadataPostInfo: MetadataPostInfo,
        metadataBytes: ByteArray,
    ): ResponseEntity<Void> {
        val multipartBody =
            LinkedMultiValueMap<String, HttpEntity<*>>().apply {
                add("content-type", textPart(MediaType.APPLICATION_JSON_VALUE))
                add("AWSAccessKeyId", textPart(metadataPostInfo.fields.awsAccessKeyId))
                add("key", textPart(metadataPostInfo.fields.key))
                add("policy", textPart(metadataPostInfo.fields.policy))
                add("signature", textPart(metadataPostInfo.fields.signature))
                add("x-amz-security-token", textPart(metadataPostInfo.fields.securityToken))
                add(
                    "file",
                    HttpEntity(
                        object : ByteArrayResource(metadataBytes) {
                            override fun getFilename(): String = metadataPostInfo.fields.key
                        },
                        HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON },
                    ),
                )
            }

        return uploadClient
            .post()
            .uri("/cardanostakehouse.com")
            .contentType(MediaType.MULTIPART_FORM_DATA)
            .body(multipartBody)
            .retrieve()
            .onStatus(HttpStatusCode::isError) { _, _ -> }
            .toBodilessEntity()
    }

    private fun textPart(value: String): HttpEntity<String> =
        HttpEntity(
            value,
            HttpHeaders().apply { contentType = MediaType.TEXT_PLAIN },
        )

    companion object {
        const val DEFAULT_POST_INFO_BASE_URL = "https://1v27dl8wn5.execute-api.us-west-2.amazonaws.com"
        const val DEFAULT_UPLOAD_BASE_URL = "https://s3.us-west-2.amazonaws.com"
        private const val API_KEY = "R4Cw3SNhYt2HUEDaVfv8T9oPgdq32lag9gZUPPu4"

        fun createDefault(
            postInfoBaseUrl: String = DEFAULT_POST_INFO_BASE_URL,
            uploadBaseUrl: String = DEFAULT_UPLOAD_BASE_URL,
        ): MetadataService {
            val builder =
                RestClient
                    .builder()
                    .requestFactory(JdkClientHttpRequestFactory())
                    .configureMessageConverters { converters ->
                        converters.withJsonConverter(JorManagerJackson.createHttpMessageConverter())
                    }
            return MetadataService(builder, postInfoBaseUrl, uploadBaseUrl)
        }
    }
}
