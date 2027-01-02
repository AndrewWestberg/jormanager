package com.swiftmako.jormanager.services

import tools.jackson.databind.json.JsonMapper

/**
 * Shared inspector for verifying whether a cardano-node 12.0.1+ config enables Info/Debug
 * tracing for Leios voting and endorser block forging.
 */
object LeiosConfigTracingInspector {
    fun isLeiosKernelTracingConfigured(
        configContent: String,
        jsonMapper: JsonMapper,
    ): Boolean? =
        runCatching {
            val root = jsonMapper.readTree(configContent)
            val traceOptions =
                root
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .takeIf { it.isObject }
                    ?: root.path("TraceOptions").takeIf { it.isObject }
                    ?: return@runCatching false

            fun effectiveSeverityAllowsInfo(namespace: String): Boolean {
                val parts = namespace.split('.').filter { it.isNotEmpty() }
                val candidates =
                    buildList {
                        for (length in parts.size downTo 1) {
                            add(parts.subList(0, length).joinToString("."))
                        }
                        add("")
                    }
                for (candidate in candidates) {
                    val severity =
                        traceOptions
                            .get(candidate)
                            ?.path("severity")
                            ?.takeIf { it.isString }
                            ?.asString()
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    if (severity != null) {
                        return severity.equals("Info", ignoreCase = true) ||
                            severity.equals("Debug", ignoreCase = true)
                    }
                }
                return false
            }

            effectiveSeverityAllowsInfo("Leios.Voting.Voted") &&
                effectiveSeverityAllowsInfo("Forge.Loop.ForgedEndorserBlock")
        }.getOrNull()
}
