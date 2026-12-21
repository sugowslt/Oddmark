package com.sugowslt.oddmark

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.max
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.json.JsonMapper

/** Reference analyses and observed arrivals share one validated inference/storage path. */
@RestController
@ConditionalOnProperty(name = ["fraud.card-calendar.enabled"], havingValue = "true")
@RequestMapping("/api/card/calendar-candidate")
class CardCalendarCandidateController(
    private val reference: CardCalendarCandidateRepository,
    private val mapper: ObjectMapper,
    @Value("\${fraud.card-calendar.model-url:http://127.0.0.1:18081}") modelUrl: String,
) {
    private val reader = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
        .reader().with(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val target = URI.create(modelUrl.trimEnd('/') + "/score/card/calendar-candidate").also {
        require(it.scheme == "http" && it.host in setOf("127.0.0.1", "localhost") && it.userInfo == null && it.query == null && it.fragment == null)
    }
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private val locks = Array(64) { ReentrantLock() }
    private val entityLocks = Array(128) { ReentrantLock() }

    @GetMapping("/status")
    fun status(): Map<String, Any> = mapOf("enabled" to true, "referenceReady" to reference.ready(),
        "referenceRows" to reference.referenceRows(), "observedEventCount" to reference.observedEventCount(),
        "importProcessedRows" to reference.importProcessedRows, "modelDeploymentReady" to false)

    @PostMapping("/analyses", consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun analyze(@RequestBody body: String, @RequestHeader("Idempotency-Key", required = false) key: String?): ResponseEntity<String> = evaluate(body,key,false)

    @PostMapping("/events", consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun observe(@RequestBody body: String, @RequestHeader("Idempotency-Key", required = false) key: String?): ResponseEntity<String> = evaluate(body,key,true)

    private fun evaluate(body: String,key: String?,includeObserved: Boolean): ResponseEntity<String> {
        if (body.toByteArray(StandardCharsets.UTF_8).size !in 1..65536) return error(400,"Invalid transaction body size")
        if (key == null || !key.matches(Regex("[A-Za-z0-9._~-]{1,64}"))) return error(400,"Valid Idempotency-Key required")
        val transaction = try { CardCalendarTransaction.parse(reader.readTree(body)) } catch (_: JacksonException) { null }
            ?: return error(400,"Invalid label-free card transaction")
        val canonical = mapper.writeValueAsBytes(transaction.fields)
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
            if (includeObserved) "observed_event\n".toByteArray(StandardCharsets.UTF_8)+canonical else canonical))
        return locks[(key.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
            if (includeObserved) withEntityLocks(transaction) { scoreLocked(transaction,key,hash,true) }
            else scoreLocked(transaction,key,hash,false)
        }
    }

    /** One local file-backed H2 server. Lock both entities in a stable order. */
    private fun withEntityLocks(transaction: CardCalendarTransaction, action: () -> ResponseEntity<String>): ResponseEntity<String> {
        val indexes = listOf("card:${transaction.card}","merchant:${transaction.merchant}")
            .map { (it.hashCode() and Int.MAX_VALUE) % entityLocks.size }.distinct().sorted()
        fun enter(index: Int): ResponseEntity<String> = if (index == indexes.size) action()
            else entityLocks[indexes[index]].withLock { enter(index+1) }
        return enter(0)
    }

    private fun scoreLocked(transaction: CardCalendarTransaction,key: String,hash: String,includeObserved: Boolean): ResponseEntity<String> {
        replay(key,hash)?.let { return it }
        if (!reference.ready()) return error(503,"Card reference dataset is not ready")
        if (includeObserved && reference.latestObservedTick(transaction)?.let { transaction.tick < it } == true)
            return error(409,"A later observed transaction already exists; use historical analyses for retrospective review")
        val history = reference.history(transaction,MAX_HISTORY,includeObserved)
        if (history.size > MAX_HISTORY) return error(413,"Complete card/merchant history exceeds supported size; no truncation applied")
        val coverage = reference.coverageMonths(includeObserved)
        val payload = mapper.writeValueAsString(mapOf("transaction" to transaction.fields,"history" to history,"datasetMonths" to coverage))
        if (payload.toByteArray(StandardCharsets.UTF_8).size > 64*1024*1024) return error(413,"Complete history exceeds model body size")
        val request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(30)).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload,StandardCharsets.UTF_8)).build()
        val response = try { client.send(request,HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt();return error(503,"Candidate model unavailable") }
            catch (_: java.io.IOException) { return error(503,"Candidate model unavailable") }
        if (response.statusCode() != 200 || response.body().toByteArray(StandardCharsets.UTF_8).size > 65536) return error(502,"Invalid candidate model response")
        val model = try { reader.readTree(response.body()) } catch (_: JacksonException) { null }
        if (!validModel(model,transaction,history,coverage)) return error(502,"Candidate model evidence failed validation")
        val id = UUID.randomUUID().toString();val now = System.currentTimeMillis()
        val result = mapper.writeValueAsString(mapOf("id" to id,"createdAt" to Instant.ofEpochMilli(now).toString(),
            "transaction" to transaction.fields,"modelResult" to model,"historyCount" to history.size,
            "analysisMode" to if (includeObserved) "observed_event" else "historical_reference",
            "observedEventStored" to includeObserved,"referenceRows" to reference.referenceRows(),
            "referenceDatasetSha256" to reference.referenceDatasetId(),"deploymentReady" to false))
        try { reference.save(id,now,key,hash,model!!["alert"].booleanValue(),result,if (includeObserved) transaction else null) }
        catch (_: DataIntegrityViolationException) { return replay(key,hash) ?: error(409,"Conflicting candidate analysis") }
        return ResponseEntity.status(201).contentType(MediaType.APPLICATION_JSON).body(result)
    }

    @GetMapping("/analyses/{id}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun analysis(@PathVariable id: String): ResponseEntity<String> {
        val uuid = try { UUID.fromString(id).toString() } catch (_: IllegalArgumentException) { return error(400,"Invalid analysis ID") }
        return reference.byId(uuid)?.let { ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(it.response) }
            ?: error(404,"Candidate analysis not found")
    }

    @GetMapping("/analyses", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun analyses(@RequestParam(defaultValue = "20") limit: Int, @RequestParam(required = false) cursor: String?): ResponseEntity<String> {
        if (limit !in 1..100) return error(400,"Invalid page size")
        var afterTime: Long? = null;var afterId: String? = null
        if (cursor != null) {
            if (cursor.length > 200) return error(400,"Invalid cursor")
            try {
                val parts = String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split('|')
                if (parts.size != 2) return error(400,"Invalid cursor")
                afterTime = parts[0].toLong();afterId = UUID.fromString(parts[1]).toString()
                if (afterTime < 0) return error(400,"Invalid cursor")
            } catch (_: IllegalArgumentException) { return error(400,"Invalid cursor") }
        }
        val rows = reference.page(limit+1,afterTime,afterId);val items = rows.take(limit)
        val next = if (rows.size > limit) items.last().let { Base64.getUrlEncoder().withoutPadding().encodeToString("${it.createdMillis}|${it.id}".toByteArray(StandardCharsets.UTF_8)) } else null
        val totals = reference.totals()
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(
            mapOf("items" to items.map { mapper.readTree(it.response) },"nextCursor" to next,"totalCount" to totals.first,"totalAlerts" to totals.second)))
    }

    private fun replay(key: String,hash: String): ResponseEntity<String>? = reference.byKey(key)?.let {
        if (it.requestHash != hash) error(409,"Idempotency-Key belongs to another transaction")
        else ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(it.response)
    }

    private fun validModel(model: JsonNode?,transaction: CardCalendarTransaction,history: List<Map<String,String?>>,coverage: List<String>): Boolean {
        if (model?.isObject != true || model["riskScore"]?.isNumber != true || model["threshold"]?.isNumber != true || model["alert"]?.isBoolean != true) return false
        val score = model["riskScore"].doubleValue()
        if (!score.isFinite() || score !in 0.0..1.0 || model["threshold"].doubleValue() != THRESHOLD || model["alert"].booleanValue() != (score >= THRESHOLD)) return false
        fun text(name: String,expected: String) = model[name]?.isString == true && model[name].stringValue() == expected
        if (!text("modelVersion","tabm-calendar-C-v1-epoch9-candidate") || !text("modelWeightsSha256",WEIGHTS) ||
            model["deploymentReady"]?.isBoolean != true || model["deploymentReady"].booleanValue() || !text("featureSchemaVersion","transaction-history-v2+observed-calendar-v1")) return false
        if (model["modelInputSha256"]?.isString != true || !model["modelInputSha256"].stringValue().matches(Regex("[a-f0-9]{64}"))) return false
        val snapshot = model["featureSnapshot"] ?: return false
        val numbers = snapshot["numerical"] ?: return false;val categories = snapshot["categorical"] ?: return false
        if (!numbers.isObject || numbers.properties().map { it.key }.toSet() != reference.numericalNames ||
            numbers.values().any { !it.isNull && (!it.isNumber || !it.doubleValue().isFinite()) }) return false
        if (!categories.isObject || categories.properties().map { it.key }.toSet() != reference.categoricalNames ||
            categories.properties().any { (name,value) -> if (transaction.fields[name] == null) !value.isNull else !value.isString || value.stringValue() != transaction.fields[name] }) return false
        val observed = model["observedContext"] ?: return false
        if (!observed.isObject) return false
        fun integer(name: String,n: Int) = observed[name]?.isNumber == true && observed[name].doubleValue() == n.toDouble()
        if (!integer("history_rows_supplied",history.size) || !integer("relevant_history_rows_used",history.size) ||
            !integer("card_past_transaction_count",history.count { it["카드KEY"] == transaction.card }) ||
            !integer("merchant_past_transaction_count",history.count { it["가맹점KEY"] == transaction.merchant })) return false
        val previous = transaction.date.minusMonths(1).format(DateTimeFormatter.ofPattern("uuuuMM"))
        val covered = previous in coverage
        if (observed["previous_calendar_month_in_observed_dataset"]?.isBoolean != true || observed["previous_calendar_month_in_observed_dataset"].booleanValue() != covered) return false
        for ((prefix,key,value) in listOf(Triple("card","카드KEY",transaction.card),Triple("merchant","가맹점KEY",transaction.merchant))) {
            val rows = history.filter { it[key] == value && it["승인일자"]!!.startsWith(previous) }
            val count = observed["${prefix}_previous_calendar_month_observed_count"] ?: return false
            val amount = observed["${prefix}_previous_calendar_month_observed_amount"] ?: return false
            if (!covered) { if (!count.isNull || !amount.isNull) return false }
            else {
                val sum = rows.sumOf { it["통합승인금액"]!!.toBigDecimal() }.toDouble()
                if (!count.isNumber || count.doubleValue() != rows.size.toDouble() || !amount.isNumber || abs(amount.doubleValue()-sum) > max(1.0,abs(sum))*1e-8) return false
            }
        }
        return true
    }

    private fun error(status: Int,message: String): ResponseEntity<String> = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(mapOf("error" to message)))

    companion object {
        const val MAX_HISTORY = 40000
        const val THRESHOLD = .6241546869277954
        const val WEIGHTS = "2303be7a40196aafa8dc5932abcb72b688b3293790cae9ade68526483821a65b"
    }
}
