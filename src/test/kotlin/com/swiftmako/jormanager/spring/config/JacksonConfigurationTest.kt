package com.swiftmako.jormanager.spring.config

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.jackson.OffsetDateTimeJacksonAdapter
import com.swiftmako.jormanager.model.TraceAdoptedBlock
import java.math.BigDecimal
import java.math.BigInteger
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.TimeZone
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper

class JacksonConfigurationTest {
    private val configuration = Configuration()
    private val jsonMapper = configuration.getJsonMapper()
    private val lenientJsonMapper = configuration.getLenientJsonMapper()

    @Test
    fun `configMapKeysAndValuesAreNotParsedAsDates`() {
        val values =
            requireNotNull(
                lenientJsonMapper.readValue(
                    """{
                "AlonzoGenesisFile": "alonzo-genesis.json",
                "RequiresNetworkMagic": "RequiresMagic",
                "TestShelleyHardForkAtEpoch": 0,
                "TraceOptions": {"": {"backends": ["Stdout MachineFormat"]}}
            }""",
                    Map::class.java,
                ),
            )

        assertThat(values["AlonzoGenesisFile"]).isEqualTo("alonzo-genesis.json")
        assertThat(values["RequiresNetworkMagic"]).isEqualTo("RequiresMagic")
        assertThat((values["TestShelleyHardForkAtEpoch"] as Number).toLong()).isEqualTo(0L)
        val trace = (values["TraceOptions"] as Map<*, *>)[""] as Map<*, *>
        assertThat(trace["backends"]).isEqualTo(listOf("Stdout MachineFormat"))
    }

    @Test
    fun `OffsetDateTime serializes in compact root-locale pattern and parses supported ISO variants`() {
        val utcValue = OffsetDateTime.of(2026, 10, 18, 14, 23, 45, 678_000_000, ZoneOffset.UTC)
        val offsetValue = OffsetDateTime.of(2026, 10, 18, 16, 53, 45, 678_000_000, ZoneOffset.ofHoursMinutes(2, 30))

        assertThat(jsonMapper.writeValueAsString(utcValue)).isEqualTo("\"20261018T142345.678Z\"")
        assertThat(jsonMapper.writeValueAsString(offsetValue)).isEqualTo("\"20261018T165345.678+0230\"")

        val nanoTimestamp = requireNotNull(jsonMapper.readValue("\"2026-05-19T00:54:58.004191817Z\"", OffsetDateTime::class.java))
        assertThat(nanoTimestamp.nano).isEqualTo(4_191_817)
        assertThat(jsonMapper.writeValueAsString(nanoTimestamp)).isEqualTo("\"20260519T005458.004Z\"")

        assertThat(jsonMapper.readValue("\"2026-10-18T14:23:45.678Z\"", OffsetDateTime::class.java)).isEqualTo(utcValue)
        assertThat(jsonMapper.readValue("\"2026-10-18T16:53:45.678+02:30\"", OffsetDateTime::class.java)).isEqualTo(offsetValue)
        assertThat(jsonMapper.readValue("\"2026-10-18T16:53:45.678+0230\"", OffsetDateTime::class.java)).isEqualTo(offsetValue)
        assertThat(jsonMapper.readValue("\"20261018T142345.678Z\"", OffsetDateTime::class.java)).isEqualTo(utcValue)
        assertThat(jsonMapper.readValue("\"20261018T165345.678+0230\"", OffsetDateTime::class.java)).isEqualTo(offsetValue)
        assertThat(jsonMapper.readValue("\"20261018T165345.678+02:30\"", OffsetDateTime::class.java)).isEqualTo(offsetValue)
        assertThat(jsonMapper.readValue("\"20261018T1423Z\"", OffsetDateTime::class.java))
            .isEqualTo(OffsetDateTime.of(2026, 10, 18, 14, 23, 0, 0, ZoneOffset.UTC))

        val originalTimeZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val expectedLocalDate =
                LocalDate
                    .of(2026, 10, 18)
                    .atStartOfDay(ZoneId.systemDefault())
                    .toOffsetDateTime()
            assertThat(jsonMapper.readValue("\"2026-10-18\"", OffsetDateTime::class.java)).isEqualTo(expectedLocalDate)

            val expectedLocalDateTime =
                LocalDateTime
                    .of(2026, 10, 18, 14, 23, 45)
                    .atZone(ZoneId.systemDefault())
                    .toOffsetDateTime()
            assertThat(jsonMapper.readValue("\"2026-10-18T14:23:45\"", OffsetDateTime::class.java)).isEqualTo(expectedLocalDateTime)
            assertThat(jsonMapper.readValue("\"20261018T142345\"", OffsetDateTime::class.java)).isEqualTo(expectedLocalDateTime)
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun `adoptedBlockMapperParsesAndFormatsTraceAdoptedBlock`() {
        val json =
            """{
                "at": "2026-05-19T00:54:58.004191817Z",
                "env": "10.6.2:abcde",
                "data": {"val": {"slot": 42, "blockHash": "deadbeef"}},
                "host": "core-1"
            }"""

        val adoptedBlock = requireNotNull(jsonMapper.readValue(json, TraceAdoptedBlock::class.java))
        assertThat(adoptedBlock.at.nano).isEqualTo(4_191_817)
        assertThat(adoptedBlock.data.block.slot).isEqualTo(42L)
        assertThat(adoptedBlock.data.block.rawHash()).isEqualTo("deadbeef")
        assertThat(jsonMapper.writeValueAsString(adoptedBlock)).contains("\"at\":\"20260519T005458.004Z\"")

        val originalLocale = Locale.getDefault()
        val originalTimeZone = TimeZone.getDefault()
        try {
            Locale.setDefault(Locale.UK)
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertThat(adoptedBlock.localTimeString()).isEqualTo("2026-05-18T05:54:58.004 PM PDT")
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertThat(adoptedBlock.localTimeString()).isEqualTo("2026-05-19T12:54:58.004 AM UTC")
        } finally {
            Locale.setDefault(originalLocale)
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun `OffsetDateTime preserves nulls and rejects invalid calendar dates and non-string tokens`() {
        assertThat(jsonMapper.readValue("null", OffsetDateTime::class.java)).isNull()
        assertThat(jsonMapper.writeValueAsString(null)).isEqualTo("null")

        val notADateError =
            assertThrows<IllegalArgumentException> {
                OffsetDateTimeJacksonAdapter.parse("not-a-date")
            }
        assertThat(notADateError.cause).isInstanceOf(DateTimeParseException::class.java)

        val adapterError =
            assertThrows<IllegalArgumentException> {
                OffsetDateTimeJacksonAdapter.parse("2026-02-30T00:00:00Z")
            }
        assertThat(adapterError.cause).isInstanceOf(DateTimeParseException::class.java)

        assertThrows<Exception> {
            jsonMapper.readValue("\"not-a-date\"", OffsetDateTime::class.java)
        }
        assertThrows<Exception> {
            jsonMapper.readValue("\"2026-02-30T00:00:00Z\"", OffsetDateTime::class.java)
        }
        assertThrows<JacksonException> {
            jsonMapper.readValue("12345", OffsetDateTime::class.java)
        }
    }

    @Test
    fun `BigDecimal and BigInteger adapters preserve precision and reject malformed inputs`() {
        val highPrecision = BigDecimal("0.12345678901234567890123456789")
        assertThat(jsonMapper.writeValueAsString(highPrecision)).isEqualTo("0.12345678901234567890123456789")
        assertThat(jsonMapper.readValue("0.12345678901234567890123456789", BigDecimal::class.java)).isEqualTo(highPrecision)
        assertThrows<JacksonException> {
            jsonMapper.readValue("\"0.05\"", BigDecimal::class.java)
        }

        val largeInt = BigInteger("340282366920938463463374607431768211455")
        assertThat(jsonMapper.writeValueAsString(largeInt)).isEqualTo("340282366920938463463374607431768211455")
        assertThat(jsonMapper.readValue("340282366920938463463374607431768211455", BigInteger::class.java)).isEqualTo(largeInt)
        assertThat(jsonMapper.readValue("\"340282366920938463463374607431768211455\"", BigInteger::class.java)).isEqualTo(largeInt)
        assertThat(jsonMapper.readValue("\"123.45\"", BigInteger::class.java)).isEqualTo(BigInteger.valueOf(123L))
        assertThat(jsonMapper.readValue("123.45", BigInteger::class.java)).isEqualTo(BigInteger.valueOf(123L))
        assertThrows<JacksonException> {
            jsonMapper.readValue("\"not-an-integer\"", BigInteger::class.java)
        }
    }

    @Test
    fun `lenientJsonMapper accepts comments and trailing commas while primary jsonMapper stays strict`() {
        val commentedJson =
            """
            {
              // comment in node config
              "value": 42,
            }
            """.trimIndent()

        assertThrows<JacksonException> {
            jsonMapper.readTree(commentedJson)
        }
        assertThat(lenientJsonMapper.readTree(commentedJson).path("value").asInt()).isEqualTo(42)

        val customized =
            JsonMapper
                .builder()
                .also { configuration.jsonMapperBuilderCustomizer().customize(it) }
                .build()
        val sampleTime = OffsetDateTime.of(2026, 10, 18, 0, 0, 0, 0, ZoneOffset.UTC)
        assertThat(customized.writeValueAsString(sampleTime)).isEqualTo("\"20261018T000000.000Z\"")
    }
}
