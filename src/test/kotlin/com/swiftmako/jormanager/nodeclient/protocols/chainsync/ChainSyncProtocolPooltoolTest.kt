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
import org.springframework.http.ResponseEntity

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
                    override fun sendStats(pooltoolStats: PooltoolStats): ResponseEntity<PooltoolResponse> {
                        capturedStats.complete(pooltoolStats)
                        return ResponseEntity.ok(PooltoolResponse(success = true))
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

    @Test
    fun `pooltool mode survives repeated MsgAwaitReply cycles across RollForward and RollBackward at tip`() =
        runBlocking {
            val receivedBlocks = mutableListOf<CompletableFuture<PooltoolStats>>()
            repeat(2) { receivedBlocks += CompletableFuture() }
            var index = 0
            val pooltoolService =
                object : PooltoolService {
                    override fun sendStats(pooltoolStats: PooltoolStats): ResponseEntity<PooltoolResponse> {
                        val current = synchronized(receivedBlocks) { receivedBlocks.getOrNull(index++) }
                        current?.complete(pooltoolStats)
                        return ResponseEntity.ok(PooltoolResponse(success = true))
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
                val block1 = F.block(6, 2, previous = ByteArray(32) { 0x11 })
                val hash1 = F.blockHash(block1)
                val block2 = F.block(6, 3, previous = hash1)
                val hash2 = F.blockHash(block2)

                // Intersect
                muxByteBufferPool.recycle(sync.sendData())
                sync.receiveData(ByteBuffer.wrap(F.intersectFound(F.array(), F.tip(2, hash1, 2))))

                val awaitReplyFrame = F.array(F.integer(MsgAwaitReply.MESSAGE_ID))
                val rollBackwardFrame = F.array(F.integer(MsgRollBackward.MESSAGE_ID), F.point(2, hash1), F.tip(2, hash1, 2))

                // Cycle 1: RequestNext -> MsgAwaitReply -> MsgRollForward (at tip)
                muxByteBufferPool.recycle(sync.sendData())
                sync.receiveData(ByteBuffer.wrap(awaitReplyFrame))
                sync.receiveData(ByteBuffer.wrap(F.rollForward(6, block1, 2, hash1, 2)))

                // Cycle 2: RequestNext -> MsgAwaitReply -> MsgRollBackward (at tip)
                muxByteBufferPool.recycle(sync.sendData())
                sync.receiveData(ByteBuffer.wrap(awaitReplyFrame))
                sync.receiveData(ByteBuffer.wrap(rollBackwardFrame))

                // Cycle 3: RequestNext -> MsgAwaitReply -> MsgRollForward (next tip block)
                muxByteBufferPool.recycle(sync.sendData())
                sync.receiveData(ByteBuffer.wrap(awaitReplyFrame))
                sync.receiveData(ByteBuffer.wrap(F.rollForward(6, block2, 3, hash2, 3)))

                assertThat(receivedBlocks[0].get(5, TimeUnit.SECONDS).data.blockNo).isEqualTo(2L)
                assertThat(receivedBlocks[1].get(5, TimeUnit.SECONDS).data.blockNo).isEqualTo(3L)
            } finally {
                sync.shutdown()
            }
        }
}
