package com.swiftmako.jormanager.moshi.adapters

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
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

class OffsetDateTimeAdapter : JsonAdapter<OffsetDateTime>() {
    companion object {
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
    }

    override fun fromJson(reader: JsonReader): OffsetDateTime? {
        if (reader.peek() === JsonReader.Token.NULL) {
            return reader.nextNull()
        }
        val dateString = reader.nextString()
        return try {
            parseOffsetDateTime(dateString)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("Invalid ISO date-time: $dateString", e)
        }
    }

    override fun toJson(
        writer: JsonWriter,
        value: OffsetDateTime?,
    ) {
        if (value == null) {
            writer.nullValue()
        } else {
            writer.value(OUTPUT_FORMATTER.format(value))
        }
    }
}
