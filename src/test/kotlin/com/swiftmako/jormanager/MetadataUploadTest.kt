package com.swiftmako.jormanager

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.services.MetadataService
import com.swiftmako.jormanager.spring.config.Configuration
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "JORMANAGER_RUN_METADATA_UPLOAD_TEST", matches = "true")
class MetadataUploadTest {
    @Test
    fun testUploadMetadata() =
        runBlocking {
            val client =
                OkHttpClient
                    .Builder()
                    .addNetworkInterceptor(
                        HttpLoggingInterceptor(HttpLoggingInterceptor.Logger.DEFAULT).setLevel(HttpLoggingInterceptor.Level.BODY),
                    ).build()

            val service =
                MetadataService(
                    restClientBuilder = Configuration().getRestClientBuilder(client),
                    postInfoBaseUrl = "https://1v27dl8wn5.execute-api.us-west-2.amazonaws.com",
                    uploadBaseUrl = "https://s3.us-west-2.amazonaws.com",
                )

            val metadataPostInfo = service.getMetadataPostInfo()
            println(metadataPostInfo)

            val file = File("/home/westbam/haskell/bcsh.metadata.json")
            val response = service.saveMetadataFile(metadataPostInfo, file.readBytes())

            assertThat(response.statusCode.is2xxSuccessful).isTrue()
            assertThat(response.statusCode.value()).isEqualTo(204)

            Unit
        }
}
