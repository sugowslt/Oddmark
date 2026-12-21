package com.sugowslt.oddmark

import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.HexFormat
import java.util.Base64
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.ln1p
import kotlin.math.max
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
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
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.cfg.JsonNodeFeature

data class BankContextualDecisionPage(
    val items: List<BankContextualEvidence>,
    val nextCursor: String?,
    val totalCount: Long,
    val totalAlerts: Long,
)

/**
 * Scores a dated transaction against previously saved transactions from the
 * same sender. The legacy four-field API is intentionally a separate route.
 */
@RestController
@RequestMapping("/api/bank")
class BankContextualEventController(
    @Value("\${fraud.model-url}") private val modelUrl: String,
    private val decisions: BankDecisionRepository,
    private val contextual: BankContextualEventRepository,
    private val mapper: ObjectMapper,
    private val alertPolicies: AlertPolicies = AlertPolicies(),
    @Value("\${fraud.reports-dir:../reports}") private val reportsDir: String = "../reports",
) {
    private val reader = mapper.reader().with(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

    @PostMapping("/contextual-events", consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun scoreAndStore(
        @RequestBody body: String,
        @RequestHeader("Idempotency-Key", required = false) requestKey: String?,
    ): ResponseEntity<String> {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size !in 1..65_536) return error(HttpStatus.BAD_REQUEST, "Request body size must be 1-65536 bytes")
        if (requestKey == null || !requestKey.matches(Regex("[A-Za-z0-9._~-]{1,64}"))) {
            return error(HttpStatus.BAD_REQUEST, "Valid Idempotency-Key is required")
        }
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        replay(requestKey, hash)?.let { return it }
        val input = try {
            parseTransaction(reader.readTree(body))
        } catch (exception: JacksonException) {
            null
        } ?: return error(HttpStatus.BAD_REQUEST, "Invalid contextual bank transaction")

        return score(input, requestKey, hash)
    }

    internal fun scoreDashboard(
        input: BankContextualTransaction,
        requestKey: String,
        hash: String,
        display: DashboardTransactionDisplay,
    ): ResponseEntity<String> = score(input, requestKey, hash, display)

    internal fun activeModel(): BankContextualModel? = BankContextualModel.read(reportsDir, mapper)

    internal fun latestDashboardDate(): LocalDate? =
        contextual.latestDate(DashboardDemoCatalog.bankSourceAccount, DashboardDemoCatalog.bankSourceInstitution)

    private fun score(
        input: BankContextualTransaction,
        requestKey: String,
        hash: String,
        display: DashboardTransactionDisplay? = null,
    ): ResponseEntity<String> {
        // A fixed number of stripes bounds memory use. The file-backed H2
        // configuration permits one server process; this serializes one sender's
        // read -> model call -> save within that process.
        return senderLocks[lockIndex(input.sourceInstitution, input.sourceAccount)].withLock {
            val existing = try {
                replay(requestKey, hash)
            } catch (exception: RuntimeException) {
                if (display == null) throw exception
                return@withLock storageUnconfirmed()
            }
            existing?.let { return@withLock it }
            if (display != null && input.transactionDate.isAfter(dashboardBankToday())) {
                return@withLock error(HttpStatus.BAD_REQUEST, "Dashboard transfer date is in the future", "future_date")
            }
            val latest = contextual.latestDate(input)
            if (latest != null && input.transactionDate.isBefore(latest)) {
                return@withLock error(
                    HttpStatus.CONFLICT,
                    "A later transaction for this sender was already scored",
                    if (display == null) null else "date_order",
                )
            }
            val history = contextual.history(input, MAX_HISTORY_ROWS)
            if (history.size > MAX_HISTORY_ROWS) {
                return@withLock error(HttpStatus.PAYLOAD_TOO_LARGE, "Sender history exceeds 20000 transactions")
            }
            val priorSummary = contextual.priorSummary(input)
            val payload = mapper.writeValueAsString(mapOf(
                "transaction" to input.modelInput(),
                "history" to history.map { it.modelInput() },
                "priorSummary" to priorSummary.modelInput(),
            ))
            if (payload.toByteArray(StandardCharsets.UTF_8).size > MAX_MODEL_BODY_BYTES) {
                return@withLock error(HttpStatus.PAYLOAD_TOO_LARGE, "Sender history exceeds model request size")
            }
            val expected = activeModel()
                ?: return@withLock error(HttpStatus.SERVICE_UNAVAILABLE, "Contextual model report is unavailable")
            val request = HttpRequest.newBuilder(URI.create(modelUrl.trimEnd('/') + "/score/bank/contextual"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build()
            val response = try {
                client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
                return@withLock error(HttpStatus.SERVICE_UNAVAILABLE, "Model service unavailable")
            } catch (exception: java.io.IOException) {
                return@withLock error(HttpStatus.SERVICE_UNAVAILABLE, "Model service unavailable")
            }
            if (response.statusCode() !in 200..299) {
                return@withLock error(HttpStatus.BAD_GATEWAY, "Model service failed")
            }
            if (response.body().toByteArray(StandardCharsets.UTF_8).size > 65_536) {
                return@withLock error(HttpStatus.BAD_GATEWAY, "Invalid model response")
            }
            val model = try {
                mapper.readTree(response.body())
            } catch (exception: JacksonException) {
                return@withLock error(HttpStatus.BAD_GATEWAY, "Invalid model response")
            }
            val evidenceValues = validModelResponse(model, expected, input, history, priorSummary)
                ?: return@withLock error(HttpStatus.BAD_GATEWAY, "Invalid model response")
            val riskScore = model["riskScore"].doubleValue()
            val modelThreshold = model["threshold"].doubleValue()
            val modelVersion = model["modelVersion"].stringValue()
            val policy = if (display == null) alertPolicies.bank(modelThreshold)
                else alertPolicies.dashboardBank(modelVersion, modelThreshold, input.amount)
            val historyStatus = if (priorSummary.senderCount == 0L) "cold_start" else "local_history_unverified"
            val evidence = try {
                contextual.save(
                    transaction = input,
                    riskScore = riskScore,
                    alert = policy.alerts(riskScore),
                    threshold = policy.threshold,
                    modelVersion = modelVersion,
                    requestKey = requestKey,
                    requestHash = hash,
                    historyCount = history.size,
                    historyWindowStart = input.transactionDate.minusDays(90),
                    historyStatus = historyStatus,
                    contextStatus = model["contextStatus"].stringValue(),
                    evidenceType = model["evidenceType"].stringValue(),
                    priorSummary = priorSummary,
                    priorSummaryJson = mapper.writeValueAsString(priorSummary.modelInput()),
                    featureSchemaVersion = model["featureSchemaVersion"].stringValue(),
                    observedContextJson = mapper.writeValueAsString(evidenceValues.first),
                    observedContext = evidenceValues.first,
                    featureSnapshotJson = mapper.writeValueAsString(evidenceValues.second),
                    featureSnapshot = evidenceValues.second,
                    policyVersion = policy.version,
                    display = display,
                )
            } catch (exception: DataIntegrityViolationException) {
                if (display == null) return@withLock replay(requestKey, hash) ?: throw exception
                return@withLock dashboardSaveFailure(requestKey, hash)
            } catch (exception: RuntimeException) {
                if (display == null) throw exception
                return@withLock dashboardSaveFailure(requestKey, hash)
            }
            try {
                val stored = contextual.findEvidence(evidence.decision.id, mapper)
                    ?: error("Saved contextual evidence could not be loaded")
                ResponseEntity.status(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON)
                    .body(mapper.writeValueAsString(stored))
            } catch (exception: RuntimeException) {
                if (display == null) throw exception
                storageUnconfirmed()
            }
        }
    }

    private fun dashboardSaveFailure(key: String, hash: String): ResponseEntity<String> {
        val committed = try {
            replay(key, hash)
        } catch (_: RuntimeException) {
            null
        }
        return committed ?: storageUnconfirmed()
    }

    private fun storageUnconfirmed() =
        error(HttpStatus.SERVICE_UNAVAILABLE, "Saved contextual evidence could not be confirmed", "storage_unconfirmed")

    @GetMapping("/contextual-decisions/{id}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun evidence(@PathVariable id: String): ResponseEntity<String> {
        val decisionId = try {
            UUID.fromString(id).toString()
        } catch (exception: IllegalArgumentException) {
            return error(HttpStatus.BAD_REQUEST, "Invalid decision ID")
        }
        val found = contextual.findEvidence(decisionId, mapper)
            ?: return error(HttpStatus.NOT_FOUND, "Contextual decision not found")
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
            .body(mapper.writeValueAsString(found))
    }

    @GetMapping("/contextual-decisions", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun evidencePage(
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(required = false) alert: Boolean? = null,
        @RequestParam(required = false) cursor: String? = null,
    ): BankContextualDecisionPage {
        if (limit !in 1..100) {
            throw org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid contextual page parameters")
        }
        val pageCursor = cursor?.let { decodeCursor(it) }
        val rows = contextual.findEvidencePage(limit + 1, alert, pageCursor, mapper)
        val items = rows.take(limit)
        val next = if (rows.size > limit) items.last().decision.let { encodeCursor(it.createdAt, it.id) } else null
        val totals = contextual.totals()
        return BankContextualDecisionPage(items, next, totals.first, totals.second)
    }

    private fun encodeCursor(createdAt: OffsetDateTime, id: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString("$createdAt|$id".toByteArray(StandardCharsets.UTF_8))

    private fun decodeCursor(cursor: String): BankDecisionCursor {
        if (cursor.length !in 1..256) {
            throw org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid contextual cursor")
        }
        val parts = try {
            String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split('|')
        } catch (exception: IllegalArgumentException) {
            throw org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid contextual cursor")
        }
        if (parts.size != 2) {
            throw org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid contextual cursor")
        }
        val createdAt = try {
            OffsetDateTime.parse(parts[0])
        } catch (exception: DateTimeParseException) {
            throw org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid contextual cursor")
        }
        val id = try {
            UUID.fromString(parts[1]).toString()
        } catch (exception: IllegalArgumentException) {
            throw org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid contextual cursor")
        }
        return BankDecisionCursor(createdAt, id)
    }

    private fun parseTransaction(node: JsonNode?): BankContextualTransaction? {
        if (node == null || !node.isObject || node.properties().map { it.key }.toSet() != TRANSACTION_FIELDS) return null
        val ids = listOf("출금계좌일련번호", "입금계좌일련번호", "출금금융회사일련번호", "입금금융회사일련번호")
        if (ids.any { node[it]?.isString != true || !node[it].stringValue().matches(IDENTIFIER) }) return null
        val amount = node["거래금액"]
        val hour = node["거래시간대"]
        val fund = node["자금구분"]
        val channel = node["매체구분"]
        val date = node["거래일자"]
        if (amount?.isNumber != true || hour?.isNumber != true || fund?.isString != true ||
            channel?.isString != true || date?.isString != true) return null
        val value = amount.decimalValue()
        if (value < BigDecimal.ZERO || value >= MAX_AMOUNT || value.stripTrailingZeros().scale() > 2 ||
            hour.doubleValue() !in HOUR_CODES || fund.stringValue() !in FUND_TYPES ||
            channel.stringValue() !in CHANNELS) return null
        val transactionDate = try {
            LocalDate.parse(date.stringValue(), DATE_FORMAT)
        } catch (exception: DateTimeParseException) {
            return null
        }
        return BankContextualTransaction(
            sourceAccount = node["출금계좌일련번호"].stringValue(),
            destinationAccount = node["입금계좌일련번호"].stringValue(),
            sourceInstitution = node["출금금융회사일련번호"].stringValue(),
            destinationInstitution = node["입금금융회사일련번호"].stringValue(),
            fundType = fund.stringValue(),
            amount = value,
            timeBucket = hour.intValue(),
            channel = channel.stringValue(),
            transactionDate = transactionDate,
        )
    }

    private fun validModelResponse(
        model: JsonNode?, expectedModel: BankContextualModel, transaction: BankContextualTransaction,
        history: List<BankContextualTransaction>, priorSummary: BankPriorSummary,
    ): Pair<Map<String, Double>, Map<String, Double>>? {
        if (model == null || !model.isObject) return null
        val risk = model["riskScore"]
        val alert = model["alert"]
        val threshold = model["threshold"]
        val version = model["modelVersion"]
        val schema = model["featureSchemaVersion"]
        val count = model["historyCount"]
        val window = model["historyWindowStart"]
        val context = model["contextStatus"]
        val evidenceType = model["evidenceType"]
        val observed = model["observedContext"]
        val snapshot = model["featureSnapshot"]
        if (risk?.isNumber != true || alert?.isBoolean != true || threshold?.isNumber != true ||
            version?.isString != true || schema?.isString != true || count?.isNumber != true ||
            window?.isString != true || context?.isString != true || evidenceType?.isString != true ||
            observed?.isObject != true || snapshot?.isObject != true) return null
        if (!risk.doubleValue().isFinite() || risk.doubleValue() !in 0.0..1.0 ||
            threshold.doubleValue() != expectedModel.threshold ||
            alert.booleanValue() != (risk.doubleValue() >= threshold.doubleValue()) ||
            version.stringValue() != expectedModel.version || schema.stringValue() != BankContextualModel.SCHEMA ||
            count.decimalValue().compareTo(BigDecimal.valueOf(history.size.toLong())) != 0 ||
            window.stringValue() != transaction.transactionDate.minusDays(90).format(DATE_FORMAT)) return null
        val expectedContext = if (priorSummary.senderCount == 0L) "cold_start" else "history_provided"
        if (context.stringValue() != expectedContext ||
            evidenceType.stringValue() != "observed transaction history; not a causal explanation") return null
        val observedValues = observed.properties().toList()
        if (observedValues.map { it.key }.toSet() != OBSERVED_CONTEXT_FIELDS ||
            observedValues.any { !it.value.isNumber || !it.value.doubleValue().isFinite() || it.value.doubleValue() < 0 }) return null
        // The explanation shown to a reviewer must agree with the server's
        // recorded history, independently of the model's response.
        val expectedObserved = observedContext(transaction, history, priorSummary)
        if (observedValues.any { (name, value) ->
                val expected = expectedObserved.getValue(name)
                abs(value.doubleValue() - expected) > max(1.0, abs(expected)) * 1e-8
            }) return null
        val values = snapshot.properties().toList()
        if (values.map { it.key }.toSet() != FEATURE_FIELDS ||
            values.any { !it.value.isNumber || !it.value.doubleValue().isFinite() }) return null
        // Audit only the transaction facts and counts already known to the server.
        // The Python service owns the learned encodings, ratios and model score.
        val sameInstitution = if (transaction.sourceInstitution == transaction.destinationInstitution) 1.0 else 0.0
        if (snapshot["time_bucket"].doubleValue() != transaction.timeBucket.toDouble() ||
            snapshot["day_of_week"].doubleValue() != (transaction.transactionDate.dayOfWeek.value - 1).toDouble() ||
            snapshot["same_institution"].doubleValue() != sameInstitution ||
            snapshot["days_since_sender"].doubleValue() != expectedObserved.getValue("daysSinceLastSender") ||
            snapshot["days_since_recipient"].doubleValue() != expectedObserved.getValue("daysSinceLastRecipient")) return null
        // The evidence snapshot preserves doubles even though the scoring vector uses float32.
        fun matchesLog(name: String, value: Double) = abs(snapshot[name].doubleValue() - ln1p(value)) <= 1e-12
        if (!matchesLog("amount_log", transaction.amount.toDouble()) ||
            !matchesLog("recipient_bank_all_count_log", priorSummary.recipientBankCount.toDouble()) ||
            COUNT_LOG_SOURCES.any { (feature, source) -> !matchesLog(feature, expectedObserved.getValue(source)) }) return null
        return observedValues.associate { it.key to it.value.doubleValue() } to
            values.associate { it.key to it.value.doubleValue() }
    }

    private fun observedContext(
        transaction: BankContextualTransaction, history: List<BankContextualTransaction>, summary: BankPriorSummary,
    ): Map<String, Double> {
        val recent7 = history.filter { !it.transactionDate.isBefore(transaction.transactionDate.minusDays(7)) }
        val recent30 = history.filter { !it.transactionDate.isBefore(transaction.transactionDate.minusDays(30)) }
        val sameRecipient = history.filter { it.destinationAccount == transaction.destinationAccount && it.destinationInstitution == transaction.destinationInstitution }
        fun mean(rows: List<BankContextualTransaction>): Double =
            if (rows.isEmpty()) 0.0 else rows.sumOf { it.amount }.toDouble() / rows.size
        fun age(rows: List<BankContextualTransaction>): Double =
            rows.maxOfOrNull { it.transactionDate }?.let { ChronoUnit.DAYS.between(it, transaction.transactionDate).toDouble() } ?: 91.0
        return mapOf(
            "sender7dCount" to recent7.size.toDouble(),
            "sender30dCount" to recent30.size.toDouble(),
            "sender90dCount" to history.size.toDouble(),
            "sender30dMeanAmount" to mean(recent30),
            "sender90dMeanAmount" to mean(history),
            "sender90dMaxAmount" to (history.maxOfOrNull { it.amount }?.toDouble() ?: 0.0),
            "distinctRecipients90d" to history.map { it.destinationInstitution to it.destinationAccount }.toSet().size.toDouble(),
            "recipient90dCount" to sameRecipient.size.toDouble(),
            "recipientBank90dCount" to history.count { it.destinationInstitution == transaction.destinationInstitution }.toDouble(),
            "senderLifetimeCount" to summary.senderCount.toDouble(),
            "senderLifetimeMeanAmount" to (if (summary.senderCount == 0L) 0.0 else summary.senderAmountSum.toDouble() / summary.senderCount),
            "senderLifetimeMaxAmount" to summary.senderAmountMax.toDouble(),
            "distinctRecipientsLifetime" to summary.distinctRecipients.toDouble(),
            "recipientLifetimeCount" to summary.recipientCount.toDouble(),
            "daysSinceLastSender" to age(history),
            "daysSinceLastRecipient" to age(sameRecipient),
        )
    }

    private fun replay(key: String, hash: String): ResponseEntity<String>? {
        val stored = decisions.findByRequestKey(key) ?: return null
        if (stored.requestHash != hash) return error(HttpStatus.CONFLICT, "Idempotency-Key was used with a different request")
        val evidence = contextual.findEvidence(stored.decision.id, mapper)
            ?: return error(HttpStatus.CONFLICT, "Idempotency-Key belongs to a different bank API")
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(evidence))
    }

    private fun error(status: HttpStatus, message: String, code: String? = null): ResponseEntity<String> =
        ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
            .body(mapper.writeValueAsString(if (code == null) mapOf("error" to message) else mapOf("error" to message, "code" to code)))

    private companion object {
        val TRANSACTION_FIELDS = setOf(
            "출금계좌일련번호", "입금계좌일련번호", "출금금융회사일련번호", "입금금융회사일련번호",
            "자금구분", "거래금액", "거래시간대", "매체구분", "거래일자",
        )
        val IDENTIFIER = Regex("[A-Za-z0-9._~-]{1,64}")
        val HOUR_CODES = (0..21 step 3).map(Int::toDouble).toSet()
        val FUND_TYPES = setOf("0", "1", "3", "4")
        val CHANNELS = (1..7).map(Int::toString).toSet()
        val OBSERVED_CONTEXT_FIELDS = setOf(
            "sender7dCount", "sender30dCount", "sender90dCount", "sender30dMeanAmount",
            "sender90dMeanAmount", "sender90dMaxAmount", "distinctRecipients90d",
            "recipient90dCount", "recipientBank90dCount", "senderLifetimeCount",
            "senderLifetimeMeanAmount", "senderLifetimeMaxAmount", "distinctRecipientsLifetime",
            "recipientLifetimeCount", "daysSinceLastSender", "daysSinceLastRecipient",
        )
        val COUNT_LOG_SOURCES = mapOf(
            "sender_7d_count_log" to "sender7dCount",
            "sender_30d_count_log" to "sender30dCount",
            "sender_90d_count_log" to "sender90dCount",
            "sender_90d_distinct_recipients_log" to "distinctRecipients90d",
            "recipient_90d_count_log" to "recipient90dCount",
            "recipient_bank_90d_count_log" to "recipientBank90dCount",
            "sender_all_count_log" to "senderLifetimeCount",
            "sender_all_distinct_recipients_log" to "distinctRecipientsLifetime",
            "recipient_all_count_log" to "recipientLifetimeCount",
        )
        val FEATURE_FIELDS = setOf(
            "amount_log", "time_bucket", "fund_code", "channel_code", "same_institution", "day_of_week",
            "sender_7d_count_log", "sender_30d_count_log", "sender_90d_count_log",
            "sender_30d_mean_amount_log", "sender_90d_mean_amount_log", "sender_90d_max_amount_log",
            "amount_to_30d_mean", "amount_to_90d_mean", "amount_to_90d_max",
            "sender_90d_distinct_recipients_log", "recipient_90d_count_log", "recipient_bank_90d_count_log",
            "same_channel_90d_share", "same_fund_90d_share", "same_time_90d_share", "days_since_sender", "days_since_recipient",
            "sender_all_count_log", "sender_all_mean_amount_log", "sender_all_max_amount_log", "amount_to_all_mean", "amount_to_all_max",
            "sender_all_distinct_recipients_log", "recipient_all_count_log", "recipient_bank_all_count_log",
            "same_channel_all_share", "same_fund_all_share", "days_since_first_sender", "days_since_last_sender_all", "days_since_last_recipient_all",
        )
        val MAX_AMOUNT = BigDecimal("100000000000000000")
        val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT)
        const val MAX_HISTORY_ROWS = 20_000
        const val MAX_MODEL_BODY_BYTES = 4 * 1024 * 1024
        val senderLocks = Array(256) { ReentrantLock() }
        fun lockIndex(institution: String, account: String): Int = ((institution to account).hashCode() and Int.MAX_VALUE) % senderLocks.size
    }
}
