package com.sugowslt.oddmark

import java.math.BigDecimal
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

internal enum class AlertDomain(val key: String) {
    CARD("card"), BANK("bank")
}

// Upper amount bucket edge of the serving TabM's fitted numerical embedding, in won.
internal val dashboardCardReviewThreshold = BigDecimal("2581000")

internal fun validateDashboardCardIndustryReview(
    limit: Long?, amount: BigDecimal, amountReview: Boolean, dashboardHash: String?, configured: Boolean,
) {
    if (limit == null) return
    require(configured && !dashboardHash.isNullOrBlank() && !amountReview && limit > 0 &&
        amount > limit.toBigDecimal()) { "Invalid saved industry review policy" }
}

class AlertPolicy private constructor(
    val version: String,
    val threshold: Double,
    private val amountReview: Boolean,
    private val industryReviewLimit: Long?,
) {
    fun alerts(score: Double): Boolean = amountReview || industryReviewLimit != null || score >= threshold

    companion object {
        internal const val amountReviewSuffix = "-amount-review-v1"
        internal const val industryReviewSuffix = "-industry-review-v1-"

        internal fun of(
            domain: AlertDomain, threshold: Double, amountReview: Boolean = false, industryReviewLimit: Long? = null,
        ): AlertPolicy {
            require(threshold.isFinite() && threshold in 0.0..1.0) { "Alert threshold must be in [0, 1]" }
            require(industryReviewLimit == null || (domain == AlertDomain.CARD && !amountReview && industryReviewLimit > 0))
            val normalized = if (threshold == 0.0) 0.0 else threshold
            val version = "${domain.key}-v1-${normalized.toRawBits().toULong().toString(16)}"
            val suffix = when {
                amountReview -> amountReviewSuffix
                industryReviewLimit != null -> industryReviewSuffix + industryReviewLimit
                else -> ""
            }
            return AlertPolicy(version + suffix, normalized, amountReview, industryReviewLimit)
        }
    }
}

class AlertPolicies(
    cardThreshold: String = "",
    bankThreshold: String = "",
) {
    private val cardOverride = parse(cardThreshold, AlertDomain.CARD)
    private val bankOverride = parse(bankThreshold, AlertDomain.BANK)

    fun card(modelThreshold: Double): AlertPolicy = cardOverride ?: AlertPolicy.of(AlertDomain.CARD, modelThreshold)
    fun bank(modelThreshold: Double): AlertPolicy = bankOverride ?: AlertPolicy.of(AlertDomain.BANK, modelThreshold)

    internal fun dashboardBank(modelVersion: String, modelThreshold: Double, amount: BigDecimal): AlertPolicy {
        // Threshold selected on the development split for the shipped HGB artifact (bank_contextual_v1.json).
        val fallback = if (modelVersion == "bank-context-v1-5d4d2a74a9b5") 0.3666146858287779 else modelThreshold
        val threshold = bankOverride?.threshold ?: fallback
        return AlertPolicy.of(AlertDomain.BANK, threshold, amount > BankSupportAssessment.fitAmountMax)
    }

    private fun parse(value: String, domain: AlertDomain): AlertPolicy? {
        if (value.isBlank()) return null
        val threshold = value.toDoubleOrNull() ?: throw IllegalArgumentException("Invalid ${domain.key} alert threshold")
        return AlertPolicy.of(domain, threshold)
    }
}

@Configuration(proxyBeanMethods = false)
class AlertPolicyConfiguration {
    @Bean
    fun alertPolicies(
        @Value("\${fraud.alert.card-threshold:}") cardThreshold: String,
        @Value("\${fraud.alert.bank-threshold:}") bankThreshold: String,
    ): AlertPolicies = AlertPolicies(cardThreshold, bankThreshold)
}
