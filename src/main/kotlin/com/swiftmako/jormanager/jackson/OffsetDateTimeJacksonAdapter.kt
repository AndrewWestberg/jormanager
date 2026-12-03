package com.swiftmako.jormanager.jackson

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.format.SignStyle
import java.time.temporal.ChronoField
import java.util.Locale
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer

object OffsetDateTimeJacksonAdapter {
    private val OUTPUT_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss.SSSXXXX", Locale.ROOT)

    private val EXTENDED_COLONLESS_OFFSET_FORMATTER: DateTimeFormatter =
        DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            .appendOffset("+HHMMss", "Z")
            .toFormatter(Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)
            .withChronology(IsoChronology.INSTANCE)

    private val BASIC_LOCAL_DATE_TIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendValue(ChronoField.YEAR, 4, 4, SignStyle.NOT_NEGATIVE)
            .appendValue(ChronoField.MONTH_OF_YEAR, 2)
            .appendValue(ChronoField.DAY_OF_MONTH, 2)
            .appendLiteral('T')
            .appendValue(ChronoField.HOUR_OF_DAY, 2)
            .appendValue(ChronoField.MINUTE_OF_HOUR, 2)
            .optionalStart()
            .appendValue(ChronoField.SECOND_OF_MINUTE, 2)
            .optionalStart()
            .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd()
            .optionalEnd()
            .toFormatter(Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)
            .withChronology(IsoChronology.INSTANCE)

    private val BASIC_COLONLESS_OFFSET_FORMATTER: DateTimeFormatter =
        DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .append(BASIC_LOCAL_DATE_TIME_FORMATTER)
            .appendOffset("+HHMMss", "Z")
            .toFormatter(Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)
            .withChronology(IsoChronology.INSTANCE)

    private val BASIC_COLONED_OFFSET_FORMATTER: DateTimeFormatter =
        DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .append(BASIC_LOCAL_DATE_TIME_FORMATTER)
            .appendOffset("+HH:MM:ss", "Z")
            .toFormatter(Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT)
            .withChronology(IsoChronology.INSTANCE)

    fun format(value: OffsetDateTime): String = OUTPUT_FORMATTER.format(value)

    fun parse(value: String): OffsetDateTime =
        try {
            parseOffsetDateTime(value)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("Invalid ISO date-time: $value", e)
        }

    private fun parseOffsetDateTime(value: String): OffsetDateTime {
        val tIndex = value.indexOf('T').takeIf { it >= 0 } ?: value.indexOf('t')
        if (tIndex < 0) {
            return LocalDate
                .parse(value, DateTimeFormatter.ISO_LOCAL_DATE)
                .atStartOfDay(ZoneId.systemDefault())
                .toOffsetDateTime()
        }
        val isExtendedDate = value.lastIndexOf('-', tIndex - 1) > 0
        val offsetStart =
            (tIndex + 1 until value.length).firstOrNull { index ->
                val ch = value[index]
                ch == 'Z' || ch == 'z' || ch == '+' || ch == '-'
            }
        if (offsetStart == null) {
            val localFormatter =
                if (isExtendedDate) {
                    DateTimeFormatter.ISO_LOCAL_DATE_TIME
                } else {
                    BASIC_LOCAL_DATE_TIME_FORMATTER
                }
            return LocalDateTime
                .parse(value, localFormatter)
                .atZone(ZoneId.systemDefault())
                .toOffsetDateTime()
        }
        val hasColonInOffset = value.indexOf(':', offsetStart) >= 0
        val offsetFormatter =
            when {
                isExtendedDate && hasColonInOffset -> DateTimeFormatter.ISO_OFFSET_DATE_TIME
                isExtendedDate -> EXTENDED_COLONLESS_OFFSET_FORMATTER
                hasColonInOffset -> BASIC_COLONED_OFFSET_FORMATTER
                else -> BASIC_COLONLESS_OFFSET_FORMATTER
            }
        return OffsetDateTime.parse(value, offsetFormatter)
    }

    object Serializer : ValueSerializer<OffsetDateTime>() {
        override fun serialize(
            value: OffsetDateTime,
            gen: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            gen.writeString(format(value))
        }
    }

    object Deserializer : ValueDeserializer<OffsetDateTime>() {
        override fun deserialize(
            p: JsonParser,
            ctxt: DeserializationContext,
        ): OffsetDateTime {
            if (p.currentToken() != JsonToken.VALUE_STRING) {
                return ctxt.reportInputMismatch(
                    OffsetDateTime::class.java,
                    "Expected ISO date-time string but got %s",
                    p.currentToken(),
                )
            }
            return parse(p.string)
        }
    }
}
