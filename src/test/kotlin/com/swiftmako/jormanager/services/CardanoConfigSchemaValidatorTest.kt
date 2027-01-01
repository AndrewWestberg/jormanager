package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatusCode
import org.springframework.http.client.AbstractClientHttpRequest
import org.springframework.http.client.ClientHttpRequestFactory
import org.springframework.http.client.ClientHttpResponse
import org.springframework.web.client.RestClient

class CardanoConfigSchemaValidatorTest {
    private val sampleV5Schema =
        """
        {
          "${'$'}schema": "http://json-schema.org/draft-07/schema#",
          "type": "object",
          "required": ["${'$'}schema", "Version", "Configuration"],
          "properties": {
            "${'$'}schema": { "type": "string" },
            "Version": { "const": 5, "type": "integer" },
            "MinNodeVersion": { "type": "string" },
            "Configuration": {
              "type": "object",
              "required": ["Protocol"],
              "properties": {
                "Consensus": {
                  "type": "object",
                  "properties": {
                    "ConsensusMode": { "type": "string", "enum": ["PraosMode", "GenesisMode"] },
                    "PreparedForging": { "type": "boolean" }
                  }
                },
                "Network": {
                  "type": "object",
                  "properties": {
                    "PeerSharing": { "type": "boolean" },
                    "MaxConcurrencyDeadline": { "type": "integer", "minimum": 1 }
                  }
                },
                "Storage": {
                  "type": "object",
                  "properties": {
                    "LedgerDB": {
                      "type": "object",
                      "properties": {
                        "Backend": {
                          "anyOf": [
                            { "const": "V2InMemory", "type": "string" },
                            { "type": "object", "required": ["LSM"], "properties": { "LSM": { "type": "object" } } }
                          ]
                        },
                        "Snapshots": {
                          "anyOf": [
                            { "const": "Mithril", "type": "string" },
                            {
                              "type": "object",
                              "properties": {
                                "Interval": { "type": "integer", "minimum": 1 },
                                "NumOfDiskSnapshots": { "type": "integer", "minimum": 0 }
                              }
                            }
                          ]
                        }
                      }
                    }
                  }
                },
                "HermodTracing": {
                  "anyOf": [
                    { "type": "string" },
                    { "type": "object", "additionalProperties": {} }
                  ]
                },
                "Protocol": {
                  "type": "object",
                  "required": ["ByronGenesisFile", "ByronGenesisHash", "ShelleyGenesisFile", "ShelleyGenesisHash", "DijkstraGenesisFile", "DijkstraGenesisHash"],
                  "properties": {
                    "ByronGenesisFile": { "type": "string" },
                    "ByronGenesisHash": { "type": "string" },
                    "ShelleyGenesisFile": { "type": "string" },
                    "ShelleyGenesisHash": { "type": "string" },
                    "DijkstraGenesisFile": { "type": "string" },
                    "DijkstraGenesisHash": { "type": "string" },
                    "RequiresNetworkMagic": { "type": "string", "enum": ["RequiresMagic", "RequiresNoMagic"] }
                  }
                }
              }
            }
          }
        }
        """.trimIndent()

    private fun stubBuilder(handler: (URI) -> Pair<Int, String>): RestClient.Builder {
        val factory =
            ClientHttpRequestFactory { uri, method ->
                object : AbstractClientHttpRequest() {
                    private val out = ByteArrayOutputStream()

                    override fun getMethod(): HttpMethod = method

                    override fun getURI(): URI = uri

                    override fun getBodyInternal(headers: HttpHeaders): OutputStream = out

                    override fun executeInternal(headers: HttpHeaders): ClientHttpResponse {
                        val (status, body) = handler(uri)
                        return object : ClientHttpResponse {
                            override fun getStatusCode(): HttpStatusCode = HttpStatusCode.valueOf(status)

                            override fun getStatusText(): String = ""

                            override fun close() = Unit

                            override fun getBody(): InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))

                            override fun getHeaders(): HttpHeaders = HttpHeaders()
                        }
                    }
                }
            }
        return RestClient.builder().requestFactory(factory)
    }

    @Test
    fun `validates valid v5 config online against fetched schema`() {
        val validator = CardanoConfigSchemaValidator(stubBuilder { 200 to sampleV5Schema })
        val validJson =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version": 5,
                "MinNodeVersion": "12.0.0",
                "Configuration": {
                    "Consensus": { "ConsensusMode": "GenesisMode", "PreparedForging": true },
                    "Network": { "PeerSharing": true, "MaxConcurrencyDeadline": 4 },
                    "Storage": { "LedgerDB": { "Backend": "V2InMemory", "Snapshots": { "Interval": 4320, "NumOfDiskSnapshots": 2 } } },
                    "HermodTracing": {
                        "TraceOptionForwarder": { "queueSize": 128, "maxReconnectDelay": 30 },
                        "TraceOptions": { "": { "severity": "Notice", "backends": ["Stdout MachineFormat"] } }
                    },
                    "Protocol": {
                        "ByronGenesisFile": "byron-genesis.json",
                        "ByronGenesisHash": "${"11".repeat(32)}",
                        "ShelleyGenesisFile": "shelley-genesis.json",
                        "ShelleyGenesisHash": "${"22".repeat(32)}",
                        "DijkstraGenesisFile": "dijkstra-genesis.json",
                        "DijkstraGenesisHash": "${"33".repeat(32)}",
                        "RequiresNetworkMagic": "RequiresMagic"
                    }
                }
            }"""

        val result = validator.validate(validJson)
        assertThat(result.valid).isTrue()
        assertThat(result.issues).isEmpty()
    }

    @Test
    fun `reports schema violations unknown properties and HermodTracing errors accurately`() {
        val validator = CardanoConfigSchemaValidator(stubBuilder { 200 to sampleV5Schema })
        val invalidJson =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version": 5,
                "Configuration": {
                    "Consensus": { "ConsensusMode": "InvalidMode" },
                    "Network": { "PeerSharing": true, "UnknownBogusKey": 42 },
                    "Storage": { "LedgerDB": { "Backend": "V1LMDB", "Snapshots": { "Interval": 0 } } },
                    "HermodTracing": {
                        "TraceOptions": { "Forge.Loop": { "severity": "NotASeverity" } }
                    },
                    "Protocol": {
                        "ByronGenesisFile": "byron-genesis.json",
                        "ByronGenesisHash": "${"11".repeat(32)}",
                        "ShelleyGenesisFile": "shelley-genesis.json",
                        "ShelleyGenesisHash": "${"22".repeat(32)}"
                    }
                }
            }"""

        val result = validator.validate(invalidJson)
        assertThat(result.valid).isFalse()
        assertThat(result.issues.map { it.path }).containsAtLeast(
            "/Configuration/Consensus/ConsensusMode",
            "/Configuration/Network/UnknownBogusKey",
            "/Configuration/Storage/LedgerDB/Backend",
            "/Configuration/Storage/LedgerDB/Snapshots/Interval",
            "/Configuration/Protocol/DijkstraGenesisFile",
            "/Configuration/HermodTracing/TraceOptions/Forge.Loop/severity",
        )
    }

    @Test
    fun `rejects disallowed schema URLs and fails closed without offline fallback when unreachable`() {
        val offlineValidator = CardanoConfigSchemaValidator(stubBuilder { throw RuntimeException("network unreachable") })
        val offlineRes =
            offlineValidator.validate(
                """{"${'$'}schema":"https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json","Version":5,"Configuration":{}}""",
            )
        assertThat(offlineRes.valid).isFalse()
        assertThat(offlineRes.schemaFetchFailed).isTrue()
        assertThat(offlineRes.issues.first().message).contains("internet connection required")

        val disallowedRes =
            offlineValidator.validate(
                """{"${'$'}schema":"https://evil.example.com/config.schema.json","Version":5,"Configuration":{}}""",
            )
        assertThat(disallowedRes.valid).isFalse()
        assertThat(disallowedRes.issues.first().message).contains("Unsupported \$schema URL")
    }

    @Test
    fun `validates LocalConnections GrpcSocketPath mutual exclusion and Mempool dependencies`() {
        val schemaWithDeps =
            """
            {
              "${'$'}schema": "http://json-schema.org/draft-07/schema#",
              "type": "object",
              "required": ["${'$'}schema", "Version", "Configuration"],
              "properties": {
                "${'$'}schema": { "type": "string" },
                "Version": { "const": 5, "type": "integer" },
                "Configuration": {
                  "type": "object",
                  "properties": {
                    "LocalConnections": {
                      "type": "object",
                      "properties": {
                        "EnableGrpc": { "type": "boolean" },
                        "GrpcSocketPath": { "type": "string" },
                        "GrpcListenPort": { "type": "integer", "minimum": 0, "maximum": 65535 }
                      },
                      "dependencies": {
                        "GrpcSocketPath": {
                          "not": { "anyOf": [{ "required": ["GrpcListenPort"] }] }
                        }
                      }
                    },
                    "Mempool": {
                      "type": "object",
                      "properties": {
                        "MempoolTimeoutSoft": { "type": "number" },
                        "MempoolTimeoutHard": { "type": "number" },
                        "MempoolTimeoutCapacity": { "type": "number" }
                      },
                      "dependencies": {
                        "MempoolTimeoutSoft": ["MempoolTimeoutHard", "MempoolTimeoutCapacity"]
                      }
                    }
                  }
                }
              }
            }
            """.trimIndent()
        val validator = CardanoConfigSchemaValidator(stubBuilder { 200 to schemaWithDeps })

        val validGrpcSocket =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version": 5,
                "Configuration": {
                    "LocalConnections": { "EnableGrpc": true, "GrpcSocketPath": "db/rpc.sock" },
                    "Mempool": { "MempoolTimeoutSoft": 1.0, "MempoolTimeoutHard": 1.5, "MempoolTimeoutCapacity": 5.0 }
                }
            }"""
        assertThat(validator.validate(validGrpcSocket).valid).isTrue()

        val conflictingGrpc =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version": 5,
                "Configuration": {
                    "LocalConnections": { "EnableGrpc": true, "GrpcSocketPath": "db/rpc.sock", "GrpcListenPort": 50051 },
                    "Mempool": { "MempoolTimeoutSoft": 1.0 }
                }
            }"""
        val invalid = validator.validate(conflictingGrpc)
        assertThat(invalid.valid).isFalse()
        assertThat(invalid.issues.map { it.path }).containsAtLeast(
            "/Configuration/LocalConnections",
            "/Configuration/Mempool/MempoolTimeoutHard",
            "/Configuration/Mempool/MempoolTimeoutCapacity",
        )
    }

    @Test
    fun `enforces exact uint64 max bound handles malformed HermodTracing without throwing and rejects traversal schema URLs`() {
        val uint64Schema =
            """
            {
              "${'$'}schema": "http://json-schema.org/draft-07/schema#",
              "type": "object",
              "required": ["${'$'}schema", "Version", "Configuration"],
              "properties": {
                "${'$'}schema": { "type": "string" },
                "Version": { "const": 5, "type": "integer" },
                "Configuration": {
                  "type": "object",
                  "properties": {
                    "Mempool": {
                      "type": "object",
                      "properties": {
                        "CapacityBytesOverride": { "type": "integer", "minimum": 0, "maximum": 1.8446744073709551615e19 }
                      }
                    },
                    "HermodTracing": { "type": "object", "additionalProperties": {} }
                  }
                }
              }
            }
            """.trimIndent()
        val validator = CardanoConfigSchemaValidator(stubBuilder { 200 to uint64Schema })

        // 2^64 overflows Word64 and must fail
        val overflow =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version": 5,
                "Configuration": {
                    "Mempool": { "CapacityBytesOverride": 18446744073709551616 },
                    "HermodTracing": { "TraceOptions": { "Forge.Loop": { "severity": {} } } }
                }
            }"""
        val res = validator.validate(overflow)
        assertThat(res.valid).isFalse()
        assertThat(res.issues.map { it.path }).containsAtLeast(
            "/Configuration/Mempool/CapacityBytesOverride",
            "/Configuration/HermodTracing/TraceOptions/Forge.Loop/severity",
        )
        assertThat(
            validator.isAllowedSchemaUrl("https://raw.githubusercontent.com/IntersectMBO/cardano-config/../schemas/config.schema.json"),
        ).isFalse()

        // Optional HermodTracing fields accept explicit JSON null and 0 resource frequency
        val nullableTracing =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version": 5,
                "Configuration": {
                    "HermodTracing": {
                        "TraceOptionResourceFrequency": 0,
                        "TraceOptionForwarder": null,
                        "TraceOptions": {
                            "Forge.Loop": { "severity": null, "detail": null, "maxFrequency": null, "backends": null }
                        }
                    }
                }
            }"""
        val nullSchema =
            """{
              "${'$'}schema": "http://json-schema.org/draft-07/schema#",
              "type": "object",
              "required": ["${'$'}schema", "Version", "Configuration"],
              "properties": {
                "${'$'}schema": { "type": "string" },
                "Version": { "const": 5, "type": "integer" },
                "Configuration": {
                  "type": "object",
                  "properties": { "HermodTracing": { "type": "object", "additionalProperties": {} } }
                }
              }
            }"""
        val nullValidator = CardanoConfigSchemaValidator(stubBuilder { 200 to nullSchema })
        assertThat(nullValidator.validate(nullableTracing).valid).isTrue()

        // Version mismatch against $schema v5 URL must fail even if schema only declares minimum: 1
        val versionMismatch =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version": 2,
                "Configuration": {}
            }"""
        val mismatchRes = nullValidator.validate(versionMismatch)
        assertThat(mismatchRes.valid).isFalse()
        assertThat(mismatchRes.issues.map { it.path }).contains("/Version")

        // Floating-point integral Version (2.0) must also be caught against $schema v5
        val floatMismatch =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version": 2.0,
                "Configuration": {}
            }"""
        val floatMismatchRes = nullValidator.validate(floatMismatch)
        assertThat(floatMismatchRes.valid).isFalse()
        assertThat(floatMismatchRes.issues.map { it.path }).contains("/Version")
    }

    @Test
    fun `getSchemaJson returns cached schema for allowlisted URLs and rejects disallowed URLs`() {
        var fetches = 0
        val validator =
            CardanoConfigSchemaValidator(
                stubBuilder {
                    fetches++
                    200 to sampleV5Schema
                },
            )
        val allowedUrl = "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json"
        val first = validator.getSchemaJson(allowedUrl)
        val second = validator.getSchemaJson(allowedUrl)
        assertThat(first).isNotNull()
        assertThat(first).contains("\"ConsensusMode\"")
        assertThat(second).isEqualTo(first)
        assertThat(fetches).isEqualTo(1)

        // Force refresh re-fetches from upstream
        val refreshed = validator.getSchemaJson(allowedUrl, forceRefresh = true)
        assertThat(refreshed).isEqualTo(first)
        assertThat(fetches).isEqualTo(2)

        // Disallowed or blank URLs return null without fetching
        assertThat(validator.getSchemaJson("https://evil.example.com/config.schema.json")).isNull()
        assertThat(validator.getSchemaJson("   ")).isNull()
        assertThat(validator.getSchemaJson(null)).isNull()
        assertThat(fetches).isEqualTo(2)
    }

    @Test
    fun `Spring AutowiredAnnotationBeanPostProcessor resolves unambiguous constructors for all config services`() {
        val processor = org.springframework.beans.factory.annotation
            .AutowiredAnnotationBeanPostProcessor()
        listOf(
            CardanoConfigSchemaValidator::class.java,
            NodeConfigCustomizer::class.java,
            NodeConfigMigrationService::class.java,
            NodeConfigService::class.java,
            NodeConfigurationFiles::class.java,
            com.swiftmako.jormanager.monitors.EnvironmentMonitor::class.java,
            com.swiftmako.jormanager.controllers.NodeController::class.java,
        ).forEach { beanClass ->
            val candidates = processor.determineCandidateConstructors(beanClass, beanClass.simpleName)
            assertThat(candidates == null || candidates.size == 1).isTrue()
        }
    }
}
