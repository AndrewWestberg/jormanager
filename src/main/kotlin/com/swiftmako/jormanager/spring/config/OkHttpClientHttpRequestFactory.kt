package com.swiftmako.jormanager.spring.config

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatusCode
import org.springframework.http.client.ClientHttpRequest
import org.springframework.http.client.ClientHttpRequestFactory
import org.springframework.http.client.ClientHttpResponse

class OkHttpClientHttpRequestFactory(
    private val okHttpClient: OkHttpClient,
) : ClientHttpRequestFactory {
    override fun createRequest(
        uri: URI,
        httpMethod: HttpMethod,
    ): ClientHttpRequest = OkHttpClientRequest(okHttpClient, uri, httpMethod)

    private class OkHttpClientRequest(
        private val okHttpClient: OkHttpClient,
        private val uri: URI,
        private val method: HttpMethod,
    ) : ClientHttpRequest {
        private val requestHeaders = HttpHeaders()
        private val attributes = LinkedHashMap<String, Any>()
        private val bodyBuffer = ByteArrayOutputStream()

        override fun getMethod(): HttpMethod = method

        override fun getURI(): URI = uri

        override fun getAttributes(): MutableMap<String, Any> = attributes

        override fun getHeaders(): HttpHeaders = requestHeaders

        override fun getBody(): OutputStream = bodyBuffer

        override fun execute(): ClientHttpResponse {
            val content = bodyBuffer.toByteArray()
            val contentType = requestHeaders.contentType?.toString()?.toMediaTypeOrNull()
            val methodName = method.name()
            val requiresBody =
                methodName == "POST" ||
                    methodName == "PUT" ||
                    methodName == "PATCH" ||
                    methodName == "PROPPATCH" ||
                    methodName == "REPORT"
            val requestBody =
                if (content.isNotEmpty() || requiresBody) {
                    content.toRequestBody(contentType)
                } else {
                    null
                }
            val builder =
                Request
                    .Builder()
                    .url(uri.toURL())
                    .method(methodName, requestBody)
            requestHeaders.forEach { name, values ->
                if (!name.equals(HttpHeaders.CONTENT_TYPE, ignoreCase = true) &&
                    !name.equals(HttpHeaders.CONTENT_LENGTH, ignoreCase = true)
                ) {
                    values.forEach { value -> builder.addHeader(name, value) }
                }
            }
            val response = okHttpClient.newCall(builder.build()).execute()
            return OkHttpClientResponse(response)
        }
    }

    private class OkHttpClientResponse(
        private val response: Response,
    ) : ClientHttpResponse {
        private val responseHeaders: HttpHeaders by lazy {
            HttpHeaders().apply {
                response.headers.toMultimap().forEach { (name, values) ->
                    put(name, values)
                }
            }
        }

        override fun getStatusCode(): HttpStatusCode = HttpStatusCode.valueOf(response.code)

        override fun getStatusText(): String = response.message

        override fun getHeaders(): HttpHeaders = responseHeaders

        override fun getBody(): InputStream = response.body.byteStream()

        override fun close() {
            response.close()
        }
    }
}
