package com.swiftmako.jormanager.entities

import com.google.common.truth.Truth.assertThat
import jakarta.persistence.PostLoad
import org.junit.jupiter.api.Test

class NodeEntityTest {
    private fun hydrateLikeHibernate(): Node {
        val node = Node::class.java.getDeclaredConstructor().newInstance()
        val persistentValues =
            mapOf(
                "id" to 42L,
                "hostId" to 1L,
                "color" to "#10b981",
                "type" to "core",
                "processorThreads" to 4,
                "name" to "prevp",
                "listen" to "127.0.0.1",
                "port" to 3001,
                "promPort" to 12798,
                "genesisByronFileId" to 1L,
                "genesisShelleyFileId" to 2L,
                "genesisAlonzoFileId" to 3L,
                "genesisConwayFileId" to 4L,
                "configFileId" to 5L,
                "isDefault" to false,
                "kesExpireDate" to "---",
            )
        for ((fieldName, value) in persistentValues) {
            val field = Node::class.java.getDeclaredField(fieldName)
            field.isAccessible = true
            field.set(node, value)
        }
        return node
    }

    @Test
    fun `no-arg JPA constructor initializes transient relays so copy and hashCode never throw NPE`() {
        val node = hydrateLikeHibernate()

        assertThat(node.relays).isEmpty()
        assertThat(node.hashCode()).isNotNull()

        val rotated =
            node.copy(
                kesSKeyId = 100L,
                kesVKeyId = 101L,
                opcertId = 102L,
                kesExpireDate = "Thu Apr 01 14:17:44 UTC 2027",
                kesExpireTimeSec = 1_806_589_064L,
                kesPendingRestart = true,
            )

        assertThat(rotated.relays).isEmpty()
        assertThat(rotated.kesSKeyId).isEqualTo(100L)
        assertThat(rotated.kesPendingRestart).isTrue()
    }

    @Test
    fun `PostLoad restores transient relays even if field was left null`() {
        val node = hydrateLikeHibernate()
        val relaysField = Node::class.java.getDeclaredField("relays")
        relaysField.isAccessible = true
        relaysField.set(node, null)

        val postLoadMethods = Node::class.java.declaredMethods.filter { it.isAnnotationPresent(PostLoad::class.java) }
        assertThat(postLoadMethods).hasSize(1)
        postLoadMethods.single().apply {
            isAccessible = true
            invoke(node)
        }

        assertThat(node.relays).isEmpty()
        assertThat(node.copy(color = "#000000").relays).isEmpty()
    }

    @Test
    fun `primary constructor preserves explicit relays`() {
        val relay = Relay(id = 7L, nodeId = 42L, addr = "relay.example.org", port = 3001)
        val node =
            Node(
                id = 42L,
                hostId = 1L,
                color = "#10b981",
                type = "core",
                processorThreads = 4,
                name = "prevp",
                listen = "127.0.0.1",
                port = 3001,
                promPort = 12798,
                genesisByronFileId = 1L,
                genesisShelleyFileId = 2L,
                genesisAlonzoFileId = 3L,
                genesisConwayFileId = 4L,
                configFileId = 5L,
                isDefault = false,
                relays = listOf(relay),
            )

        assertThat(node.relays).containsExactly(relay)
        assertThat(node.copy(kesPendingRestart = true).relays).containsExactly(relay)
    }
}
