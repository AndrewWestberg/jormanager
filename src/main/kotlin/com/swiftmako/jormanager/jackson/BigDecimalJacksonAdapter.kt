package com.swiftmako.jormanager.jackson

import java.math.BigDecimal
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer

object BigDecimalJacksonAdapter {
    object Serializer : ValueSerializer<BigDecimal>() {
        override fun serialize(
            value: BigDecimal,
            gen: JsonGenerator,
            ctxt: SerializationContext,
        ) {
            gen.writeNumber(value.toString())
        }
    }

    object Deserializer : ValueDeserializer<BigDecimal>() {
        override fun deserialize(
            p: JsonParser,
            ctxt: DeserializationContext,
        ): BigDecimal =
            when (p.currentToken()) {
                JsonToken.VALUE_NUMBER_FLOAT, JsonToken.VALUE_NUMBER_INT ->
                    try {
                        BigDecimal(p.string)
                    } catch (e: NumberFormatException) {
                        ctxt.reportInputMismatch(
                            BigDecimal::class.java,
                            "Invalid decimal number '%s': %s",
                            p.string,
                            e.message,
                        )
                    }
                else ->
                    ctxt.reportInputMismatch(
                        BigDecimal::class.java,
                        "Expected JSON number for BigDecimal but got %s",
                        p.currentToken(),
                    )
            }
    }
}
