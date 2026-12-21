package com.sugowslt.oddmark

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/** Python verifies the artifact bytes. The JVM checks the identity and raw threshold it reports. */
internal class BankContextualModel private constructor(val version: String, val threshold: Double) {
    fun matchesHealth(health: JsonNode): Boolean =
        health["status"]?.stringValue() == "ok" && health["models"]?.get("bank_contextual")?.stringValue() == version

    companion object {
        const val SCHEMA = "bank-context-v1"
        private val sha256 = Regex("[0-9a-f]{64}")

        fun read(reportsDir: String, mapper: ObjectMapper): BankContextualModel? {
            val report = try {
                val file = Path.of(reportsDir, "bank_contextual_v1.json")
                Files.newInputStream(file).use { mapper.readTree(it) }
            } catch (_: IOException) {
                return null
            } catch (_: JacksonException) {
                return null
            } catch (_: InvalidPathException) {
                return null
            }
            val digest = report["artifact_sha256"]?.takeIf { it.isString }?.stringValue() ?: return null
            if (!sha256.matches(digest) || report["feature_schema_version"]?.stringValue() != SCHEMA) return null
            val version = "$SCHEMA-${digest.take(12)}"
            if (report["model_version"]?.stringValue() != version) return null
            val threshold = report["threshold_policy"]?.get("threshold")
            if (threshold?.isNumber != true || threshold.doubleValue() !in 0.0..1.0) return null
            return BankContextualModel(version, threshold.doubleValue())
        }
    }
}
