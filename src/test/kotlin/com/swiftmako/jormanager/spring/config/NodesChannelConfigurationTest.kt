package com.swiftmako.jormanager.spring.config

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.entities.Node
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class NodesChannelConfigurationTest {
    @Test
    fun `nodesChannel delivers tryEmit events to active collectors`() =
        runBlocking {
            val channel = Configuration().getNodesBroadcastChannel()
            val received = CompletableDeferred<Node>()
            val collector =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    channel.collect { node ->
                        received.complete(node)
                    }
                }

            try {
                val createdNode =
                    Node(
                        id = 42L,
                        hostId = 1L,
                        type = "relay",
                        color = "#00ff00",
                        name = "relay-new",
                        processorThreads = 2,
                        listen = "0.0.0.0",
                        port = 3001,
                        promPort = 12798,
                        tracingPort = 3002,
                        isDefault = false,
                        genesisByronFileId = 1L,
                        genesisShelleyFileId = 2L,
                        genesisAlonzoFileId = 3L,
                        genesisConwayFileId = 4L,
                        configFileId = 5L,
                        topologyFileId = 6L,
                    )

                assertThat(channel.tryEmit(createdNode)).isTrue()
                val delivered = withTimeout(2_000L) { received.await() }
                assertThat(delivered).isEqualTo(createdNode)
            } finally {
                collector.cancel()
            }
        }
}
