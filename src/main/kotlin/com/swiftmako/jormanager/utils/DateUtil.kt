package com.swiftmako.jormanager.utils

import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val localDateTimeFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'hh:mm:ss.SSS a z")

fun OffsetDateTime.toLocalTimeString(): String = localDateTimeFormat.format(this.atZoneSameInstant(ZoneId.systemDefault()))
