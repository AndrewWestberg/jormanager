package com.swiftmako.jormanager.jackson

import java.math.BigInteger
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer

object BigIntegerJacksonAdapter {
    object Serializer : ValueSerializer<BigInteger>() {
        override fun serialize(
            value: BigInteger,
            gen: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            gen.writeNumber(value)
        }
    }

    object Deserializer : ValueDeserializer<BigInteger>() {
        override fun deserialize(
            p: JsonParser,
            ctxt: DeserializationContext,
        ): BigInteger =
            when (p.currentToken()) {
                JsonToken.VALUE_NUMBER_INT, JsonToken.VALUE_NUMBER_FLOAT, JsonToken.VALUE_STRING -> {
                    val raw = p.string.trim()
                    try {
                        BigInteger(raw.substringBefore('.'))
                    } catch (e: NumberFormatException) {
                        ctxt.reportInputMismatch(
                            BigInteger::class.java,
                            "Invalid BigInteger value '%s': %s",
                            raw,
                            e.message,
                        )
                    }
                }
                else ->
                    ctxt.reportInputMismatch(
                        BigInteger::class.java,
                        "Expected integer or numeric string for BigInteger but got %s",
                        p.currentToken(),
                    )
            }
    }
}
