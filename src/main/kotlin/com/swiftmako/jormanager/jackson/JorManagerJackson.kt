package com.swiftmako.jormanager.jackson

import java.math.BigDecimal
import java.math.BigInteger
import java.time.OffsetDateTime
import org.springframework.http.MediaType
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import tools.jackson.core.json.JsonReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JacksonModule
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.module.kotlin.KotlinModule

object JorManagerJackson {
    fun customModule(): JacksonModule =
        SimpleModule("JorManagerJacksonModule").apply {
            addSerializer(OffsetDateTime::class.java, OffsetDateTimeJacksonAdapter.Serializer)
            addDeserializer(OffsetDateTime::class.java, OffsetDateTimeJacksonAdapter.Deserializer)
            addSerializer(BigDecimal::class.java, BigDecimalJacksonAdapter.Serializer)
            addDeserializer(BigDecimal::class.java, BigDecimalJacksonAdapter.Deserializer)
            addSerializer(BigInteger::class.java, BigIntegerJacksonAdapter.Serializer)
            addDeserializer(BigInteger::class.java, BigIntegerJacksonAdapter.Deserializer)
        }

    fun configureBuilder(builder: JsonMapper.Builder): JsonMapper.Builder =
        builder
            .addModule(KotlinModule.Builder().build())
            .addModule(customModule())
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    fun createJsonMapper(): JsonMapper = configureBuilder(JsonMapper.builder()).build()

    fun createHttpMessageConverter(jsonMapper: JsonMapper = createJsonMapper()): JacksonJsonHttpMessageConverter =
        JacksonJsonHttpMessageConverter(jsonMapper).apply {
            supportedMediaTypes = supportedMediaTypes + listOf(MediaType.TEXT_PLAIN, MediaType.APPLICATION_OCTET_STREAM)
        }

    fun createLenientJsonMapper(): JsonMapper =
        configureBuilder(
            JsonMapper
                .builder()
                .enable(
                    JsonReadFeature.ALLOW_JAVA_COMMENTS,
                    JsonReadFeature.ALLOW_YAML_COMMENTS,
                    JsonReadFeature.ALLOW_TRAILING_COMMA,
                    JsonReadFeature.ALLOW_SINGLE_QUOTES,
                    JsonReadFeature.ALLOW_UNQUOTED_PROPERTY_NAMES,
                ),
        ).build()
}
