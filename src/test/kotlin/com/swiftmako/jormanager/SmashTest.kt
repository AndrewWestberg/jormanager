package com.swiftmako.jormanager

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.services.SmashService
import com.swiftmako.jormanager.spring.config.Configuration
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "JORMANAGER_RUN_SMASH_TESTS", matches = "true")
class SmashTest {
    private val configuration = Configuration()

    private fun createService(baseUrl: String): SmashService {
        val client =
            OkHttpClient
                .Builder()
                .addNetworkInterceptor(
                    HttpLoggingInterceptor(HttpLoggingInterceptor.Logger.DEFAULT).setLevel(HttpLoggingInterceptor.Level.BODY),
                ).build()
        return SmashService.create(baseUrl, configuration.getRestClientBuilder(client))
    }

    @Test
    fun testSmashMainnetSuccess() =
        runBlocking {
            val service = createService("https://smash.cardano-mainnet.iohk.io")

            val response = service.exists("00beef68425d90f50c8e2102476a0f42ec850836e9affd601ecf7804")

            assertThat(response).isNotNull()
            assertThat(response?.code).isEmpty()
            assertThat(response?.poolId).isEqualTo("00beef68425d90f50c8e2102476a0f42ec850836e9affd601ecf7804")
            assertThat(response?.poolExists()).isTrue()

            Unit
        }

    @Test
    fun testSmashMainnetFailure() =
        runBlocking {
            val service = createService("https://smash.cardano-mainnet.iohk.io")

            val response = service.exists("806283dc3ea85e17613961737637013b7eada1afbabba9a794ed325c")

            assertThat(response).isNotNull()
            assertThat(response?.code).isEqualTo("RecordDoesNotExist")
            assertThat(response?.poolId).isEmpty()
            assertThat(response?.poolExists()).isFalse()

            Unit
        }

    @Test
    fun testSmashPreprodSuccess() =
        runBlocking {
            val service = createService("https://preprod-smash.world.dev.cardano.org")

            val response = service.exists("fa1a5e1e70bc2fa7f60080b214f7bf5ab14c51da4b307a1a792c1714") // ppp

            assertThat(response).isNotNull()
            assertThat(response?.code).isEmpty()
            assertThat(response?.poolId).isEqualTo("fa1a5e1e70bc2fa7f60080b214f7bf5ab14c51da4b307a1a792c1714")
            assertThat(response?.poolExists()).isTrue()

            Unit
        }

    @Test
    fun testSmashPreprodFailure() =
        runBlocking {
            val service = createService("https://preprod-smash.world.dev.cardano.org")

            val response = service.exists("806283dc3ea85e17613961737637013b7eada1afbabba9a794ed325c")

            assertThat(response).isNotNull()
            assertThat(response?.code).isEqualTo("RecordDoesNotExist")
            assertThat(response?.poolId).isEmpty()
            assertThat(response?.poolExists()).isFalse()

            Unit
        }
}
