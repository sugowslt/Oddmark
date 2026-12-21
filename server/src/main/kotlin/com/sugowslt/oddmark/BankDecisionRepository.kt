package com.sugowslt.oddmark

import com.fasterxml.jackson.annotation.JsonIgnore
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository

data class BankDecision(
    val id: String,
    val createdAt: OffsetDateTime,
    val amount: BigDecimal,
    val timeBucket: Int,
    val fundType: String,
    val channel: String,
    val riskScore: Double,
    val alert: Boolean,
    val threshold: Double,
    val modelVersion: String,
    @get:JsonIgnore val policyVersion: String? = null,
)

data class BankMonitoringDecision(
    val createdAt: OffsetDateTime,
    val amount: BigDecimal,
    val timeBucket: Int,
    val fundType: String,
    val channel: String,
    val riskScore: Double,
    val alert: Boolean,
    val modelVersion: String,
)

data class BankStoredRequest(
    val decision: BankDecision,
    val requestHash: String,
)

data class BankDecisionCursor(
    val createdAt: OffsetDateTime,
    val id: String,
)

@Repository
class BankDecisionRepository(private val jdbc: JdbcTemplate) {
    private val rowMapper = RowMapper { result: ResultSet, _: Int ->
        BankDecision(
            id = result.getString("id"),
            createdAt = result.getObject("created_at", OffsetDateTime::class.java),
            amount = result.getBigDecimal("amount"),
            timeBucket = result.getInt("time_bucket"),
            fundType = result.getString("fund_type"),
            channel = result.getString("channel"),
            riskScore = result.getDouble("risk_score"),
            alert = result.getBoolean("alert"),
            threshold = result.getDouble("threshold"),
            modelVersion = result.getString("model_version"),
            policyVersion = result.getString("policy_version"),
        )
    }
    private val monitoringRowMapper = RowMapper { result: ResultSet, _: Int ->
        BankMonitoringDecision(
            createdAt = result.getObject("created_at", OffsetDateTime::class.java),
            amount = result.getBigDecimal("amount"),
            timeBucket = result.getInt("time_bucket"),
            fundType = result.getString("fund_type"),
            channel = result.getString("channel"),
            riskScore = result.getDouble("risk_score"),
            alert = result.getBoolean("alert"),
            modelVersion = result.getString("model_version"),
        )
    }

    fun save(
        amount: BigDecimal,
        timeBucket: Int,
        fundType: String,
        channel: String,
        riskScore: Double,
        alert: Boolean,
        threshold: Double,
        modelVersion: String,
        createdAt: OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC),
        requestKey: String? = null,
        requestHash: String? = null,
        policyVersion: String? = null,
    ): BankDecision {
        val decision = BankDecision(
            id = UUID.randomUUID().toString(),
            createdAt = createdAt,
            amount = amount,
            timeBucket = timeBucket,
            fundType = fundType,
            channel = channel,
            riskScore = riskScore,
            alert = alert,
            threshold = threshold,
            modelVersion = modelVersion,
            policyVersion = policyVersion,
        )
        jdbc.update(
            """INSERT INTO bank_decision
                (id, created_at, amount, time_bucket, fund_type, channel, risk_score, alert, threshold, model_version, request_key, request_hash, policy_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".trimIndent(),
            decision.id,
            decision.createdAt,
            decision.amount,
            decision.timeBucket,
            decision.fundType,
            decision.channel,
            decision.riskScore,
            decision.alert,
            decision.threshold,
            decision.modelVersion,
            requestKey,
            requestHash,
            decision.policyVersion,
        )
        return decision
    }

    fun findByRequestKey(key: String): BankStoredRequest? = jdbc.query(
        """SELECT id, created_at, amount, time_bucket, fund_type, channel,
                  risk_score, alert, threshold, model_version, request_hash, policy_version
           FROM bank_decision
           WHERE request_key = ?""".trimIndent(),
        RowMapper { result: ResultSet, index: Int ->
            BankStoredRequest(rowMapper.mapRow(result, index), result.getString("request_hash"))
        },
        key,
    ).singleOrNull()

    fun findAlerts(limit: Int): List<BankDecision> = jdbc.query(
        """SELECT id, created_at, amount, time_bucket, fund_type, channel,
                  risk_score, alert, threshold, model_version, policy_version
           FROM bank_decision
           WHERE alert = TRUE
           ORDER BY created_at DESC
           LIMIT ?""".trimIndent(),
        rowMapper,
        limit,
    )

    fun findDecisions(limit: Int, alert: Boolean?, before: BankDecisionCursor?): List<BankDecision> {
        val conditions = mutableListOf<String>()
        val parameters = mutableListOf<Any>()
        if (alert != null) {
            conditions += "alert = ?"
            parameters += alert
        }
        if (before != null) {
            conditions += "(created_at < ? OR (created_at = ? AND id < ?))"
            parameters.addAll(listOf(before.createdAt, before.createdAt, before.id))
        }
        val where = if (conditions.isEmpty()) "" else "WHERE ${conditions.joinToString(" AND ")}"
        parameters += limit
        return jdbc.query(
            """SELECT id, created_at, amount, time_bucket, fund_type, channel,
                      risk_score, alert, threshold, model_version, policy_version
               FROM bank_decision
               $where
               ORDER BY created_at DESC, id DESC
               LIMIT ?""".trimIndent(),
            rowMapper,
            *parameters.toTypedArray(),
        )
    }

    fun findRecentForMonitoring(limit: Int): List<BankMonitoringDecision> = jdbc.query(
        """SELECT created_at, amount, time_bucket, fund_type, channel, risk_score, alert, model_version
           FROM bank_decision
           ORDER BY created_at DESC, id DESC
           LIMIT ?""".trimIndent(),
        monitoringRowMapper,
        limit,
    )
}
