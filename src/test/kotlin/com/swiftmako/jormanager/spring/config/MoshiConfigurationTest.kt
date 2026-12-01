package com.swiftmako.jormanager.spring.config

import com.google.common.truth.Truth.assertThat
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.TimeZone
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MoshiConfigurationTest {
    private val configuration = Configuration()
    private val moshi = configuration.getMoshi()

    @Test
    fun configMapKeysAndValuesAreNotParsedAsDates() {
        val values =
            requireNotNull(
                moshi.adapter(Map::class.java).lenient().fromJson(
                    """{
                "AlonzoGenesisFile": "alonzo-genesis.json",
                "RequiresNetworkMagic": "RequiresMagic",
                "TestShelleyHardForkAtEpoch": 0,
                "TraceOptions": {"": {"backends": ["Stdout MachineFormat"]}}
            }"""
                )
            )

        assertThat(values["AlonzoGenesisFile"]).isEqualTo("alonzo-genesis.json")
        assertThat(values["RequiresNetworkMagic"]).isEqualTo("RequiresMagic")
        assertThat((values["TestShelleyHardForkAtEpoch"] as Number).toLong()).isEqualTo(0L)
        val trace = (values["TraceOptions"] as Map<*, *>)[""] as Map<*, *>
        assertThat(trace["backends"]).isEqualTo(listOf("Stdout MachineFormat"))
    }

    @Test
    fun dateAdapterPreservesTimestampParsingAndWireFormat() {
        val adapter = moshi.adapter(OffsetDateTime::class.java)
        val timestamp = requireNotNull(adapter.fromJson("\"2026-10-18T00:00:00Z\""))

        assertThat(timestamp.toInstant().toEpochMilli()).isEqualTo(1792281600000L)
        assertThat(adapter.toJson(timestamp)).isEqualTo("\"20261018T000000.000Z\"")

        val nanoTimestamp = requireNotNull(adapter.fromJson("\"2026-05-19T00:54:58.004191817Z\""))
        assertThat(nanoTimestamp.nano).isEqualTo(4_191_817)
        assertThat(adapter.toJson(nanoTimestamp)).isEqualTo("\"20260519T005458.004Z\"")

        val colonlessOffset = requireNotNull(adapter.fromJson("\"2026-10-18T00:00:00-0700\""))
        assertThat(colonlessOffset.offset).isEqualTo(ZoneOffset.ofHours(-7))
        assertThat(adapter.toJson(colonlessOffset)).isEqualTo("\"20261018T000000.000-0700\"")

        val compactUtc = requireNotNull(adapter.fromJson("\"20261018T000000.000Z\""))
        assertThat(compactUtc.toInstant()).isEqualTo(timestamp.toInstant())
        val compactOffset = requireNotNull(adapter.fromJson("\"20261018T000000.000-0700\""))
        assertThat(compactOffset).isEqualTo(colonlessOffset)

        val originalTimeZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val localDateTime = requireNotNull(adapter.fromJson("\"2026-10-18T00:00:00\""))
            assertThat(localDateTime).isEqualTo(OffsetDateTime.of(2026, 10, 18, 0, 0, 0, 0, ZoneOffset.ofHours(-4)))
            val localDate = requireNotNull(adapter.fromJson("\"2026-10-18\""))
            assertThat(localDate).isEqualTo(OffsetDateTime.of(2026, 10, 18, 0, 0, 0, 0, ZoneOffset.ofHours(-4)))
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun adoptedBlockAdapterParsesAndFormatsTraceAdoptedBlock() {
        val adoptedBlockAdapter = configuration.getAdoptedBlockAdapter(moshi)
        val json =
            """{
                "at": "2026-05-19T00:54:58.004191817Z",
                "env": "10.6.2:abcde",
                "data": {"val": {"slot": 42, "blockHash": "deadbeef"}},
                "host": "core-1"
            }"""

        val adoptedBlock = requireNotNull(adoptedBlockAdapter.fromJson(json))
        assertThat(adoptedBlock.at.nano).isEqualTo(4_191_817)
        assertThat(adoptedBlock.data.block.slot).isEqualTo(42L)
        assertThat(adoptedBlock.data.block.rawHash()).isEqualTo("deadbeef")
        assertThat(adoptedBlockAdapter.toJson(adoptedBlock)).contains("\"at\":\"20260519T005458.004Z\"")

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
    fun dateAdapterPreservesNullsAndRejectsInvalidDates() {
        val adapter = moshi.adapter(OffsetDateTime::class.java)

        assertThat(adapter.fromJson("null")).isNull()
        assertThat(adapter.toJson(null)).isEqualTo("null")
        val invalidError = assertThrows<IllegalArgumentException> { adapter.fromJson("\"not-a-date\"") }
        assertThat(invalidError.cause).isInstanceOf(DateTimeParseException::class.java)
        val strictCalendarError = assertThrows<IllegalArgumentException> { adapter.fromJson("\"2026-02-30T00:00:00Z\"") }
        assertThat(strictCalendarError.cause).isInstanceOf(DateTimeParseException::class.java)
    }
}
