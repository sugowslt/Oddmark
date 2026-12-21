package com.sugowslt.oddmark.fiveclass

import com.sugowslt.oddmark.dashboardCardReviewThreshold
import com.sugowslt.oddmark.dashboardCardIndustryReviewLimit
import com.sugowslt.oddmark.validateDashboardCardIndustryReview

import com.sugowslt.oddmark.CardCalendarCandidateRepository
import com.sugowslt.oddmark.CardCalendarTransaction
import com.sugowslt.oddmark.AlertDomain
import com.sugowslt.oddmark.AlertPolicies
import com.sugowslt.oddmark.AlertPolicy
import com.sugowslt.oddmark.DashboardTransactionDisplay
import com.sugowslt.oddmark.dashboardCardIndustryLabel
import java.net.URI
import java.sql.Blob
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import tools.jackson.databind.JsonNode
import tools.jackson.databind.cfg.JsonNodeFeature
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DuplicateKeyException
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate
import jakarta.annotation.PreDestroy

internal data class DashboardAnalysisRequest(val hash: String, val display: DashboardTransactionDisplay)
internal data class AnalysisCommand(
    val key: String,
    val transaction: CardCalendarTransaction,
    val policyId: String?,
    val dashboard: DashboardAnalysisRequest? = null,
)
internal sealed interface AnalysisOutcome {
    data class Complete(val body: ByteArray, val displayName: String? = null) : AnalysisOutcome
    data object Conflict : AnalysisOutcome
    data object Unavailable : AnalysisOutcome
    data object TooLarge : AnalysisOutcome
    data object BadUpstream : AnalysisOutcome
    data object StorageUnconfirmed : AnalysisOutcome
    data object InProgress : AnalysisOutcome
}

internal data class SavedPageRequest(val limit: Int, val after: String?)
internal sealed interface SavedInput {
    val id: String
    data class Available(override val id: String, val transaction: Map<String, String?>) : SavedInput
    data class Corrupt(override val id: String) : SavedInput
}
internal data class SavedPage(val records: List<SavedInput>, val nextCursor: String?)
internal data class SavedRecord(val transaction: Map<String, String?>, val analysis: JsonNode)

@Repository
@ConditionalOnProperty(name = ["fraud.card-fiveclass.enabled"], havingValue = "true")
class CardFiveClassAnalysisRepository(
    private val jdbc: JdbcTemplate,
    private val reference: CardCalendarCandidateRepository,
    @Value("\${fraud.card-fiveclass.model-url:http://127.0.0.1:18081}") endpoint: String,
    private val policies: AlertPolicies = AlertPolicies(),
) {
    private val client = CardFiveClassClient(URI.create(endpoint))
    private val tx = TransactionTemplate(DataSourceTransactionManager(requireNotNull(jdbc.dataSource)))
    private data class Row(val id: String, val token: String, val state: String, val binding: ByteArray,
                           val response: ByteArray?, val configuredThreshold: Double?, val dashboardHash: String?,
                           val leaseExpired: Boolean, val displayName: String?, val amountReview: Boolean,
                           val industryReviewLimit: Long?)

    private companion object {
        const val CONFIGURED_POLICY = "configured"
        const val REFERENCE_POLICY = "current_reference"
        const val DASHBOARD_POLICY = "sensitivity_6pct_development"
        const val ANALYSIS_PATH = "/api/card/fiveclass-candidate/analyses"
        const val CONFIGURED_PATH = "$ANALYSIS_PATH/configured"
    }

    init {
        jdbc.execute("""CREATE TABLE IF NOT EXISTS card_fiveclass_analysis(
            id VARCHAR(36) PRIMARY KEY, request_key VARCHAR(64) NOT NULL UNIQUE,
            owner_token VARCHAR(36) NOT NULL, state VARCHAR(16) NOT NULL, lease_until TIMESTAMP NOT NULL,
            binding BLOB NOT NULL, binding_sha256 VARCHAR(64) NOT NULL,
            dataset_id VARCHAR(64), months CLOB, event_ids CLOB, model_request BLOB,
            model_request_sha256 VARCHAR(64), upstream BLOB, upstream_sha256 VARCHAR(64),
            status INT, content_type VARCHAR(128), response BLOB)""")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS configured_threshold DOUBLE PRECISION")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS amount_review BOOLEAN DEFAULT FALSE NOT NULL")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS industry_review_limit BIGINT")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS dashboard_request_hash VARCHAR(64)")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS display_occurred_at TIMESTAMP")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS display_name VARCHAR(80)")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS dashboard_occurred_at TIMESTAMP")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS dashboard_amount VARCHAR(512)")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS dashboard_alert BOOLEAN")
        jdbc.execute("ALTER TABLE card_fiveclass_analysis ADD COLUMN IF NOT EXISTS dashboard_history_count BIGINT")
        jdbc.execute("""CREATE INDEX IF NOT EXISTS idx_card_fiveclass_dashboard_history
            ON card_fiveclass_analysis (state, dashboard_occurred_at DESC, id DESC)""")
    }

    private fun hash(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun row(key: String): Row? = jdbc.query("""SELECT id,owner_token,state,binding,response,configured_threshold,
        dashboard_request_hash,lease_until<CURRENT_TIMESTAMP,display_name,amount_review,industry_review_limit FROM card_fiveclass_analysis WHERE request_key=?""",
        { rs, _ -> Row(rs.getString(1),rs.getString(2),rs.getString(3),rs.getBytes(4),rs.getBytes(5),
            rs.getObject(6, java.lang.Double::class.java)?.toDouble(), rs.getString(7),
            rs.getBoolean(8), rs.getString(9), rs.getBoolean(10), rs.getObject(11, java.lang.Long::class.java)?.toLong()) }, key).singleOrNull()
    internal fun find(id: String): ByteArray? = jdbc.query("SELECT response FROM card_fiveclass_analysis WHERE id=? AND state='COMPLETED'",
        { rs, _ -> rs.getBytes(1) }, id).singleOrNull()?.copyOf()

    private val retainedReader = mapper.reader().with(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    private fun bounded(blob: Blob?, limit: Int): ByteArray {
        require(blob != null && blob.length() <= limit.toLong())
        return blob.binaryStream.use { input -> input.readNBytes(limit + 1).also { require(it.size <= limit) } }
    }

    private fun strictJson(bytes: ByteArray): JsonNode {
        try {
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            return mapper.createParser(text).use { parser ->
                val node: JsonNode = retainedReader.readTree(parser)
                require(parser.nextToken() == null)
                node
            }
        } catch (e: Exception) { throw IllegalArgumentException("Invalid retained JSON", e) }
    }

    private fun binding(blob: Blob?, expectedHash: String?): Pair<Map<String, String?>, String> {
        val bytes = bounded(blob, 65536)
        require(hash(bytes) == expectedHash)
        val root = strictJson(bytes)
        require(root.isArray && root.size() == 5 && root[0].isString && root[0].stringValue() == "fiveclass-analysis-v1")
        require(root[2] == mapper.valueToTree<JsonNode>(CardFiveClassCodec.identities))
        require(root[3].isString && (root[3].stringValue() == CONFIGURED_POLICY || root[3].stringValue() in CardFiveClassCodec.policyIds))
        val policyId = root[3].stringValue()
        val path = if (policyId == CONFIGURED_POLICY) CONFIGURED_PATH else ANALYSIS_PATH
        require(root[1].isString && root[1].stringValue() == path)
        val values = root[4]
        require(values.isArray && values.size() == CardCalendarTransaction.fields.size)
        val fields = CardCalendarTransaction.fields.mapIndexed { index, name ->
            val value = values[index]
            require(value.isNull || value.isString)
            name to if (value.isNull) null else value.stringValue()
        }.toMap()
        val parsed = CardCalendarTransaction.parse(mapper.valueToTree(fields))
        require(parsed != null && parsed.fields == fields)
        return fields to policyId
    }

    internal fun page(request: SavedPageRequest): SavedPage {
        val rows = jdbc.query("""SELECT id,binding,binding_sha256 FROM card_fiveclass_analysis
            WHERE state='COMPLETED' AND (? IS NULL OR id>?) ORDER BY id LIMIT ?""", { rs, _ ->
            val id = rs.getString(1)
            try { SavedInput.Available(id, binding(rs.getBlob(2), rs.getString(3)).first) }
            catch (_: IllegalArgumentException) { SavedInput.Corrupt(id) }
        }, request.after, request.after, request.limit + 1)
        val records = rows.take(request.limit)
        return SavedPage(records, if (rows.size > request.limit) "v1:" + records.last().id else null)
    }

    internal fun record(id: String): SavedRecord? = jdbc.query("""SELECT binding,binding_sha256,response,upstream,upstream_sha256,configured_threshold,amount_review,
        industry_review_limit,dashboard_request_hash
        FROM card_fiveclass_analysis WHERE id=? AND state='COMPLETED'""", { rs, _ ->
        val (fields, policy) = binding(rs.getBlob(1), rs.getString(2))
        val analysis = strictJson(bounded(rs.getBlob(3), 131072))
        val commonFields = setOf("id", "policyId", "alert", "referenceDatasetId", "historyCount", "modelResult")
        val expectedFields = if (policy == CONFIGURED_POLICY) commonFields + setOf("policyVersion", "threshold") else commonFields
        require(analysis.isObject && analysis.properties().map { it.key }.toSet() == expectedFields)
        require(analysis["id"].isString && analysis["id"].stringValue() == id &&
            analysis["policyId"].isString && analysis["policyId"].stringValue() == policy &&
            analysis["alert"].isBoolean && analysis["referenceDatasetId"].isString &&
            analysis["referenceDatasetId"].stringValue().matches(Regex("[0-9a-f]{64}")) &&
            analysis["historyCount"].isIntegralNumber && analysis["historyCount"].canConvertToLong() &&
            analysis["historyCount"].longValue() in 0L..40000L)
        val upstream = bounded(rs.getBlob(4), 65536)
        require(hash(upstream) == rs.getString(5) && analysis["modelResult"] == strictJson(upstream))
        val model = CardFiveClassCodec.decode(upstream)
        val industryReviewLimit = rs.getObject(8, java.lang.Long::class.java)?.toLong()
        validateDashboardCardIndustryReview(industryReviewLimit, fields.getValue("통합승인금액")!!.toBigDecimal(),
            rs.getBoolean(7), rs.getString(9), policy == CONFIGURED_POLICY)
        val alert = if (policy == CONFIGURED_POLICY) {
            val saved = AlertPolicy.of(AlertDomain.CARD,
                requireNotNull(rs.getObject(6, java.lang.Double::class.java)).toDouble(), rs.getBoolean(7), industryReviewLimit)
            require(analysis["policyVersion"].isString && analysis["policyVersion"].stringValue() == saved.version &&
                analysis["threshold"].isNumber && analysis["threshold"].doubleValue() == saved.threshold)
            saved.alerts(model.riskScore.toDouble())
        } else model.policyComparisons.single { it.policyId == policy }.alert
        require(model.featureSnapshot.categorical.none { (name, value) -> name in fields && fields[name] != value } &&
            alert == analysis["alert"].booleanValue() &&
            model.observedContext.historyRowsSupplied == analysis["historyCount"].longValue())
        SavedRecord(fields, analysis)
    }, id).singleOrNull()

    internal fun replayDashboard(key: String, requestHash: String): AnalysisOutcome? {
        val existing = row(key) ?: return null
        if (existing.dashboardHash != requestHash) return AnalysisOutcome.Conflict
        return when (existing.state) {
            "COMPLETED" -> AnalysisOutcome.Complete(requireNotNull(existing.response).copyOf(), existing.displayName)
            "UNCERTAIN" -> AnalysisOutcome.StorageUnconfirmed
            "DISPATCHED" -> if (existing.leaseExpired) AnalysisOutcome.StorageUnconfirmed else AnalysisOutcome.InProgress
            else -> null
        }
    }

    internal fun execute(command: AnalysisCommand): AnalysisOutcome {
        val policyId = command.policyId ?: CONFIGURED_POLICY
        val basePolicy = if (command.dashboard == null) REFERENCE_POLICY else DASHBOARD_POLICY
        val configuredThreshold = if (command.policyId == null) policies.card(CardFiveClassCodec.policyThreshold(basePolicy)).threshold else null
        val amount = command.transaction.fields.getValue("통합승인금액")!!.toBigDecimal()
        val amountReview = command.dashboard != null && amount > dashboardCardReviewThreshold
        val industryReviewLimit = if (command.dashboard != null && configuredThreshold != null && !amountReview) {
            dashboardCardIndustryReviewLimit(command.transaction.fields)?.takeIf {
                it > 0 && it.toBigDecimal() < dashboardCardReviewThreshold && amount > it.toBigDecimal()
            }
        } else null
        val path = if (command.policyId == null) CONFIGURED_PATH else ANALYSIS_PATH
        val binding = mapper.writeValueAsBytes(listOf("fiveclass-analysis-v1", path,
            CardFiveClassCodec.identities, policyId, CardCalendarTransaction.fields.map { command.transaction.fields[it] }))
        val token = UUID.randomUUID().toString()
        val id = UUID.randomUUID().toString()
        val owner = tx.execute {
            try {
                jdbc.update("""INSERT INTO card_fiveclass_analysis(id,request_key,owner_token,state,lease_until,binding,binding_sha256,configured_threshold,dashboard_request_hash,amount_review,industry_review_limit)
                    VALUES(?,?,?,'RESERVED',DATEADD('SECOND',30,CURRENT_TIMESTAMP),?,?,?,?,?,?)""",
                    id, command.key, token, binding, hash(binding), configuredThreshold, command.dashboard?.hash, amountReview, industryReviewLimit)
                true
            } catch (_: DuplicateKeyException) { false }
        } == true
        if (!owner) {
            val existing = row(command.key) ?: return AnalysisOutcome.Unavailable
            if (existing.dashboardHash != command.dashboard?.hash) return AnalysisOutcome.Conflict
            if (command.dashboard == null && !existing.binding.contentEquals(binding)) return AnalysisOutcome.Conflict
            if (existing.state == "COMPLETED") return AnalysisOutcome.Complete(existing.response!!.copyOf(), existing.displayName)
            if (!existing.binding.contentEquals(binding)) return AnalysisOutcome.StorageUnconfirmed
            if (existing.state == "UNCERTAIN" && command.dashboard != null) return AnalysisOutcome.StorageUnconfirmed
            val takeover = jdbc.update("""UPDATE card_fiveclass_analysis SET owner_token=?,state='RESERVED',lease_until=DATEADD('SECOND',30,CURRENT_TIMESTAMP)
                WHERE request_key=? AND owner_token=? AND state IN ('RESERVED','PREPARED') AND lease_until<CURRENT_TIMESTAMP""",token,command.key,existing.token)
            if (takeover != 1) {
                if (command.dashboard == null) return AnalysisOutcome.Unavailable
                return replayDashboard(command.key, command.dashboard.hash) ?: AnalysisOutcome.InProgress
            }
        }
        val current = row(command.key) ?: return AnalysisOutcome.Unavailable
        validateDashboardCardIndustryReview(current.industryReviewLimit, amount, current.amountReview,
            current.dashboardHash, current.configuredThreshold != null)
        fun release() { jdbc.update("DELETE FROM card_fiveclass_analysis WHERE request_key=? AND owner_token=? AND state IN ('RESERVED','PREPARED')", command.key,token) }
        val snapshot = try { reference.snapshot(command.transaction,40000) } catch (_: IllegalStateException) { release(); return AnalysisOutcome.Unavailable }
        if (snapshot.events.size > 40000) { release(); return AnalysisOutcome.TooLarge }
        val request = try { CardFiveClassRequest.create(command.transaction.fields,snapshot.events.map { it.fields },snapshot.months) }
            catch (_: IllegalArgumentException) { release(); return AnalysisOutcome.Unavailable }
        val outgoing = try { encodeFiveClassRequest(request) } catch (_: CardFiveClassException) { release(); return AnalysisOutcome.TooLarge }
        val prepared = jdbc.update("""UPDATE card_fiveclass_analysis SET state='PREPARED', dataset_id=?,months=?,event_ids=?,model_request=?,model_request_sha256=?
            WHERE request_key=? AND owner_token=? AND state='RESERVED'""",snapshot.datasetId,mapper.writeValueAsString(snapshot.months),
            mapper.writeValueAsString(snapshot.events.map { it.id }),outgoing,hash(outgoing),command.key,token)
        if (prepared != 1) return AnalysisOutcome.Unavailable
        val dispatched = jdbc.update("UPDATE card_fiveclass_analysis SET state='DISPATCHED' WHERE request_key=? AND owner_token=? AND state='PREPARED'",command.key,token)
        if (dispatched != 1) return AnalysisOutcome.Unavailable
        val evidence = try { client.scorePrepared(outgoing) } catch (e: CardFiveClassException) {
            rejectModelResponse(command, token)
            return if (e.category in setOf(CardFiveClassException.Category.INVALID_RESPONSE,CardFiveClassException.Category.MEDIA_TYPE,
                    CardFiveClassException.Category.RESPONSE_TOO_LARGE,CardFiveClassException.Category.HTTP_STATUS)) AnalysisOutcome.BadUpstream else AnalysisOutcome.Unavailable
        }
        val result = evidence.result
        val expected = command.transaction.fields
        val context = result.observedContext
        if (result.featureSnapshot.categorical.any { (name,value) -> name in expected && expected[name] != value } ||
            context.historyRowsSupplied != snapshot.events.size.toLong() || context.relevantHistoryRowsUsed != snapshot.events.size.toLong() ||
            context.cardPastTransactionCount != snapshot.events.count { it.fields["카드KEY"] == command.transaction.card }.toLong() ||
            context.merchantPastTransactionCount != snapshot.events.count { it.fields["가맹점KEY"] == command.transaction.merchant }.toLong()) {
            rejectModelResponse(command, token)
            return AnalysisOutcome.BadUpstream
        }
        val configured = current.configuredThreshold?.let { AlertPolicy.of(AlertDomain.CARD, it, current.amountReview, current.industryReviewLimit) }
        val alert = if (configured != null) configured.alerts(result.riskScore.toDouble())
            else result.policyComparisons.single { it.policyId == policyId }.alert
        val raw = evidence.bytes()
        val decision = mutableMapOf<String, Any>("id" to current.id, "policyId" to policyId, "alert" to alert,
            "referenceDatasetId" to snapshot.datasetId, "historyCount" to snapshot.events.size)
        if (configured != null) {
            decision["policyVersion"] = configured.version
            decision["threshold"] = configured.threshold
        }
        val prefix = mapper.writeValueAsBytes(decision)
        val response = prefix.copyOf(prefix.size-1) + ",\"modelResult\":".toByteArray() + raw + "}".toByteArray()
        val display = command.dashboard?.display
        val occurredAt = display?.occurredAt ?: command.transaction.date.atTime(command.transaction.hour, 0)
        val upstreamHash = hash(raw)
        fun complete(): Int = jdbc.update("""UPDATE card_fiveclass_analysis SET state='COMPLETED',upstream=?,upstream_sha256=?,status=201,content_type='application/json',
                response=?,display_occurred_at=?,display_name=?,dashboard_occurred_at=?,
                dashboard_amount=?,dashboard_alert=?,dashboard_history_count=?
                WHERE request_key=? AND owner_token=? AND state IN ('DISPATCHED','UNCERTAIN')""",
                raw, upstreamHash, response, display?.occurredAt, display?.name ?: dashboardCardIndustryLabel(expected),
                occurredAt.takeIf { configured != null },
                expected.getValue("통합승인금액")!!.toBigDecimal().toPlainString().takeIf { configured != null },
                alert.takeIf { configured != null }, snapshot.events.size.takeIf { configured != null }, command.key, token)

        val completed = try {
            complete()
        } catch (failure: DataAccessException) {
            if (command.dashboard == null) throw failure
            0
        }
        if (completed == 1) return AnalysisOutcome.Complete(response.copyOf())
        if (command.dashboard == null) return AnalysisOutcome.Unavailable
        try {
            val saved = row(command.key)
            if (saved?.state == "COMPLETED" && saved.dashboardHash == command.dashboard.hash && saved.response != null) {
                return AnalysisOutcome.Complete(saved.response.copyOf(), saved.displayName)
            }
            if (saved?.token == token && complete() == 1) return AnalysisOutcome.Complete(response.copyOf())
        } catch (_: DataAccessException) {
            // Preserve an uncertain completion when the retry cannot verify storage.
        }
        return uncertainCompletion(command.key, token)
    }

    private fun rejectModelResponse(command: AnalysisCommand, token: String) {
        val sql = if (command.dashboard == null) "UPDATE card_fiveclass_analysis SET state='UNCERTAIN'"
            else "DELETE FROM card_fiveclass_analysis"
        jdbc.update("$sql WHERE request_key=? AND owner_token=? AND state='DISPATCHED'", command.key, token)
    }

    private fun uncertainCompletion(key: String, token: String): AnalysisOutcome {
        try {
            jdbc.update("UPDATE card_fiveclass_analysis SET state='UNCERTAIN' WHERE request_key=? AND owner_token=? AND state='DISPATCHED'", key, token)
        } catch (_: DataAccessException) {
            // DISPATCHED still owns the key when the database cannot record the new state.
        }
        return AnalysisOutcome.StorageUnconfirmed
    }

    @PreDestroy fun close() = client.close()
}
