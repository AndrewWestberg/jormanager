package com.swiftmako.jormanager.nodeclient.protocols.chainsync

import com.google.common.truth.Truth.assertThat
import com.muquit.libsodiumjna.SodiumLibrary
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.model.pooltool.PooltoolResponse
import com.swiftmako.jormanager.model.pooltool.PooltoolStats
import com.swiftmako.jormanager.nodeclient.protocols.fixtures.CatchupFixtures as F
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.services.PooltoolService
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import retrofit2.Response

class ChainSyncProtocolPooltoolTest {
    companion object {
        @JvmStatic
        @BeforeAll
        fun initSodium() {
            listOf(
                "/usr/local/lib/libsodium.so",
                "/usr/lib/x86_64-linux-gnu/libsodium.so",
                "/usr/lib/x86_64-linux-gnu/libsodium.so.23",
            ).firstOrNull { File(it).exists() }?.let(SodiumLibrary::setLibraryPath)
        }
    }

    @Test
    fun `formatPooltoolTimestamp outputs 3-digit UTC milliseconds on whole seconds and subseconds`() {
        val originalLocale = Locale.getDefault()
        val originalTimeZone = TimeZone.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))

            assertThat(ChainSyncProtocol.formatPooltoolTimestamp(0L))
                .isEqualTo("1970-01-01T00:00:00.000Z")
            assertThat(ChainSyncProtocol.formatPooltoolTimestamp(1792281600000L))
                .isEqualTo("2026-10-18T00:00:00.000Z")
            assertThat(ChainSyncProtocol.formatPooltoolTimestamp(1607816824112L))
                .isEqualTo("2020-12-12T23:47:04.112Z")
        } finally {
            Locale.setDefault(originalLocale)
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun `sendBlockToPooltool reports tip block with UTC 3-digit millisecond ISO timestamp`() =
        runBlocking {
            val capturedStats = CompletableFuture<PooltoolStats>()
            val pooltoolService =
                object : PooltoolService {
                    override suspend fun sendStats(pooltoolStats: PooltoolStats): Response<PooltoolResponse> {
                        capturedStats.complete(pooltoolStats)
                        return Response.success(PooltoolResponse(success = true))
                    }
                }
            val host =
                Host(
                    id = 1L,
                    type = "local",
                    cardanoCliPath = "/bin/true",
                    cardanoNodePath = "/bin/true",
                    hostname = "localhost",
                    sshUser = "",
                    sshPort = 22,
                    sshPemPath = "",
                    nodeHomePath = "/tmp",
                    jcliPath = "",
                )
            val sync =
                ChainSyncProtocol(
                    host = host,
                    shelleyGenesisHash = ByteArray(32),
                    chainBlocks = emptyList(),
                    chainRepository = mock(ChainRepository::class.java),
                    isPooltool = true,
                    pooltoolService = pooltoolService,
                    pooltoolApiKey = "test-api-key",
                    poolId = "test-pool-id",
                )
            try {
                val conwayBlock = F.block(6, 2, previous = ByteArray(32) { 0x11 })
                val conwayHash = F.blockHash(conwayBlock)
                kotlinx.coroutines.delay(50)
                muxByteBufferPool.recycle(sync.sendData())
                sync.receiveData(ByteBuffer.wrap(F.intersectFound(F.array(), F.tip(2, conwayHash, 2))))
                muxByteBufferPool.recycle(sync.sendData())
                sync.receiveData(ByteBuffer.wrap(F.rollForward(6, conwayBlock, 2, conwayHash, 2)))

                val stats = capturedStats.get(5, TimeUnit.SECONDS)
                assertThat(stats.apiKey).isEqualTo("test-api-key")
                assertThat(stats.poolId).isEqualTo("test-pool-id")
                assertThat(stats.data.at).matches("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z""")
            } finally {
                sync.shutdown()
            }
        }
}
