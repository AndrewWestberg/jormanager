package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.WalletEntry
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.pooltool.Data
import com.swiftmako.jormanager.model.pooltool.PooltoolStats
import com.sun.net.httpserver.HttpServer
import com.swiftmako.jormanager.monitors.EnvironmentMonitor
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.ProtocolParametersRepository
import com.swiftmako.jormanager.repositories.WalletRepository
import com.swiftmako.jormanager.spring.config.Configuration
import com.swiftmako.jormanager.spring.config.JdkBackedRestClientBuilder
import com.swiftmako.jormanager.utils.Blake2b
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.client.AbstractClientHttpRequest
import org.springframework.http.client.ClientHttpRequest
import org.springframework.http.client.ClientHttpRequestFactory
import org.springframework.http.client.ClientHttpResponse
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import tools.jackson.databind.ObjectMapper

class OutboundHttpClientsTest {
    private val config = Configuration()
    private val jsonMapper = config.getJsonMapper()
    private val objectMapper = ObjectMapper()

    private class InMemoryResponse(
        private val code: Int,
        private val bytes: ByteArray = ByteArray(0),
        private val responseHeaders: HttpHeaders =
            HttpHeaders().apply {
                contentType = MediaType.APPLICATION_JSON
            },
    ) : ClientHttpResponse {
        var closed = false
            private set

        override fun getStatusCode(): HttpStatusCode = HttpStatusCode.valueOf(code)

        override fun getStatusText(): String = code.toString()

        override fun close() {
            closed = true
        }

        override fun getBody(): InputStream = ByteArrayInputStream(bytes)

        override fun getHeaders(): HttpHeaders = responseHeaders
    }

    private fun stubFactory(handler: (URI, HttpMethod, HttpHeaders, ByteArray) -> InMemoryResponse): ClientHttpRequestFactory =
        ClientHttpRequestFactory { uri, method ->
            object : AbstractClientHttpRequest() {
                private val requestBody = ByteArrayOutputStream()

                override fun getMethod(): HttpMethod = method

                override fun getURI(): URI = uri

                override fun getBodyInternal(headers: HttpHeaders): OutputStream = requestBody

                override fun executeInternal(headers: HttpHeaders): ClientHttpResponse = handler(uri, method, headers, requestBody.toByteArray())
            }
        }

    @Test
    fun `Configuration registers follow-redirect primary builder and no-redirect builder with 10s timeouts`() {
        val primary = config.getRestClientBuilder(jsonMapper) as JdkBackedRestClientBuilder
        val noRedirect = config.noRedirectRestClientBuilder(jsonMapper) as JdkBackedRestClientBuilder

        val primaryHttpClient = requireNotNull(primary.httpClient)
        assertThat(primaryHttpClient.followRedirects()).isEqualTo(HttpClient.Redirect.ALWAYS)
        assertThat(primaryHttpClient.connectTimeout()).isEqualTo(Optional.of(Duration.ofSeconds(10)))

        val noRedirectHttpClient = requireNotNull(noRedirect.httpClient)
        assertThat(noRedirectHttpClient.followRedirects()).isEqualTo(HttpClient.Redirect.NEVER)
        assertThat(noRedirectHttpClient.connectTimeout()).isEqualTo(Optional.of(Duration.ofSeconds(10)))

        val defaultFactory = JdkClientHttpRequestFactory(primaryHttpClient)
        val overridden = noRedirect.clone().requestFactory(defaultFactory) as JdkBackedRestClientBuilder
        assertThat(overridden.httpClient).isNull()
        assertThat(noRedirect.httpClient).isSameInstanceAs(noRedirectHttpClient)
    }

    @Test
    fun `MetadataService SmashService and RestClientPooltoolService execute offline via ClientHttpRequestFactory`() {
        val factory =
            stubFactory { uri, method, headers, body ->
                when (uri.host) {
                    "1v27dl8wn5.execute-api.us-west-2.amazonaws.com" -> {
                        assertThat(headers.getFirst("x-api-key")).isNotEmpty()
                        InMemoryResponse(
                            200,
                            """
                            {
                              "fields": {
                                "AWSAccessKeyId": "ak",
                                "key": "meta.json",
                                "policy": "pol",
                                "signature": "sig",
                                "x-amz-security-token": "tok"
                              },
                              "url": "https://s3.us-west-2.amazonaws.com"
                            }
                            """.trimIndent().toByteArray(),
                        )
                    }

                    "s3.us-west-2.amazonaws.com" -> {
                        assertThat(method).isEqualTo(HttpMethod.POST)
                        assertThat(String(body, Charsets.ISO_8859_1)).contains("""filename="meta.json"""")
                        InMemoryResponse(204)
                    }

                    "smash.example.org" ->
                        if (uri.path.endsWith("/found")) {
                            InMemoryResponse(200, """{"poolId":"found"}""".toByteArray())
                        } else {
                            InMemoryResponse(404, """{"code":"RecordDoesNotExist","description":"missing"}""".toByteArray())
                        }

                    "api.pooltool.io" -> {
                        assertThat(method).isEqualTo(HttpMethod.POST)
                        InMemoryResponse(200, """{"success":true}""".toByteArray())
                    }

                    else -> error("Unexpected URI: $uri")
                }
            }

        val builder = config.getRestClientBuilder(jsonMapper).clone().requestFactory(factory)

        val metadataService = MetadataService(builder)
        val postInfo = metadataService.getMetadataPostInfo()
        assertThat(postInfo.fields.key).isEqualTo("meta.json")
        val uploadResp = metadataService.saveMetadataFile(postInfo, """{"ticker":"TEST"}""".toByteArray())
        assertThat(uploadResp.statusCode.value()).isEqualTo(204)

        val smash = SmashService.create("https://smash.example.org", builder)
        assertThat(smash.exists("found")?.poolExists()).isTrue()
        assertThat(smash.exists("missing")?.poolExists()).isFalse()

        val pooltool = config.getPooltoolService(builder)
        val statsResp =
            pooltool.sendStats(
                PooltoolStats(
                    apiKey = "key",
                    poolId = "pool1",
                    data =
                        Data(
                            nodeId = "node1",
                            version = "10.0.0",
                            at = "2026-10-18T00:00:00Z",
                            blockNo = 100L,
                            slotNo = 200L,
                            blockHash = "abcd1234abcd",
                            parentHash = "1234abcd1234",
                            leaderVrf = "ef012345ef01",
                            blockVrf = "234567892345",
                            blockVrfProof = "678901236789",
                            nodeVKey = "aaaa1111aaaa",
                            platform = "jormanager",
                        ),
                ),
            )
        assertThat(statsResp.statusCode.is2xxSuccessful).isTrue()
        assertThat(statsResp.body?.success).isTrue()
    }

    @Test
    fun `EnvironmentMonitor reuses single RestClient validates URI origin rules and saves only valid files`() {
        val builderBuildCalls = AtomicInteger(0)
        val requestedUris = CopyOnWriteArrayList<URI>()
        val catalogFetched = CountDownLatch(1)
        val savedFiles = CopyOnWriteArrayList<File>()

        val catalogHtml =
            """
            <html><body>
              <a href="https://bluecheesestakehouse.com/jormanager/mainnet-config.json">valid default port</a>
              <a href="https://bluecheesestakehouse.com:443/jormanager/mainnet-shelley.json">valid 443 port</a>
              <a href="http://bluecheesestakehouse.com/jormanager/http-rejected.json">non-https</a>
              <a href="https://other.example.com/jormanager/host-rejected.json">wrong host</a>
              <a href="https://bluecheesestakehouse.com:8443/jormanager/port-rejected.json">wrong port</a>
              <a href="https://user:pass@bluecheesestakehouse.com/jormanager/userinfo-rejected.json">userinfo</a>
              <a href="https://bluecheesestakehouse.com/jormanager/fragment-rejected.json#frag">fragment</a>
              <a href="https://bluecheesestakehouse.com/jormanager/bad space.json">invalid uri</a>
              <a href="https://bluecheesestakehouse.com/jormanager/">directory trailing slash</a>
            </body></html>
            """.trimIndent()

        val factory =
            stubFactory { uri, _, _, _ ->
                requestedUris += uri
                when (uri.path) {
                    "/jormanager/index.html" ->
                        InMemoryResponse(
                            200,
                            catalogHtml.toByteArray(),
                            HttpHeaders().apply { contentType = MediaType.TEXT_HTML },
                        )
                    "/jormanager/mainnet-config.json" ->
                        InMemoryResponse(200, """{"Network":"mainnet"}""".toByteArray())
                    "/jormanager/mainnet-shelley.json" ->
                        InMemoryResponse(200, """{"NetworkMagic":764824073}""".toByteArray()).also {
                            catalogFetched.countDown()
                        }
                    else -> error("Unexpected catalog file fetch: $uri")
                }
            }

        val countingBuilder =
            object : RestClient.Builder by RestClient.builder().requestFactory(factory) {
                override fun clone(): RestClient.Builder = this

                override fun build(): RestClient {
                    builderBuildCalls.incrementAndGet()
                    return RestClient.builder().requestFactory(factory).build()
                }
            }

        val fileRepository =
            mockk<FileRepository> {
                every { findByName("mainnet-config.json") } returns null
                every { findByName("mainnet-shelley.json") } returns File(id = 1L, name = "mainnet-shelley.json", content = """{"old":true}""")
                every { save(any<File>()) } answers {
                    firstArg<File>().also { savedFiles += it }
                }
            }

        val monitor = EnvironmentMonitor(countingBuilder, fileRepository)
        assertThat(builderBuildCalls.get()).isEqualTo(1)

        monitor.start()
        try {
            assertThat(catalogFetched.await(3, TimeUnit.SECONDS)).isTrue()
        } finally {
            val stopped = CountDownLatch(1)
            monitor.stop { stopped.countDown() }
            assertThat(stopped.await(3, TimeUnit.SECONDS)).isTrue()
        }

        assertThat(builderBuildCalls.get()).isEqualTo(1)
        assertThat(requestedUris.map { it.toString() })
            .containsExactly(
                "https://bluecheesestakehouse.com/jormanager/index.html",
                "https://bluecheesestakehouse.com/jormanager/mainnet-config.json",
                "https://bluecheesestakehouse.com:443/jormanager/mainnet-shelley.json",
            ).inOrder()
        assertThat(monitor.resolveCatalogFileUri("https://user:pass@bluecheesestakehouse.com/jormanager/f.json")).isNull()
        assertThat(monitor.resolveCatalogFileUri("https://bluecheesestakehouse.com/jormanager/f.json#frag")).isNull()
        assertThat(monitor.resolveCatalogFileUri("https://bluecheesestakehouse.com:443/jormanager/f.json")?.second).isEqualTo("f.json")
        assertThat(savedFiles.map { it.name }).containsExactly("mainnet-config.json")
        verify(exactly = 1) { fileRepository.save(any<File>()) }
    }

    @Test
    fun `EnvironmentMonitor archives referenced changed catalog files as bak and updates unreferenced changed files in place`() {
        val catalogDone = CountDownLatch(1)
        val savedFiles = CopyOnWriteArrayList<File>()
        val catalogHtml =
            """
            <html><body>
              <a href="https://bluecheesestakehouse.com/jormanager/mainnet-config.json">referenced config</a>
              <a href="https://bluecheesestakehouse.com/jormanager/preprod-config.json">unreferenced config</a>
            </body></html>
            """.trimIndent()
        val factory =
            stubFactory { uri, _, _, _ ->
                when (uri.path) {
                    "/jormanager/index.html" ->
                        InMemoryResponse(
                            200,
                            catalogHtml.toByteArray(),
                            HttpHeaders().apply { contentType = MediaType.TEXT_HTML },
                        )
                    "/jormanager/mainnet-config.json" ->
                        InMemoryResponse(200, """{"Conway":true,"Updated":1}""".toByteArray())
                    "/jormanager/preprod-config.json" ->
                        InMemoryResponse(200, """{"Conway":true,"Updated":2}""".toByteArray()).also {
                            catalogDone.countDown()
                        }
                    else -> error("Unexpected URI: $uri")
                }
            }
        val fileRepository =
            mockk<FileRepository> {
                every { findByName("mainnet-config.json") } returns File(id = 10L, name = "mainnet-config.json", content = """{"Old":1}""")
                every { findByName("preprod-config.json") } returns File(id = 20L, name = "preprod-config.json", content = """{"Old":2}""")
                every { save(any<File>()) } answers { firstArg<File>().also { savedFiles += it } }
            }
        val nodeRepository =
            mockk<com.swiftmako.jormanager.repositories.NodeRepository> {
                every { existsReferencingFileId(10L) } returns true
                every { existsReferencingFileId(20L) } returns false
            }

        val monitor = EnvironmentMonitor(RestClient.builder().requestFactory(factory), fileRepository, nodeRepository)
        monitor.start()
        try {
            assertThat(catalogDone.await(3, TimeUnit.SECONDS)).isTrue()
            // Wait briefly for the second fileRepository.save after catalogDone latch counts down on response open
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (savedFiles.size < 3 && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
        } finally {
            val stopped = CountDownLatch(1)
            monitor.stop { stopped.countDown() }
            assertThat(stopped.await(3, TimeUnit.SECONDS)).isTrue()
        }

        assertThat(savedFiles)
            .containsExactly(
                File(id = 10L, name = "mainnet-config.json.10.bak", content = """{"Old":1}"""),
                File(id = null, name = "mainnet-config.json", content = """{"Conway":true,"Updated":1}"""),
                File(id = 20L, name = "preprod-config.json", content = """{"Conway":true,"Updated":2}"""),
            ).inOrder()
    }

    @Test
    fun `PoolRegistrationCertificateBuilder enforces metadata 200 status 512-byte cap and Blake2b hash over RestClient`() {
        val poolHash = "aa".repeat(28)
        val vrfHash = "bb".repeat(32)
        val ownerHash = "cc".repeat(28)
        val rewardHash = "dd".repeat(28)

        val host =
            Host(
                id = 1L,
                type = "local",
                cardanoCliPath = "/usr/local/bin/cardano-cli",
                cardanoNodePath = "/usr/local/bin/cardano-node",
                hostname = "localhost",
                sshUser = "cardano",
                nodeHomePath = "/opt/cardano",
            )
        val observer =
            Node(
                id = 2L,
                hostId = 1L,
                color = "#000000",
                type = "relay",
                processorThreads = 2,
                name = "relay1",
                listen = "127.0.0.1",
                port = 3001,
                promPort = 12798,
                genesisByronFileId = 1L,
                genesisShelleyFileId = 2L,
                genesisAlonzoFileId = 3L,
                genesisConwayFileId = 4L,
                configFileId = 5L,
                isDefault = false,
            )
        val pool =
            observer.copy(
                id = 3L,
                type = "core",
                name = "core1",
                poolId = poolHash,
                coreVKeyId = 10L,
                coreSKeyId = 11L,
                vrfVKeyId = 12L,
                ownerStakingAccountId = 20L,
                rewardsStakingAccountId = 21L,
            )
        val poolState =
            objectMapper.readTree(
                """
                {
                  "$poolHash": {
                    "futureStakePoolParams": null,
                    "stakePoolParams": {
                      "cost": 340000000,
                      "margin": 0.02,
                      "metadata": null,
                      "owners": ["$ownerHash"],
                      "pledge": 1000000000,
                      "publicKey": "$poolHash",
                      "relays": [],
                      "rewardAccount": {"credential": {"keyHash": "$rewardHash"}, "network": "Mainnet"},
                      "vrf": "$vrfHash"
                    },
                    "retiring": null,
                    "deposits": 500000000
                  }
                }
                """.trimIndent(),
            )

        val files = mockk<FileRepository>()
        val wallets = mockk<WalletRepository>()
        val keys = mockk<LeiosKeyRepository>()
        val walletUtils = mockk<WalletUtils>()
        val eras = mockk<CardanoRepository>()
        val snapshots = mockk<ProtocolParametersRepository>()
        val ownerWallet = WalletEntry(id = 20L, name = "owner", type = "stake", paymentAddr = "addr1owner", stakingVkey = File(30L, "owner.vkey", "{}"), stakingSkey = File(31L, "owner.skey", "{}"))
        val rewardWallet = WalletEntry(id = 21L, name = "reward", type = "stake", paymentAddr = "addr1reward", stakingVkey = File(32L, "reward.vkey", "{}"), stakingSkey = File(33L, "reward.skey", "{}"))
        every { walletUtils.isValidSpendingPassword("secret") } returns true
        every { eras.networkKey(any()) } returns "mainnet"
        every { wallets.findById(20L) } returns Optional.of(ownerWallet)
        every { wallets.findById(21L) } returns Optional.of(rewardWallet)
        every { wallets.findAllNotDeleted() } returns listOf(ownerWallet, rewardWallet)
        every { files.findById(10L) } returns Optional.of(File(10L, "cold.vkey", "{}"))
        every { files.findById(12L) } returns Optional.of(File(12L, "vrf.vkey", "{}"))
        every { snapshots.query(any(), any(), any(), eq("conway"), any(), any()) } returns """{"minPoolCost":170000000}"""

        val validMetadataBytes = """{"name":"Pool","description":"Desc","ticker":"POOL","homepage":"https://example.org"}""".toByteArray()
        val validHash = Blake2b.hash256(validMetadataBytes).toHexString()

        var stubCode = 200
        var stubBytes = validMetadataBytes
        val metadataFactory =
            stubFactory { _, _, _, _ ->
                InMemoryResponse(stubCode, stubBytes)
            }

        mockkConstructor(HostConnection::class)
        try {
            every { anyConstructed<HostConnection>().commandWriteFile(any(), any()) } returns ""
            every { anyConstructed<HostConnection>().commandArgs(any()) } answers {
                val args = firstArg<List<String>>()
                when {
                    "stake-pool" in args && "id" in args -> poolHash
                    "stake-address" in args && "key-hash" in args && args.any { it.endsWith("owner.vkey") } -> ownerHash
                    "stake-address" in args && "key-hash" in args && args.any { it.endsWith("reward.vkey") } -> rewardHash
                    "key-hash-VRF" in args -> vrfHash
                    else -> ""
                }
            }

            val builder =
                PoolRegistrationCertificateBuilder(
                    json = objectMapper,
                    files = files,
                    wallets = wallets,
                    keys = keys,
                    walletUtils = walletUtils,
                    eras = eras,
                    snapshots = snapshots,
                    restClientBuilder = config.noRedirectRestClientBuilder(jsonMapper).clone().requestFactory(metadataFactory),
                )

            fun buildWithHash(hash: String) =
                builder.build(
                    host = host,
                    observer = observer,
                    pool = pool,
                    era = "conway",
                    networkArgs = listOf("--mainnet"),
                    poolState = poolState,
                    action = "update",
                    keyId = null,
                    password = "secret",
                    prefix = "/tmp/jormanager-pool-registration-${UUID.randomUUID()}",
                    changes = objectMapper.readTree("""{"metadata":{"url":"https://example.org/pool.json","hash":"$hash"}}"""),
                )

            val okResult = buildWithHash(validHash)
            assertThat(okResult.certPath).endsWith(".pool.cert")

            stubCode = 302
            assertThrows<IllegalArgumentException> { buildWithHash(validHash) }

            stubCode = 500
            assertThrows<IllegalArgumentException> { buildWithHash(validHash) }

            stubCode = 200
            val oversizedBytes = """{"name":"${"a".repeat(520)}"}""".toByteArray()
            stubBytes = oversizedBytes
            assertThrows<IllegalArgumentException> { buildWithHash(Blake2b.hash256(oversizedBytes).toHexString()) }

            stubBytes = validMetadataBytes
            assertThrows<IllegalArgumentException> { buildWithHash("00".repeat(32)) }
        } finally {
            unmockkConstructor(HostConnection::class)
        }
    }

    @Test
    fun `JdkClientHttpRequestFactory enforces redirect policies and disables transparent decompression on loopback`() {
        val lastAcceptEncoding = AtomicReference<String?>()
        val gzipPayload =
            ByteArrayOutputStream()
                .also { out ->
                    GZIPOutputStream(out).use { gzip ->
                        gzip.write("x".repeat(1024).toByteArray(Charsets.UTF_8))
                    }
                }.toByteArray()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "/target")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/target") { exchange ->
            val body = "followed".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/gzip") { exchange ->
            lastAcceptEncoding.set(exchange.requestHeaders.getFirst("Accept-Encoding"))
            exchange.responseHeaders.add("Content-Encoding", "gzip")
            exchange.sendResponseHeaders(200, gzipPayload.size.toLong())
            exchange.responseBody.use { it.write(gzipPayload) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val followClient = config
                .getRestClientBuilder(jsonMapper)
                .clone()
                .baseUrl(baseUrl)
                .build()
            val noRedirectBuilder = config.noRedirectRestClientBuilder(jsonMapper)
            val noRedirectClient = noRedirectBuilder.clone().baseUrl(baseUrl).build()

            val followedStatusAndBody =
                followClient
                    .get()
                    .uri("/redirect")
                    .exchange { _, response ->
                        response.use {
                            it.statusCode.value() to it.body.use { s -> String(s.readAllBytes(), Charsets.UTF_8) }
                        }
                    }
            assertThat(followedStatusAndBody).isEqualTo(200 to "followed")

            val blockedStatus =
                noRedirectClient
                    .get()
                    .uri("/redirect")
                    .exchange { _, response ->
                        response.use { it.statusCode.value() }
                    }
            assertThat(blockedStatus).isEqualTo(302)

            val decompressedByDefault =
                followClient
                    .get()
                    .uri("/gzip")
                    .exchange { _, response ->
                        response.use { it.body.use { s -> s.readAllBytes() } }
                    }
            assertThat(lastAcceptEncoding.get()).contains("gzip")
            assertThat(decompressedByDefault).hasLength(1024)

            val uncompressedClient =
                noRedirectBuilder
                    .clone()
                    .also { builder ->
                        (builder as? JdkBackedRestClientBuilder)?.httpClient?.let { httpClient ->
                            builder.requestFactory(
                                JdkClientHttpRequestFactory(httpClient).apply {
                                    setReadTimeout(Duration.ofSeconds(10))
                                    enableCompression(false)
                                },
                            )
                        }
                    }.baseUrl(baseUrl)
                    .build()
            val rawReceived =
                uncompressedClient
                    .get()
                    .uri("/gzip")
                    .exchange { _, response ->
                        response.use { it.body.use { s -> s.readAllBytes() } }
                    }
            assertThat(lastAcceptEncoding.get()).isNull()
            assertThat(rawReceived).isEqualTo(gzipPayload)
        } finally {
            server.stop(0)
        }
    }
}
