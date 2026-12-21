package com.sugowslt.oddmark.fiveclass

import com.sugowslt.oddmark.CardCalendarTransaction
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.cfg.JsonNodeFeature

@RestController
@ConditionalOnProperty(name = ["fraud.card-fiveclass.enabled"], havingValue = "true")
@RequestMapping("/api/card/fiveclass-candidate/analyses")
class CardFiveClassCandidateController(private val repository: CardFiveClassAnalysisRepository) {
    private val reader = mapper.reader().with(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun create(@RequestBody body: ByteArray, @RequestHeader("Idempotency-Key", required = false) key: String?): ResponseEntity<ByteArray> =
        createAnalysis(body, key, configured = false)

    @PostMapping("/configured", consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun createConfigured(@RequestBody body: ByteArray, @RequestHeader("Idempotency-Key", required = false) key: String?): ResponseEntity<ByteArray> =
        createAnalysis(body, key, configured = true)

    private fun createAnalysis(body: ByteArray, key: String?, configured: Boolean): ResponseEntity<ByteArray> {
        if (body.size > 65536) return error(413,"Body too large")
        if (key == null || !key.matches(Regex("[A-Za-z0-9._~-]{1,64}"))) return error(400,"Invalid Idempotency-Key")
        val node = try {
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString()
            mapper.createParser(text).use { parser ->
                val parsed = reader.readTree(parser)
                require(parser.nextToken() == null)
                parsed
            }
        } catch (_: Exception) { return error(400,"Invalid JSON") }
        val fields = if (configured) setOf("transaction") else setOf("transaction", "policyId")
        if (!node.isObject || node.properties().map { it.key }.toSet() != fields) {
            return error(400,"Invalid fields")
        }
        val policy = node.get("policyId")
        if (policy != null && (!policy.isString || policy.stringValue() !in CardFiveClassCodec.policyIds)) return error(400,"Invalid policy")
        val transaction = CardCalendarTransaction.parse(node["transaction"]) ?: return error(400,"Invalid transaction")
        if (transaction.fields.getValue("통합승인금액")!!.toDouble() >= 1e17) return error(400,"Invalid transaction")
        if (configured && listOf("할부가능개월수", "카드이용한도금액").any {
                (transaction.fields[it]?.toDoubleOrNull() ?: 0.0) > Float.MAX_VALUE.toDouble()
            }) return error(400,"Card numeric field exceeds the model input range")
        val result = try { repository.execute(AnalysisCommand(key,transaction,policy?.stringValue())) } catch (_: Exception) { return error(503,"Analysis unavailable or uncertain") }
        return when (result) {
            is AnalysisOutcome.Complete -> ResponseEntity.status(201).contentType(MediaType.APPLICATION_JSON).body(result.body)
            AnalysisOutcome.Conflict -> error(409,"Idempotency-Key belongs to another request")
            AnalysisOutcome.Unavailable, AnalysisOutcome.StorageUnconfirmed, AnalysisOutcome.InProgress -> error(503,"Analysis unavailable or uncertain")
            AnalysisOutcome.TooLarge -> error(413,"History exceeds supported size")
            AnalysisOutcome.BadUpstream -> error(502,"Invalid model response")
        }
    }

    @GetMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
    fun list(@RequestParam(name = "limit", required = false) limit: String?, @RequestParam(name = "cursor", required = false) cursor: String?): ResponseEntity<ByteArray> {
        val size = if (limit == null) 50 else {
            if (!limit.matches(Regex("[1-9][0-9]{0,2}"))) return error(400,"Invalid limit")
            limit.toInt().also { if (it !in 1..100) return error(400,"Invalid limit") }
        }
        val after = if (cursor == null) null else {
            if (cursor.length != 39 || !cursor.startsWith("v1:")) return error(400,"Invalid cursor")
            canonicalId(cursor.removePrefix("v1:")) ?: return error(400,"Invalid cursor")
        }
        val page = try { repository.page(SavedPageRequest(size, after)) } catch (_: Exception) { return error(503,"Analysis unavailable") }
        val records = page.records.map { entry -> when (entry) {
            is SavedInput.Available -> mapOf("id" to entry.id, "status" to "input_available", "transaction" to entry.transaction)
            is SavedInput.Corrupt -> mapOf("id" to entry.id, "status" to "storage_error")
        } }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsBytes(mapOf(
            "scope" to "COMPLETED", "order" to "id_ascending", "consistency" to "live_refresh_required",
            "records" to records, "nextCursor" to page.nextCursor)))
    }

    @GetMapping("/{id}/record", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun record(@PathVariable id: String): ResponseEntity<ByteArray> {
        val normalized = canonicalId(id) ?: return error(400,"Invalid ID")
        val saved = try { repository.record(normalized) } catch (_: Exception) { return error(503,"Analysis unavailable") }
            ?: return error(404,"Analysis not found")
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsBytes(mapOf(
            "id" to normalized, "transaction" to saved.transaction, "analysis" to saved.analysis)))
    }

    private fun canonicalId(id: String): String? = try {
        UUID.fromString(id).toString().also { require(it == id) }
    } catch (_: IllegalArgumentException) { null }

    @GetMapping("/{id}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun get(@PathVariable id: String): ResponseEntity<ByteArray> {
        val normalized = try { UUID.fromString(id).toString().also { require(it == id) } } catch (_: IllegalArgumentException) { return error(400,"Invalid ID") }
        val body = try { repository.find(normalized) } catch (_: Exception) { return error(503,"Analysis unavailable") }
            ?: return error(404,"Analysis not found")
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body)
    }
    private fun error(status: Int, message: String): ResponseEntity<ByteArray> = ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsBytes(mapOf("error" to message)))
}
