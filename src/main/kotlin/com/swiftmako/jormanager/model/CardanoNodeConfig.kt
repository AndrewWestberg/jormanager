package com.swiftmako.jormanager.model

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

enum class CardanoNodeConfigFormat {
    LEGACY_FLAT,
    SCHEMA_ENVELOPE,
}

data class ParsedNodeConfig(
    val format: CardanoNodeConfigFormat,
    val schemaUrl: String? = null,
    val schemaVersion: Int? = null,
    val minNodeVersion: String? = null,
    val byronGenesisFile: String? = null,
    val byronGenesisHash: String? = null,
    val shelleyGenesisFile: String? = null,
    val shelleyGenesisHash: String? = null,
    val alonzoGenesisFile: String? = null,
    val alonzoGenesisHash: String? = null,
    val conwayGenesisFile: String? = null,
    val conwayGenesisHash: String? = null,
    val dijkstraGenesisFile: String? = null,
    val dijkstraGenesisHash: String? = null,
    val checkpointsFile: String? = null,
    val checkpointsFileHash: String? = null,
    val requiresNetworkMagic: String? = null,
    val testShelleyHardForkAtEpoch: Long? = null,
    val consensusMode: String? = null,
    val peerSharing: Boolean? = null,
    val maxConcurrencyDeadline: Int? = null,
) {
    val isSchemaEnvelope: Boolean
        get() = format == CardanoNodeConfigFormat.SCHEMA_ENVELOPE

    fun toConfig(): Config =
        Config(
            shelleyGenesisHash = requireNotNull(shelleyGenesisHash) { "ShelleyGenesisHash is missing" },
            byronGenesisHash = byronGenesisHash,
            requiresNetworkMagic = requiresNetworkMagic,
            alonzoGenesisHash = alonzoGenesisHash,
            conwayGenesisHash = conwayGenesisHash,
            dijkstraGenesisHash = dijkstraGenesisHash,
        )
}

object CardanoNodeConfig {
    private val defaultMapper: JsonMapper = JsonMapper.builder().build()

    fun parse(
        json: String,
        mapper: JsonMapper = defaultMapper,
    ): ParsedNodeConfig {
        val tree =
            mapper.readTree(json)
                ?: throw IllegalArgumentException("Invalid JSON object in config.json")
        return parse(tree)
    }

    fun parse(root: JsonNode): ParsedNodeConfig {
        require(root.isObject) { "Invalid JSON object in config.json" }
        val configuration = root.get("Configuration")?.takeIf { it.isObject }
        val isSchema = configuration != null

        if (!isSchema) {
            return ParsedNodeConfig(
                format = CardanoNodeConfigFormat.LEGACY_FLAT,
                schemaUrl = root.nonBlankString("\$schema"),
                schemaVersion = root.intField("Version"),
                minNodeVersion = root.nonBlankString("MinNodeVersion"),
                byronGenesisFile = root.nonBlankString("ByronGenesisFile") ?: root.nonBlankString("GenesisFile"),
                byronGenesisHash = root.nonBlankString("ByronGenesisHash"),
                shelleyGenesisFile = root.nonBlankString("ShelleyGenesisFile"),
                shelleyGenesisHash = root.nonBlankString("ShelleyGenesisHash"),
                alonzoGenesisFile = root.nonBlankString("AlonzoGenesisFile"),
                alonzoGenesisHash = root.nonBlankString("AlonzoGenesisHash"),
                conwayGenesisFile = root.nonBlankString("ConwayGenesisFile"),
                conwayGenesisHash = root.nonBlankString("ConwayGenesisHash"),
                dijkstraGenesisFile = root.nonBlankString("DijkstraGenesisFile"),
                dijkstraGenesisHash = root.nonBlankString("DijkstraGenesisHash"),
                checkpointsFile = root.nonBlankString("CheckpointsFile"),
                checkpointsFileHash = root.nonBlankString("CheckpointsFileHash"),
                requiresNetworkMagic = root.nonBlankString("RequiresNetworkMagic"),
                testShelleyHardForkAtEpoch = root.longField("TestShelleyHardForkAtEpoch"),
                consensusMode = root.nonBlankString("ConsensusMode"),
                peerSharing = root.boolField("PeerSharing"),
                maxConcurrencyDeadline = root.intField("MaxConcurrencyDeadline"),
            )
        }

        val protocol = configuration.get("Protocol")?.takeIf { it.isObject }
        val testing = configuration.get("Testing")?.takeIf { it.isObject }
        val consensus = configuration.get("Consensus")?.takeIf { it.isObject }
        val network = configuration.get("Network")?.takeIf { it.isObject }

        return ParsedNodeConfig(
            format = CardanoNodeConfigFormat.SCHEMA_ENVELOPE,
            schemaUrl = root.nonBlankString("\$schema"),
            schemaVersion = root.intField("Version"),
            minNodeVersion = root.nonBlankString("MinNodeVersion"),
            byronGenesisFile = protocol?.nonBlankString("ByronGenesisFile"),
            byronGenesisHash = protocol?.nonBlankString("ByronGenesisHash"),
            shelleyGenesisFile = protocol?.nonBlankString("ShelleyGenesisFile"),
            shelleyGenesisHash = protocol?.nonBlankString("ShelleyGenesisHash"),
            alonzoGenesisFile = protocol?.nonBlankString("AlonzoGenesisFile"),
            alonzoGenesisHash = protocol?.nonBlankString("AlonzoGenesisHash"),
            conwayGenesisFile = protocol?.nonBlankString("ConwayGenesisFile"),
            conwayGenesisHash = protocol?.nonBlankString("ConwayGenesisHash"),
            dijkstraGenesisFile =
                protocol?.nonBlankString("DijkstraGenesisFile")
                    ?: testing?.nonBlankString("DijkstraGenesisFile"),
            dijkstraGenesisHash =
                protocol?.nonBlankString("DijkstraGenesisHash")
                    ?: testing?.nonBlankString("DijkstraGenesisHash"),
            checkpointsFile = protocol?.nonBlankString("CheckpointsFile"),
            checkpointsFileHash = protocol?.nonBlankString("CheckpointsFileHash"),
            requiresNetworkMagic =
                protocol?.let {
                    if (it.has("RequiresNetworkMagic")) it.nonBlankString("RequiresNetworkMagic") else "RequiresNoMagic"
                },
            testShelleyHardForkAtEpoch = testing?.longField("TestShelleyHardForkAtEpoch"),
            consensusMode = consensus?.nonBlankString("ConsensusMode"),
            peerSharing = network?.boolField("PeerSharing"),
            maxConcurrencyDeadline = network?.intField("MaxConcurrencyDeadline"),
        )
    }

    private fun JsonNode.nonBlankString(field: String): String? =
        get(field)
            ?.takeIf { it.isString }
            ?.asString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun JsonNode.boolField(field: String): Boolean? = get(field)?.takeIf { it.isBoolean }?.asBoolean()

    private fun JsonNode.intField(field: String): Int? = get(field)?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.asInt()

    private fun JsonNode.longField(field: String): Long? = get(field)?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()
}

data class ParsedCardanoVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val build: Int? = null,
    val preRelease: String? = null,
) : Comparable<ParsedCardanoVersion> {
    override fun compareTo(other: ParsedCardanoVersion): Int {
        compareValuesBy(
            this,
            other,
            { it.major },
            { it.minor },
            { it.patch },
            { it.build ?: 0 },
        ).let { if (it != 0) return it }

        return when {
            preRelease == null && other.preRelease == null -> 0
            preRelease == null -> 1
            other.preRelease == null -> -1
            else -> preRelease.compareTo(other.preRelease, ignoreCase = true)
        }
    }

    override fun toString(): String =
        buildString {
            append("$major.$minor.$patch")
            if (build != null) append(".$build")
            if (!preRelease.isNullOrBlank()) append("-$preRelease")
        }
}

object CardanoVersionComparator {
    const val MIN_SUPPORTED_NEW_NODE_VERSION = "12.0.1"
    private val VERSION_PATTERN =
        Regex("""(?:^|[^0-9.])(\d+)\.(\d+)\.(\d+)(?:\.(\d+))?(?:-([A-Za-z0-9._-]+))?""")

    fun parse(raw: String?): ParsedCardanoVersion? {
        if (raw.isNullOrBlank()) return null
        val match = VERSION_PATTERN.find(raw.trim()) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        val build = match.groupValues[4].takeIf { it.isNotEmpty() }?.toIntOrNull()
        val preRelease = match.groupValues[5].takeIf { it.isNotEmpty() }
        return ParsedCardanoVersion(major, minor, patch, build, preRelease)
    }

    fun isAtLeast(
        actualRaw: String?,
        minimumRaw: String,
    ): Boolean {
        val actual = parse(actualRaw) ?: return false
        val minimum = parse(minimumRaw) ?: return false
        return actual >= minimum
    }

    fun maxVersion(
        first: String?,
        second: String?,
    ): String {
        val a = parse(first)
        val b = parse(second)
        return when {
            a != null && b != null -> if (a >= b) a.toString() else b.toString()
            a != null -> a.toString()
            b != null -> b.toString()
            else -> MIN_SUPPORTED_NEW_NODE_VERSION
        }
    }
}
