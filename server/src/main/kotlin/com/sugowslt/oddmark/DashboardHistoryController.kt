package com.sugowslt.oddmark

import java.security.MessageDigest
import java.sql.Blob
import java.sql.ResultSet
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.stereotype.Repository
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

internal data class DashboardHistoryItem(
    val id: String,
    val type: String,
    val occurredAt: String,
    val amount: String,
    val displayName: String?,
    val alert: Boolean,
    val timePrecision: String,
    val limitations: List<String>,
)

internal data class DashboardHistoryDetail(
    val id: String,
    val type: String,
    val occurredAt: String,
    val amount: String,
    val displayName: String?,
    val alert: Boolean,
    val timePrecision: String,
    val limitations: List<String>,
    val score: Double,
    val threshold: Double,
    val policyVersion: String?,
    val historyCount: Long,
    val historyWindowStart: String? = null,
    val cardHistoryCount: Long? = null,
    val merchantHistoryCount: Long? = null,
    val senderLifetimeCount: Long? = null,
    val recipientLifetimeCount: Long? = null,
)

internal data class DashboardHistoryPage(
    val items: List<DashboardHistoryItem>,
    val page: Int,
    val size: Int,
    val totalCount: Int,
    val alertCount: Int,
)

@RestController
@RequestMapping("/api/dashboard/history")
internal class DashboardHistoryController(private val history: DashboardHistoryRepository) {
    @GetMapping
    fun list(
        @RequestParam(required = false) type: String?,
        @RequestParam(required = false) alert: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): DashboardHistoryPage {
        if ((type != null && type !in TYPES) || page < 0 || size !in 1..100) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid history filter or page")
        }
        val alertFilter = alert?.toBooleanStrictOrNull()
        if (alert != null && alertFilter == null) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid history alert filter")
        }
        return readHistory { history.list(type, alertFilter, page, size) }
    }

    @GetMapping("/{type}/{id}")
    fun detail(@PathVariable type: String, @PathVariable id: String): DashboardHistoryDetail {
        val canonicalId = runCatching { UUID.fromString(id).toString() }.getOrNull()
        if (type !in TYPES || canonicalId != id) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid history type or ID")
        }
        return readHistory { history.detail(type, id) }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Decision not found")
    }

    private fun <T> readHistory(read: () -> T): T = try {
        read()
    } catch (exception: DataAccessException) {
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Decision history unavailable", exception)
    } catch (exception: InvalidHistoryRecord) {
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Saved decision could not be verified", exception)
    }

    private companion object {
        val TYPES = setOf("card", "bank")
    }
}

@Repository
internal class DashboardHistoryRepository(
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
    private val contextualEvents: BankContextualEventRepository,
) {
    private val legacyCards = ConcurrentHashMap<String, DashboardHistoryItem>()
    private val readTransaction = TransactionTemplate(DataSourceTransactionManager(requireNotNull(jdbc.dataSource))).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }
    private val itemOrder = compareByDescending<DashboardHistoryItem> { it.occurredAt }
        .thenBy { it.type }.thenByDescending { it.id }

    fun list(type: String?, alert: Boolean?, page: Int, size: Int): DashboardHistoryPage = checkNotNull(
        readTransaction.execute { listWithinSnapshot(type, alert, page, size) },
    )

    private fun listWithinSnapshot(type: String?, alert: Boolean?, page: Int, size: Int): DashboardHistoryPage {
        val cardColumns = if (type != "bank") columns("CARD_FIVECLASS_ANALYSIS") else emptySet()
        val hasCardProjection = "DASHBOARD_ALERT" in cardColumns
        val legacy = legacyCardItems(cardColumns, hasCardProjection).filter { alert == null || it.alert == alert }
        val sources = listOfNotNull(
            if (hasCardProjection) cardProjectionSql(cardColumns) else null,
            if (type != "card") bankProjectionSql(columns("BANK_CONTEXTUAL_EVENT")) else null,
        )
        if (sources.isEmpty()) {
            val offset = (page.toLong() * size).coerceAtMost(legacy.size.toLong()).toInt()
            return DashboardHistoryPage(legacy.sortedWith(itemOrder).drop(offset).take(size), page, size,
                legacy.size, legacy.count { it.alert })
        }

        val from = "FROM (${sources.joinToString(" UNION ALL ")}) history"
        val filter = if (alert != null) "WHERE alert = ?" else ""
        val params = listOfNotNull(alert)
        val counts = jdbc.query(
            "SELECT COUNT(*), COUNT(CASE WHEN alert THEN 1 END) $from $filter",
            RowMapper { row, _ -> row.getInt(1) to row.getInt(2) },
            *params.toTypedArray(),
        ).single()
        val total = counts.first + legacy.size
        val alertCount = counts.second + legacy.count { it.alert }
        val offset = page.toLong() * size
        if (offset >= total) return DashboardHistoryPage(emptyList(), page, size, total, alertCount)

        // A skipped modern row precedes the requested page even if every legacy row sorts before it.
        val overlap = minOf(offset, legacy.size.toLong())
        val modern = jdbc.query(
            """SELECT id, kind, occurred_at, amount, display_name, alert, exact_time, history_count,
                      transaction_date, context_status, amount_review, industry_review_limit
               $from $filter ORDER BY occurred_at DESC, kind, id DESC LIMIT ? OFFSET ?""".trimIndent(),
            RowMapper { row, _ -> projectionItem(row) },
            *(params + listOf(size + overlap, offset - overlap)).toTypedArray(),
        )
        val items = (modern + legacy).sortedWith(itemOrder).drop(overlap.toInt()).take(size)
        return DashboardHistoryPage(items, page, size, total, alertCount)
    }

    private fun legacyCardItems(columns: Set<String>, hasProjection: Boolean): List<DashboardHistoryItem> {
        if ("CONFIGURED_THRESHOLD" !in columns) return emptyList()
        val missingProjection = if (hasProjection) "AND dashboard_alert IS NULL" else ""
        val ids = jdbc.queryForList(
            """SELECT id FROM card_fiveclass_analysis
               WHERE state = 'COMPLETED' AND configured_threshold IS NOT NULL $missingProjection""".trimIndent(),
            String::class.java,
        )
        val active = ids.toSet()
        legacyCards.keys.retainAll(active)
        return ids.map { id ->
            legacyCards.computeIfAbsent(id) {
                cardRecords(id, columns) { item, _ -> item }.single()
            }
        }
    }

    private fun bankProjectionSql(columns: Set<String>): String {
        val time = displayColumn(columns, "display_occurred_at")
        val name = displayColumn(columns, "display_name")
        return """SELECT d.id, 'bank' AS kind, COALESCE($time, DATEADD(HOUR, d.time_bucket, CAST(e.transaction_date AS TIMESTAMP))) AS occurred_at,
                  CAST(d.amount AS VARCHAR) AS amount, $name AS display_name, d.alert, ($time IS NOT NULL) AS exact_time,
                  e.history_count, e.transaction_date, e.context_status,
                  COALESCE(d.policy_version LIKE '%${AlertPolicy.amountReviewSuffix}', FALSE) AS amount_review,
                  CAST(NULL AS BIGINT) AS industry_review_limit
           FROM bank_contextual_event e JOIN bank_decision d ON d.id = e.decision_id""".trimIndent()
    }

    private fun projectionItem(row: ResultSet): DashboardHistoryItem {
        val kind = row.getString("kind")
        val exact = row.getBoolean("exact_time")
        val amount = row.getString("amount")
        val limitations = if (kind == "card") dashboardCardLimitations(row.getLong("history_count"))
        else dashboardBankLimitations(BankSupportAssessment.assess(
            amount.toBigDecimal(), row.getObject("transaction_date", LocalDate::class.java),
            row.getString("context_status"), false,
        ))
        return DashboardHistoryItem(
            row.getString("id"), kind, dateTime(row.getObject("occurred_at", LocalDateTime::class.java)),
            amount, row.getString("display_name"), row.getBoolean("alert"),
            if (exact) "exact" else if (kind == "card") "hour" else "three_hour",
            limitations + dashboardAmountReviewNotes(row.getBoolean("amount_review")) +
                dashboardIndustryReviewNotes(row.getObject("industry_review_limit", java.lang.Long::class.java)?.toLong(), row.getString("display_name")),
        )
    }

    fun detail(type: String, id: String): DashboardHistoryDetail? {
        if (type == "card") {
            return cardRecords(id, columns("CARD_FIVECLASS_ANALYSIS")) { item, analysis ->
                val modelResult = analysis.path("modelResult")
                val observed = modelResult.path("observedContext")
                item.detail(
                    score = modelResult.path("riskScore").doubleValue(),
                    threshold = analysis.path("threshold").doubleValue(),
                    policyVersion = analysis.path("policyVersion").stringValue(),
                    historyCount = analysis.path("historyCount").longValue(),
                    cardHistoryCount = checkedCount(observed, "card_past_transaction_count"),
                    merchantHistoryCount = checkedCount(observed, "merchant_past_transaction_count"),
                )
            }.singleOrNull()
        }
        val item = jdbc.query(
            "${bankProjectionSql(columns("BANK_CONTEXTUAL_EVENT"))} WHERE d.id = ?",
            RowMapper { row, _ -> projectionItem(row) },
            id,
        ).singleOrNull() ?: return null
        val evidence = parseStored { requireNotNull(contextualEvents.findEvidence(id, mapper)) }
        return item.detail(
            score = evidence.decision.riskScore,
            threshold = evidence.decision.threshold,
            policyVersion = evidence.decision.policyVersion,
            historyCount = evidence.historyCount.toLong(),
            historyWindowStart = evidence.historyWindowStart.toString(),
            senderLifetimeCount = evidence.priorSummary.senderCount,
            recipientLifetimeCount = evidence.priorSummary.recipientCount,
        )
    }

    private fun <T> cardRecords(id: String, columns: Set<String>, project: (DashboardHistoryItem, JsonNode) -> T): List<T> {
        if ("CONFIGURED_THRESHOLD" !in columns) return emptyList()
        return jdbc.query(
            """SELECT id, binding, binding_sha256, response, configured_threshold,
                      ${displayColumn(columns, "amount_review")} AS amount_review,
                      ${displayColumn(columns, "industry_review_limit")} AS industry_review_limit,
                      ${displayColumn(columns, "dashboard_request_hash")} AS dashboard_request_hash,
                      ${displayColumns(columns)}
               FROM card_fiveclass_analysis
               WHERE state = 'COMPLETED' AND configured_threshold IS NOT NULL AND id = ?""".trimIndent(),
            RowMapper { row, _ -> parseStored { cardRecord(row, project) } },
            id,
        )
    }

    private fun <T> cardRecord(row: ResultSet, project: (DashboardHistoryItem, JsonNode) -> T): T {
        val id = row.getString("id")
        val bytes = bounded(row.getBlob("binding"), 65_536)
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        require(hash == row.getString("binding_sha256"))
        val binding = mapper.readTree(bytes)
        require(binding.isArray && binding.size() == 5 && binding[0].stringValue() == "fiveclass-analysis-v1")
        require(binding[3].stringValue() == "configured")
        val fields = binding[4]
        require(fields.isArray && fields.size() == CardCalendarTransaction.fields.size)
        fun boundField(name: String): String? = fields[CardCalendarTransaction.fields.indexOf(name)].stringValue()
        val date = LocalDate.parse(requireNotNull(boundField("승인일자")), DateTimeFormatter.BASIC_ISO_DATE)
        val hour = requireNotNull(boundField("승인시간대")).toInt()
        val amount = requireNotNull(boundField("통합승인금액")).toBigDecimal()
        val analysis = mapper.readTree(bounded(row.getBlob("response"), 131_072))
        val score = analysis.path("modelResult").path("riskScore")
        val threshold = analysis.path("threshold")
        val alert = analysis.path("alert")
        val version = analysis.path("policyVersion")
        val amountReview = row.getBoolean("amount_review")
        val industryReviewLimit = row.getObject("industry_review_limit", java.lang.Long::class.java)?.toLong()
        validateDashboardCardIndustryReview(industryReviewLimit, amount, amountReview, row.getString("dashboard_request_hash"), true)
        val savedPolicy = AlertPolicy.of(AlertDomain.CARD, row.getDouble("configured_threshold"), amountReview, industryReviewLimit)
        require(analysis.path("id").stringValue() == id && analysis.path("policyId").stringValue() == "configured")
        require(score.isNumber && score.doubleValue() in 0.0..1.0 && threshold.isNumber &&
            threshold.doubleValue() == row.getDouble("configured_threshold") && alert.isBoolean &&
            alert.booleanValue() == savedPolicy.alerts(score.floatValue().toDouble()) &&
            version.isString && version.stringValue().isNotBlank())
        if (industryReviewLimit != null || version.stringValue().contains(AlertPolicy.industryReviewSuffix)) {
            require(version.stringValue() == savedPolicy.version)
        } else {
            require(amountReview == version.stringValue().endsWith(AlertPolicy.amountReviewSuffix))
        }
        val historyCount = checkedCount(analysis, "historyCount")
        val occurredAt = row.getObject("display_occurred_at", LocalDateTime::class.java)
        val knownIndustry = row.getString("display_name") ?: dashboardCardIndustryLabel(
            listOf("국내해외여부", "승인거래코드", "가맹점승인업종코드").associateWith(::boundField),
        )
        return project(
            DashboardHistoryItem(
                id, "card", dateTime(occurredAt ?: date.atTime(hour, 0)),
                amount.toPlainString(), knownIndustry, alert.booleanValue(),
                if (occurredAt != null) "exact" else "hour",
                dashboardCardLimitations(historyCount) + dashboardAmountReviewNotes(amountReview) +
                    dashboardIndustryReviewNotes(industryReviewLimit, knownIndustry),
            ),
            analysis,
        )
    }

    private fun columns(table: String): Set<String> = jdbc.queryForList(
        """SELECT column_name FROM information_schema.columns
           WHERE table_schema = SCHEMA() AND table_name = ?""".trimIndent(),
        String::class.java,
        table,
    ).toSet()

    // Databases saved before the dashboard accepted a local timestamp or display name omit these columns.
    private fun displayColumns(columns: Set<String>): String =
        listOf("display_occurred_at", "display_name").joinToString(", ") { column ->
            "${displayColumn(columns, column)} AS $column"
        }

    private fun displayColumn(columns: Set<String>, name: String): String = if (name.uppercase() in columns) name else "NULL"

    private fun bounded(blob: Blob?, limit: Int): ByteArray {
        require(blob != null && blob.length() in 1..limit.toLong())
        return blob.binaryStream.use { input -> input.readNBytes(limit + 1).also { require(it.size <= limit) } }
    }

    private fun checkedCount(node: JsonNode, field: String): Long = node.path(field).let {
        require(it.isIntegralNumber && it.canConvertToLong() && it.longValue() >= 0)
        it.longValue()
    }

    private fun dateTime(value: LocalDateTime): String = value.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)

    private fun <T> parseStored(parse: () -> T): T = try {
        parse()
    } catch (exception: IllegalArgumentException) {
        throw InvalidHistoryRecord(exception)
    } catch (exception: JacksonException) {
        throw InvalidHistoryRecord(exception)
    } catch (exception: java.time.DateTimeException) {
        throw InvalidHistoryRecord(exception)
    }

    private fun DashboardHistoryItem.detail(
        score: Double,
        threshold: Double,
        policyVersion: String?,
        historyCount: Long,
        historyWindowStart: String? = null,
        cardHistoryCount: Long? = null,
        merchantHistoryCount: Long? = null,
        senderLifetimeCount: Long? = null,
        recipientLifetimeCount: Long? = null,
    ) = DashboardHistoryDetail(
        id, type, occurredAt, amount, displayName, alert, timePrecision, limitations,
        score, threshold, policyVersion, historyCount, historyWindowStart,
        cardHistoryCount, merchantHistoryCount, senderLifetimeCount, recipientLifetimeCount,
    )

    private companion object {
        fun cardProjectionSql(columns: Set<String>): String {
            val amountReview = if ("AMOUNT_REVIEW" in columns) "amount_review" else "FALSE"
            val industryReviewLimit = if ("INDUSTRY_REVIEW_LIMIT" in columns) "industry_review_limit" else "CAST(NULL AS BIGINT)"
            return """SELECT id, 'card' AS kind, dashboard_occurred_at AS occurred_at,
                  dashboard_amount AS amount, display_name, dashboard_alert AS alert,
                  (display_occurred_at IS NOT NULL) AS exact_time, dashboard_history_count AS history_count,
                  CAST(NULL AS DATE) AS transaction_date, CAST(NULL AS VARCHAR) AS context_status, $amountReview AS amount_review,
                  $industryReviewLimit AS industry_review_limit
           FROM card_fiveclass_analysis
           WHERE state = 'COMPLETED' AND configured_threshold IS NOT NULL AND dashboard_alert IS NOT NULL""".trimIndent()
        }
    }
}

private class InvalidHistoryRecord(cause: Exception) : RuntimeException(cause)

internal fun dashboardCardLimitations(historyCount: Long): List<String> =
    if (historyCount == 0L) listOf("거래 시점 이전에 참조할 카드·가맹점 이력이 없습니다.") else emptyList()

internal fun dashboardAmountReviewNotes(required: Boolean): List<String> =
    if (required) listOf("고액 거래 검토 기준을 넘어 모델 점수와 별도로 검토가 필요합니다.") else emptyList()

internal fun dashboardAmountReviewNotes(policyVersion: String?): List<String> =
    dashboardAmountReviewNotes(policyVersion?.endsWith(AlertPolicy.amountReviewSuffix) == true)

internal fun dashboardIndustryReviewLimitFromVersion(policyVersion: String?): Long? =
    policyVersion?.substringAfter(AlertPolicy.industryReviewSuffix, "")?.toLongOrNull()?.takeIf { it > 0 }

internal fun dashboardIndustryReviewNotes(limit: Long?, displayName: String? = null): List<String> =
    if (limit == null) emptyList() else listOf(
        "${displayName?.takeIf { it.isNotBlank() } ?: "해당 업종"}의 같은 결제 경로에서 관측한 정상 거래 상한(${String.format(Locale.US, "%,d", limit)}원)을 넘어 검토가 필요합니다.",
    )

internal fun dashboardBankLimitations(assessment: BankSupportAssessment): List<String> =
    assessment.reasons.mapNotNull { reason ->
        when (reason) {
            "amount_outside_fit_range" -> "모델이 관찰한 금액 범위를 벗어납니다."
            "cold_context" -> "거래 시점 이전에 참조할 출금 이력이 없습니다."
            "date_outside_retrospective_evaluation" -> "${assessment.validationYear}년 모델 평가 기간을 벗어납니다."
            else -> null
        }
    }
