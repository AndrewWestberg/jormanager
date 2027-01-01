package com.swiftmako.jormanager.services

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.swiftmako.jormanager.spring.config.Configuration
import java.math.BigDecimal
import java.net.URI
import java.util.concurrent.TimeUnit
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

data class SchemaValidationIssue(
    val path: String,
    val message: String,
    val severity: String = "error",
)

data class SchemaValidationResult(
    val valid: Boolean,
    val schemaUrl: String?,
    val issues: List<SchemaValidationIssue> = emptyList(),
    val schemaFetchFailed: Boolean = false,
)

/**
 * Validates schema-envelope cardano-node config.json documents online against the JSON Schema
 * declared in their top-level `$schema` field. Intentionally has NO offline fallback so operators
 * always validate against the latest upstream schema.
 */
@Service
class CardanoConfigSchemaValidator
    @Autowired
    constructor(
        @Qualifier("noRedirectRestClientBuilder")
        noRedirectRestClientBuilder: RestClient.Builder,
    ) {
        constructor() : this(Configuration.createNoRedirectRestClientBuilder())

        private val restClient: RestClient =
            noRedirectRestClientBuilder
                .clone()
                .build()
        private val mapper: JsonMapper =
            JsonMapper
                .builder()
                .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .build()
        private val schemaCache: Cache<String, JsonNode> =
            Caffeine
                .newBuilder()
                .expireAfterWrite(SCHEMA_CACHE_TTL_MINUTES, TimeUnit.MINUTES)
                .maximumSize(16)
                .build()

        fun validate(
            configJson: String,
            forceRefreshSchema: Boolean = false,
        ): SchemaValidationResult {
            val root =
                runCatching { mapper.readTree(configJson) }.getOrElse { e ->
                    return SchemaValidationResult(
                        valid = false,
                        schemaUrl = null,
                        issues = listOf(SchemaValidationIssue("/", "Invalid JSON: ${e.message ?: "parse error"}")),
                    )
                }
            return validate(root, forceRefreshSchema)
        }

        fun validate(
            root: JsonNode,
            forceRefreshSchema: Boolean = false,
        ): SchemaValidationResult {
            if (!root.isObject) {
                return SchemaValidationResult(
                    valid = false,
                    schemaUrl = null,
                    issues = listOf(SchemaValidationIssue("/", "Config must be a JSON object")),
                )
            }
            val schemaUrl =
                root
                    .get("\$schema")
                    ?.takeIf { it.isString }
                    ?.asString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            if (schemaUrl == null) {
                return SchemaValidationResult(
                    valid = false,
                    schemaUrl = null,
                    issues = listOf(SchemaValidationIssue("/\$schema", "Missing required \$schema URL")),
                )
            }
            if (!isAllowedSchemaUrl(schemaUrl)) {
                return SchemaValidationResult(
                    valid = false,
                    schemaUrl = schemaUrl,
                    issues =
                        listOf(
                            SchemaValidationIssue(
                                "/\$schema",
                                "Unsupported \$schema URL. Expected https://raw.githubusercontent.com/IntersectMBO/cardano-config/<version>/schemas/config.schema.json",
                            ),
                        ),
                )
            }

            val schema =
                runCatching { fetchSchema(schemaUrl, forceRefreshSchema) }.getOrElse { e ->
                    return SchemaValidationResult(
                        valid = false,
                        schemaUrl = schemaUrl,
                        issues =
                            listOf(
                                SchemaValidationIssue(
                                    "/\$schema",
                                    "Online schema validation failed (internet connection required): ${e.message ?: "unable to fetch $schemaUrl"}",
                                ),
                            ),
                        schemaFetchFailed = true,
                    )
                }

            val issues = mutableListOf<SchemaValidationIssue>()
            validateNode(root, schema, schema, "", issues, strictProperties = true)
            validateSchemaUrlVersionConsistency(root, schemaUrl, issues)
            validateHermodTracing(root, issues)
            val dedupedIssues = issues.distinctBy { Triple(it.path, it.message, it.severity) }

            return SchemaValidationResult(
                valid = dedupedIssues.none { it.severity == "error" },
                schemaUrl = schemaUrl,
                issues = dedupedIssues,
            )
        }

        fun getSchemaJson(
            schemaUrl: String?,
            forceRefresh: Boolean = false,
        ): String? {
            val trimmed = schemaUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (!isAllowedSchemaUrl(trimmed)) return null
            return runCatching {
                val tree = fetchSchema(trimmed, forceRefresh)
                mapper.writeValueAsString(tree)
            }.getOrNull()
        }

        internal fun isAllowedSchemaUrl(url: String): Boolean {
            val parsed = runCatching { URI(url) }.getOrNull() ?: return false
            val port = if (parsed.port == -1) 443 else parsed.port
            if (parsed.scheme != "https" ||
                parsed.host != ALLOWED_SCHEMA_HOST ||
                port != 443 ||
                parsed.rawUserInfo != null ||
                parsed.rawQuery != null ||
                parsed.rawFragment != null
            ) {
                return false
            }
            val rawPath = parsed.rawPath.orEmpty()
            val normalizedPath = parsed.normalize().path.orEmpty()
            if (rawPath != parsed.path || normalizedPath != rawPath) {
                return false
            }
            val segments = rawPath.split('/')
            if (segments.any { it == "." || it == ".." }) {
                return false
            }
            return ALLOWED_SCHEMA_PATH.matches(rawPath)
        }

        private fun fetchSchema(
            schemaUrl: String,
            forceRefresh: Boolean,
        ): JsonNode {
            if (!forceRefresh) {
                schemaCache.getIfPresent(schemaUrl)?.let { return it }
            }
            val uri = URI(schemaUrl)
            val body =
                restClient
                    .get()
                    .uri(uri)
                    .exchange { _, response ->
                        response.use {
                            require(it.statusCode.is2xxSuccessful) {
                                "Schema server returned HTTP ${it.statusCode.value()} for $schemaUrl"
                            }
                            it.body.use { stream ->
                                val bytes = stream.readNBytes(MAX_SCHEMA_BYTES + 1)
                                require(bytes.size <= MAX_SCHEMA_BYTES) { "Schema response exceeds maximum size" }
                                bytes.toString(Charsets.UTF_8)
                            }
                        }
                    }.orEmpty()
            val tree = mapper.readTree(body)
            require(tree != null && tree.isObject) { "Fetched schema is not a valid JSON object" }
            schemaCache.put(schemaUrl, tree)
            return tree
        }

        private fun validateNode(
            instance: JsonNode,
            rawSchema: JsonNode,
            rootSchema: JsonNode,
            path: String,
            issues: MutableList<SchemaValidationIssue>,
            strictProperties: Boolean = true,
        ) {
            if (rawSchema.isBoolean) {
                if (!rawSchema.asBoolean()) {
                    issues.add(SchemaValidationIssue(displayPath(path), "Value is disallowed by schema"))
                }
                return
            }
            if (!rawSchema.isObject) return

            val schema = resolveRef(rawSchema, rootSchema) ?: rawSchema

            schema.get("type")?.let { typeSpec ->
                val allowedTypes =
                    when {
                        typeSpec.isString -> listOf(typeSpec.asString())
                        typeSpec.isArray -> (0 until typeSpec.size()).mapNotNull { typeSpec[it].takeIf { n -> n.isString }?.asString() }
                        else -> emptyList()
                    }
                if (allowedTypes.isNotEmpty() && allowedTypes.none { matchesType(instance, it) }) {
                    issues.add(
                        SchemaValidationIssue(
                            displayPath(path),
                            "Expected type ${allowedTypes.joinToString(" or ")}, got ${actualTypeName(instance)}",
                        ),
                    )
                    return
                }
            }

            schema.get("const")?.let { expected ->
                if (!jsonEquals(instance, expected)) {
                    issues.add(SchemaValidationIssue(displayPath(path), "Expected constant value $expected"))
                }
            }

            schema.get("enum")?.takeIf { it.isArray }?.let { allowed ->
                val matched = (0 until allowed.size()).any { idx -> jsonEquals(instance, allowed[idx]) }
                if (!matched) {
                    val values = (0 until allowed.size()).joinToString(", ") { allowed[it].toString() }
                    issues.add(SchemaValidationIssue(displayPath(path), "Value must be one of: $values"))
                }
            }

            if (instance.isNumber) {
                val numeric = instance.decimalValue()
                schema.get("minimum")?.takeIf { it.isNumber }?.let { min ->
                    if (numeric < min.decimalValue()) {
                        issues.add(SchemaValidationIssue(displayPath(path), "Value $numeric must be >= ${min.decimalValue()}"))
                    }
                }
                schema.get("maximum")?.takeIf { it.isNumber }?.let { max ->
                    if (numeric > max.decimalValue()) {
                        issues.add(SchemaValidationIssue(displayPath(path), "Value $numeric must be <= ${max.decimalValue()}"))
                    }
                }
                schema.get("exclusiveMinimum")?.takeIf { it.isNumber }?.let { min ->
                    if (numeric <= min.decimalValue()) {
                        issues.add(SchemaValidationIssue(displayPath(path), "Value $numeric must be > ${min.decimalValue()}"))
                    }
                }
                schema.get("exclusiveMaximum")?.takeIf { it.isNumber }?.let { max ->
                    if (numeric >= max.decimalValue()) {
                        issues.add(SchemaValidationIssue(displayPath(path), "Value $numeric must be < ${max.decimalValue()}"))
                    }
                }
            }

            if (instance.isString) {
                val text = instance.asString()
                if (schema.get("format")?.takeIf { it.isString }?.asString() == "path") {
                    if (text.isBlank()) {
                        issues.add(SchemaValidationIssue(displayPath(path), "Path value cannot be blank"))
                    } else if (text != text.trim() || text.any { it.isISOControl() }) {
                        issues.add(SchemaValidationIssue(displayPath(path), "Path value must not contain control characters or leading/trailing whitespace"))
                    }
                }
                schema.get("minLength")?.takeIf { it.isIntegralNumber }?.let { min ->
                    if (text.length < min.asInt()) {
                        issues.add(SchemaValidationIssue(displayPath(path), "String length must be >= ${min.asInt()}"))
                    }
                }
                schema.get("maxLength")?.takeIf { it.isIntegralNumber }?.let { max ->
                    if (text.length > max.asInt()) {
                        issues.add(SchemaValidationIssue(displayPath(path), "String length must be <= ${max.asInt()}"))
                    }
                }
                schema.get("pattern")?.takeIf { it.isString }?.let { pattern ->
                    if (!Regex(pattern.asString()).containsMatchIn(text)) {
                        issues.add(SchemaValidationIssue(displayPath(path), "Value does not match required pattern ${pattern.asString()}"))
                    }
                }
            }

            if (instance.isArray) {
                schema.get("minItems")?.takeIf { it.isIntegralNumber }?.let { min ->
                    if (instance.size() < min.asInt()) {
                        issues.add(SchemaValidationIssue(displayPath(path), "Array must contain at least ${min.asInt()} items"))
                    }
                }
                schema.get("maxItems")?.takeIf { it.isIntegralNumber }?.let { max ->
                    if (instance.size() > max.asInt()) {
                        issues.add(SchemaValidationIssue(displayPath(path), "Array must contain at most ${max.asInt()} items"))
                    }
                }
                schema.get("items")?.let { itemSchema ->
                    for (i in 0 until instance.size()) {
                        validateNode(instance[i], itemSchema, rootSchema, "$path/$i", issues, strictProperties)
                    }
                }
            }

            if (instance.isObject) {
                schema.get("required")?.takeIf { it.isArray }?.forEach { reqNode ->
                    val prop = reqNode.asString()
                    if (!instance.has(prop)) {
                        issues.add(SchemaValidationIssue(childPath(path, prop), "Missing required property '$prop'"))
                    }
                }

                val properties = schema.get("properties")?.takeIf { it.isObject }
                val additional = schema.get("additionalProperties")
                val hasExplicitObjectType =
                    schema.get("type")?.let { t ->
                        (t.isString && t.asString() == "object") ||
                            (t.isArray && t.any { it.isString && it.asString() == "object" })
                    } ?: false

                instance.properties().forEach { (key, value) ->
                    val propSchema = properties?.get(key)
                    if (propSchema != null) {
                        validateNode(value, propSchema, rootSchema, childPath(path, key), issues, strictProperties)
                    } else if (additional != null) {
                        if (additional.isBoolean && !additional.asBoolean()) {
                            issues.add(SchemaValidationIssue(childPath(path, key), "Unexpected property '$key' is not allowed by schema"))
                        } else if (additional.isObject) {
                            validateNode(value, additional, rootSchema, childPath(path, key), issues, strictProperties)
                        }
                    } else if (strictProperties && hasExplicitObjectType && properties != null && !schema.has("additionalProperties")) {
                        // Flag unknown keys against declared object schemas (cardano-config schemas omit
                        // additionalProperties: false except HermodTracing which sets additionalProperties: {})
                        issues.add(
                            SchemaValidationIssue(
                                childPath(path, key),
                                "Unknown property '$key' is not defined in schema",
                            ),
                        )
                    }
                }

                schema.get("dependencies")?.takeIf { it.isObject }?.properties()?.forEach { (depKey, depRule) ->
                    if (instance.has(depKey)) {
                        if (depRule.isArray) {
                            depRule.forEach { requiredDep ->
                                val reqName = requiredDep.asString()
                                if (!instance.has(reqName)) {
                                    issues.add(
                                        SchemaValidationIssue(
                                            childPath(path, reqName),
                                            "Property '$reqName' is required when '$depKey' is set",
                                        ),
                                    )
                                }
                            }
                        } else if (depRule.isObject || depRule.isBoolean) {
                            validateNode(instance, depRule, rootSchema, path, issues, strictProperties = false)
                        }
                    }
                }
            }

            schema.get("allOf")?.takeIf { it.isArray }?.forEach { sub ->
                validateNode(instance, sub, rootSchema, path, issues, strictProperties = false)
            }

            schema.get("anyOf")?.takeIf { it.isArray }?.let { branches ->
                val branchResults =
                    (0 until branches.size()).map { idx ->
                        val branchIssues = mutableListOf<SchemaValidationIssue>()
                        validateNode(instance, branches[idx], rootSchema, path, branchIssues, strictProperties)
                        branchIssues
                    }
                if (branchResults.none { it.isEmpty() }) {
                    val selfPath = displayPath(path)
                    val deeperBranch =
                        branchResults
                            .filter { list -> list.any { it.path != selfPath } }
                            .minByOrNull { it.size }
                    if (deeperBranch != null) {
                        issues.addAll(deeperBranch)
                    } else {
                        val best = branchResults.minByOrNull { it.size }.orEmpty()
                        val summary = best.firstOrNull()?.message ?: "Value does not match any allowed schema variant"
                        issues.add(SchemaValidationIssue(selfPath, summary))
                    }
                }
            }

            schema.get("oneOf")?.takeIf { it.isArray }?.let { branches ->
                val passing =
                    (0 until branches.size()).count { idx ->
                        val branchIssues = mutableListOf<SchemaValidationIssue>()
                        validateNode(instance, branches[idx], rootSchema, path, branchIssues, strictProperties)
                        branchIssues.isEmpty()
                    }
                if (passing != 1) {
                    issues.add(SchemaValidationIssue(displayPath(path), "Value must match exactly one schema variant (matched $passing)"))
                }
            }

            schema.get("not")?.let { negated ->
                val negIssues = mutableListOf<SchemaValidationIssue>()
                validateNode(instance, negated, rootSchema, path, negIssues, strictProperties = false)
                if (negIssues.isEmpty()) {
                    issues.add(SchemaValidationIssue(displayPath(path), "Value violates mutually exclusive schema constraint"))
                }
            }

            schema.get("if")?.let { condition ->
                val condIssues = mutableListOf<SchemaValidationIssue>()
                validateNode(instance, condition, rootSchema, path, condIssues, strictProperties = false)
                if (condIssues.isEmpty()) {
                    schema.get("then")?.let { thenSchema ->
                        validateNode(instance, thenSchema, rootSchema, path, issues, strictProperties = false)
                    }
                } else {
                    schema.get("else")?.let { elseSchema ->
                        validateNode(instance, elseSchema, rootSchema, path, issues, strictProperties = false)
                    }
                }
            }
        }

        private fun validateSchemaUrlVersionConsistency(
            root: JsonNode,
            schemaUrl: String,
            issues: MutableList<SchemaValidationIssue>,
        ) {
            val match = SCHEMA_URL_VERSION_REGEX.find(schemaUrl) ?: return
            val expectedVersion = match.groupValues[1].toIntOrNull() ?: return
            val actualVersionNode = root.get("Version") ?: return
            if (matchesType(actualVersionNode, "integer")) {
                val expectedDecimal = BigDecimal.valueOf(expectedVersion.toLong())
                if (actualVersionNode.decimalValue().compareTo(expectedDecimal) != 0) {
                    issues.add(
                        SchemaValidationIssue(
                            "/Version",
                            "Version $actualVersionNode does not match \$schema version v$expectedVersion",
                        ),
                    )
                }
            }
        }

        private fun validateHermodTracing(
            root: JsonNode,
            issues: MutableList<SchemaValidationIssue>,
        ) {
            val tracing = root.path("Configuration").get("HermodTracing") ?: return
            if (!tracing.isObject) return

            val base = "/Configuration/HermodTracing"
            tracing.get("TraceOptionForwarder")?.takeIf { !it.isNull }?.let { forwarder ->
                if (!forwarder.isObject) {
                    issues.add(SchemaValidationIssue("$base/TraceOptionForwarder", "TraceOptionForwarder must be an object"))
                } else {
                    forwarder.get("queueSize")?.takeIf { !it.isNull }?.let { q ->
                        if (!q.isIntegralNumber || !q.canConvertToLong() || q.asLong() < 1L) {
                            issues.add(SchemaValidationIssue("$base/TraceOptionForwarder/queueSize", "queueSize must be an integer >= 1"))
                        }
                    }
                    forwarder.get("maxReconnectDelay")?.takeIf { !it.isNull }?.let { d ->
                        if (!d.isIntegralNumber || !d.canConvertToLong() || d.asLong() < 1L) {
                            issues.add(
                                SchemaValidationIssue(
                                    "$base/TraceOptionForwarder/maxReconnectDelay",
                                    "maxReconnectDelay must be an integer >= 1",
                                ),
                            )
                        }
                    }
                    if (forwarder.has("connQueueSize") || forwarder.has("disconnQueueSize")) {
                        issues.add(
                            SchemaValidationIssue(
                                "$base/TraceOptionForwarder",
                                "Legacy connQueueSize/disconnQueueSize keys should be replaced with queueSize",
                                severity = "warning",
                            ),
                        )
                    }
                }
            }

            tracing.get("TraceOptionResourceFrequency")?.takeIf { !it.isNull }?.let { freq ->
                if (!freq.isIntegralNumber || !freq.canConvertToLong() || freq.asLong() < 0L) {
                    issues.add(
                        SchemaValidationIssue(
                            "$base/TraceOptionResourceFrequency",
                            "TraceOptionResourceFrequency must be an integer >= 0",
                        ),
                    )
                }
            }

            tracing.get("TraceOptions")?.takeIf { !it.isNull }?.let { traceOptions ->
                if (!traceOptions.isObject) {
                    issues.add(SchemaValidationIssue("$base/TraceOptions", "TraceOptions must be an object"))
                    return
                }
                traceOptions.properties().forEach { (namespace, entry) ->
                    val nsPath = "$base/TraceOptions/${escapePointer(namespace)}"
                    if (!entry.isObject) {
                        issues.add(SchemaValidationIssue(nsPath, "TraceOptions entry '$namespace' must be an object"))
                        return@forEach
                    }
                    entry.get("severity")?.takeIf { !it.isNull }?.let { sev ->
                        if (!sev.isString || sev.asString() !in VALID_TRACE_SEVERITIES) {
                            issues.add(
                                SchemaValidationIssue(
                                    "$nsPath/severity",
                                    "Invalid trace severity $sev. Expected one of ${VALID_TRACE_SEVERITIES.joinToString(", ")}",
                                ),
                            )
                        }
                    }
                    entry.get("detail")?.takeIf { !it.isNull }?.let { detail ->
                        if (!detail.isString || detail.asString() !in VALID_TRACE_DETAILS) {
                            issues.add(
                                SchemaValidationIssue(
                                    "$nsPath/detail",
                                    "Invalid trace detail $detail. Expected one of ${VALID_TRACE_DETAILS.joinToString(", ")}",
                                ),
                            )
                        }
                    }
                    entry.get("maxFrequency")?.takeIf { !it.isNull }?.let { maxFreq ->
                        if (!maxFreq.isNumber || maxFreq.decimalValue() < BigDecimal.ZERO) {
                            issues.add(SchemaValidationIssue("$nsPath/maxFrequency", "maxFrequency must be a non-negative number"))
                        }
                    }
                    entry.get("backends")?.takeIf { !it.isNull }?.let { backends ->
                        if (!backends.isArray || backends.any { !it.isString || it.asString().isBlank() }) {
                            issues.add(SchemaValidationIssue("$nsPath/backends", "backends must be an array of non-empty strings"))
                        }
                    }
                }
            }
        }

        private fun resolveRef(
            schema: JsonNode,
            rootSchema: JsonNode,
        ): JsonNode? {
            var currentSchema: JsonNode = schema
            val visited = mutableSetOf<String>()
            var resolvedAny = false
            while (currentSchema.isObject) {
                val ref = currentSchema.get("\$ref")?.takeIf { it.isString }?.asString() ?: break
                if (!ref.startsWith("#/") || !visited.add(ref) || visited.size > MAX_REF_DEPTH) return null
                var target: JsonNode = rootSchema
                ref.removePrefix("#/").split('/').forEach { segment ->
                    val unescaped = segment.replace("~1", "/").replace("~0", "~")
                    target = target.get(unescaped) ?: return null
                }
                currentSchema = target
                resolvedAny = true
            }
            return if (resolvedAny) currentSchema else null
        }

        private fun matchesType(
            node: JsonNode,
            type: String,
        ): Boolean =
            when (type) {
                "object" -> node.isObject
                "array" -> node.isArray
                "string" -> node.isString
                "boolean" -> node.isBoolean
                "null" -> node.isNull
                "integer" ->
                    node.isIntegralNumber ||
                        (
                            node.isNumber &&
                                node.decimalValue().scale() >= -1000 &&
                                node.decimalValue().stripTrailingZeros().scale() <= 0
                        )
                "number" -> node.isNumber
                else -> true
            }

        private fun actualTypeName(node: JsonNode): String =
            when {
                node.isObject -> "object"
                node.isArray -> "array"
                node.isString -> "string"
                node.isBoolean -> "boolean"
                node.isNull -> "null"
                node.isIntegralNumber -> "integer"
                node.isNumber -> "number"
                else -> node.nodeType.name.lowercase()
            }

        private fun jsonEquals(
            a: JsonNode,
            b: JsonNode,
        ): Boolean {
            if (a.isNumber && b.isNumber) {
                return a.decimalValue().compareTo(b.decimalValue()) == 0
            }
            return a == b
        }

        private fun displayPath(path: String): String = path.ifEmpty { "/" }

        private fun childPath(
            parent: String,
            key: String,
        ): String = "$parent/${escapePointer(key)}"

        private fun escapePointer(segment: String): String = segment.replace("~", "~0").replace("/", "~1")

        companion object {
            private const val ALLOWED_SCHEMA_HOST = "raw.githubusercontent.com"
            private val ALLOWED_SCHEMA_PATH =
                Regex("""^/IntersectMBO/cardano-config/[A-Za-z0-9._-]+/schemas/config\.schema\.json$""")
            private val SCHEMA_URL_VERSION_REGEX =
                Regex("""/cardano-config/v(\d+)/schemas/config\.schema\.json$""")
            private const val MAX_SCHEMA_BYTES = 2 * 1024 * 1024
            private const val MAX_REF_DEPTH = 32
            private const val SCHEMA_CACHE_TTL_MINUTES = 10L
            private val VALID_TRACE_SEVERITIES =
                setOf("Debug", "Info", "Notice", "Warning", "Error", "Critical", "Alert", "Emergency", "Silence")
            private val VALID_TRACE_DETAILS =
                setOf("DMinimal", "DNormal", "DDetailed", "DMaximum")
        }
    }
