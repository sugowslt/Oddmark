package com.sugowslt.oddmark

import com.sugowslt.oddmark.fiveclass.AnalysisCommand
import com.sugowslt.oddmark.fiveclass.AnalysisOutcome
import com.sugowslt.oddmark.fiveclass.CardFiveClassAnalysisRepository
import com.sugowslt.oddmark.fiveclass.DashboardAnalysisRequest
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeParseException
import java.util.HexFormat
import java.util.Locale
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

@RestController
@RequestMapping("/api/dashboard", produces = [MediaType.APPLICATION_JSON_VALUE])
class DashboardInputController(
    private val catalog: DashboardDemoCatalog,
    private val cardAnalyses: ObjectProvider<CardFiveClassAnalysisRepository>,
    private val bankEvents: BankContextualEventController,
    private val mapper: ObjectMapper,
    @Value("\${fraud.card-fiveclass.model-url:http://127.0.0.1:18081}") private val cardModelUrl: String,
    @Value("\${fraud.model-url}") private val bankModelUrl: String,
) {
    private val healthClient = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(750)).build()

    @GetMapping("/input")
    fun inputCatalog(): Map<String, Any> {
        val cardEnabled = cardAnalyses.ifAvailable != null
        val industries = if (cardEnabled) runCatching { catalog.cardContexts() }.getOrDefault(emptyList()) else emptyList()
        val cardReason = when {
            !cardEnabled -> "카드 판별이 설정되지 않았습니다."
            industries.isEmpty() -> "업종을 확인할 수 있는 카드 시연 자료가 준비되지 않았습니다."
            !modelHealthy(cardModelUrl) { it["phase"]?.stringValue() == "ready" } -> "카드 판별 모델에 연결할 수 없습니다."
            else -> null
        }
        val bankLatestDate = runCatching { bankEvents.latestDashboardDate() }
        val bankModel = bankEvents.activeModel()
        val bankReason = when {
            bankLatestDate.isFailure -> "시연 계좌의 이체 이력을 읽을 수 없습니다."
            bankModel == null -> "이체 판별 모델의 기준 정보를 읽을 수 없습니다."
            !modelHealthy(bankModelUrl, bankModel::matchesHealth) -> "이체 판별 모델의 버전을 확인할 수 없습니다."
            else -> null
        }
        return mapOf(
            "card" to mapOf(
                "ready" to (cardReason == null),
                "reason" to cardReason,
                "industries" to industries.map { context ->
                    mapOf(
                        "id" to context.industry.option.id,
                        "label" to context.industry.option.label,
                        "availableFrom" to context.availableFrom.toString(),
                        "paymentMethods" to listOf(context.paymentMethod),
                    )
                },
                "amountMax" to amountMax.toString(),
            ),
            "bank" to mapOf(
                "ready" to (bankReason == null),
                "reason" to bankReason,
                "methods" to DashboardDemoCatalog.bankMethods.keys.toList(),
                "recipients" to listOf(DashboardDemoCatalog.bankRecipient),
                "amountMax" to amountMax.toString(),
                "minDate" to bankLatestDate.getOrNull()?.toString(),
                "maxDate" to dashboardBankToday().toString(),
            ),
        )
    }

    @PostMapping("/card", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun card(
        @RequestBody body: JsonNode,
        @RequestHeader("Idempotency-Key", required = false) key: String?,
    ): ResponseEntity<Any> {
        if (!validKey(key)) return invalidKey()
        val requestKey = requireNotNull(key)
        if (!hasFields(body, setOf("occurredAt", "industry", "paymentMethod", "amount"))) return invalidFields()
        val occurredAt = occurredAt(body) ?: return invalidDate()
        val amount = amount(body) ?: return invalidAmount()
        val industry = DashboardCardIndustry.entries.firstOrNull { it.option.id == body["industry"].stringValue() }
            ?: return issue(400, "invalid_input", "지원하는 업종을 선택해 주세요.", "industry")
        val method = body["paymentMethod"].stringValue()?.takeIf { value ->
            DashboardDemoCatalog.paymentMethods.values.any { it.id == value }
        } ?: return issue(400, "invalid_input", "지원하는 결제수단을 선택해 주세요.", "paymentMethod")

        val repository = cardAnalyses.ifAvailable
            ?: return issue(503, "model_unavailable", "카드 판별이 설정되지 않았습니다.")
        val display = DashboardTransactionDisplay(occurredAt, industry.option.label)
        val hash = requestHash("card", occurredAt, amount, industry.option.id, method)
        val existing = try {
            repository.replayDashboard(requestKey, hash)
        } catch (_: DataAccessException) {
            return storageUnconfirmed()
        }
        existing?.let { return cardResult(it, display, amount, 200) }
        return try {
            val context = catalog.cardContexts().firstOrNull { it.industry == industry }
                ?: return issue(422, "insufficient_context", "선택한 업종의 시연 자료를 사용할 수 없습니다.", "industry")
            if (context.paymentMethod.id != method) {
                return issue(400, "invalid_input", "선택한 업종에서 지원하는 결제수단을 사용해 주세요.", "paymentMethod")
            }
            val transaction = context.transaction(occurredAt, amount, mapper)
                ?: return issue(422, "insufficient_context", "이 업종은 ${context.availableFrom.toLocalDate()} ${context.availableFrom.toLocalTime()}부터 판별할 수 있습니다.", "occurredAt")
            val result = repository.execute(AnalysisCommand(requestKey, transaction, null, DashboardAnalysisRequest(hash, display)))
            cardResult(result, display, amount, 201)
        } catch (_: RuntimeException) {
            issue(503, "model_unavailable", "카드 판별을 시작할 수 없습니다. 잠시 후 다시 시도해 주세요.")
        }
    }

    @PostMapping("/bank", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun bank(
        @RequestBody body: JsonNode,
        @RequestHeader("Idempotency-Key", required = false) key: String?,
    ): ResponseEntity<Any> {
        if (!validKey(key)) return invalidKey()
        val requestKey = requireNotNull(key)
        if (!hasFields(body, setOf("occurredAt", "method", "recipient", "amount"))) return invalidFields()
        val occurredAt = occurredAt(body) ?: return invalidDate()
        val amount = amount(body) ?: return invalidAmount()
        val method = DashboardDemoCatalog.bankMethods.entries.firstOrNull { it.key.id == body["method"].stringValue() }
            ?: return issue(400, "invalid_input", "지원하는 이체 방식을 선택해 주세요.", "method")
        val recipient = DashboardDemoCatalog.bankRecipient
        if (body["recipient"].stringValue() != recipient.id) {
            return issue(400, "invalid_input", "지원하는 수취처를 선택해 주세요.", "recipient")
        }
        val transaction = BankContextualTransaction(
            sourceAccount = DashboardDemoCatalog.bankSourceAccount,
            destinationAccount = DashboardDemoCatalog.bankDestinationAccount,
            sourceInstitution = DashboardDemoCatalog.bankSourceInstitution,
            destinationInstitution = DashboardDemoCatalog.bankDestinationInstitution,
            fundType = DashboardDemoCatalog.bankFundType,
            amount = amount.toBigDecimal(),
            timeBucket = (occurredAt.hour / 3) * 3,
            channel = method.value,
            transactionDate = occurredAt.toLocalDate(),
        )
        val display = DashboardTransactionDisplay(occurredAt, recipient.label)
        val hash = requestHash("bank", occurredAt, amount, method.key.id, recipient.id)
        val response = try {
            bankEvents.scoreDashboard(transaction, requestKey, hash, display)
        } catch (_: RuntimeException) {
            return issue(503, "model_unavailable", "이체 판별을 시작할 수 없습니다. 잠시 후 다시 시도해 주세요.")
        }
        val node = mapper.readTree(requireNotNull(response.body))
        val status = response.statusCode.value()
        if (!response.statusCode.is2xxSuccessful) return when (node["code"]?.stringValue()) {
            "storage_unconfirmed" -> storageUnconfirmed()
            "date_order" -> issue(409, "date_order", "시연 출금계좌에 더 늦은 날짜의 판별이 있습니다. 거래 날짜를 확인해 주세요.", "occurredAt")
            "future_date" -> issue(400, "future_date", "오늘 또는 이전의 거래 날짜를 입력해 주세요.", "occurredAt")
            else -> when (status) {
                409 -> conflict()
                413 -> issue(413, "insufficient_context", "참조할 이체 이력이 모델 입력 범위를 넘습니다.")
                502 -> issue(status, "model_unavailable", "이체 판별 모델의 결과를 확인할 수 없습니다. 잠시 후 다시 시도해 주세요.")
                else -> issue(status, "model_unavailable", "이체 판별 모델을 사용할 수 없습니다. 잠시 후 다시 시도해 주세요.")
            }
        }
        val decision = node["decision"]
        val policyVersion = node["policyVersion"]?.takeUnless { it.isNull }?.stringValue()
        val limits = BankSupportAssessment.assess(transaction.amount, transaction.transactionDate, node["contextStatus"].stringValue(), false)
        return ResponseEntity.status(status).body(
            DashboardDecision(
                decision["id"].stringValue(), occurredAt.toString(), recipient.label, amount,
                decision["alert"].booleanValue(), decision["riskScore"].doubleValue(), decision["threshold"].doubleValue(),
                policyVersion, node["historyCount"].longValue(),
                dashboardBankLimitations(limits) + dashboardAmountReviewNotes(policyVersion),
            ),
        )
    }

    private fun cardResult(outcome: AnalysisOutcome, display: DashboardTransactionDisplay, amount: String, status: Int): ResponseEntity<Any> =
        when (outcome) {
            is AnalysisOutcome.Complete -> {
                val node = mapper.readTree(outcome.body)
                val count = node["historyCount"].longValue()
                val policyVersion = node["policyVersion"].stringValue()
                ResponseEntity.status(status).body(DashboardDecision(
                    node["id"].stringValue(), display.occurredAt.toString(), outcome.displayName ?: display.name, amount,
                    node["alert"].booleanValue(), node["modelResult"]["riskScore"].doubleValue(), node["threshold"].doubleValue(),
                    policyVersion, count, dashboardCardLimitations(count) + dashboardAmountReviewNotes(policyVersion) +
                        dashboardIndustryReviewNotes(dashboardIndustryReviewLimitFromVersion(policyVersion), outcome.displayName ?: display.name),
                ))
            }
            AnalysisOutcome.Conflict -> conflict()
            AnalysisOutcome.StorageUnconfirmed -> storageUnconfirmed()
            AnalysisOutcome.InProgress -> issue(409, "in_progress", "같은 요청을 판별 중입니다. 잠시 후 다시 시도해 주세요.")
            AnalysisOutcome.TooLarge -> issue(413, "insufficient_context", "참조할 카드 이력이 모델 입력 범위를 넘습니다.")
            AnalysisOutcome.BadUpstream -> issue(502, "model_unavailable", "카드 판별 모델에서 결과를 확인할 수 없습니다. 잠시 후 다시 시도해 주세요.")
            AnalysisOutcome.Unavailable -> issue(503, "model_unavailable", "카드 판별 모델에 연결할 수 없습니다. 잠시 후 다시 시도해 주세요.")
        }

    private fun modelHealthy(url: String, ready: (JsonNode) -> Boolean): Boolean {
        return try {
            val request = HttpRequest.newBuilder(URI.create("${url.trimEnd('/')}/health"))
                .timeout(Duration.ofMillis(750))
                .GET()
                .build()
            val response = healthClient.send(request, HttpResponse.BodyHandlers.ofString())
            response.statusCode() == 200 && ready(mapper.readTree(response.body()))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun requestHash(type: String, occurredAt: LocalDateTime, amount: String, firstOption: String, secondOption: String): String {
        val binding = mapper.writeValueAsBytes(listOf("dashboard-input-v1", type, occurredAt.toString(), amount, firstOption, secondOption))
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(binding))
    }

    private fun occurredAt(body: JsonNode): LocalDateTime? {
        val value = body["occurredAt"].stringValue() ?: return null
        if (!datePattern.matches(value)) return null
        return try {
            LocalDateTime.parse(value).takeIf { it.year >= 1 }
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun amount(body: JsonNode): String? {
        val value = body["amount"]
        val entered = if (value.isIntegralNumber) value.toString() else value.stringValue()
        return entered?.takeIf { amountPattern.matches(it) && it.toLong() <= amountMax }
    }

    private fun hasFields(body: JsonNode, fields: Set<String>) =
        body.isObject && body.properties().map { it.key }.toSet() == fields

    private fun validKey(key: String?) = key != null && keyPattern.matches(key)
    private fun invalidKey() = issue(400, "invalid_request_key", "요청을 다시 시작해 주세요.")
    private fun invalidFields() = issue(400, "invalid_input", "거래 입력을 확인해 주세요.")
    private fun invalidDate() = issue(400, "invalid_input", "거래 시각을 확인해 주세요.", "occurredAt")
    private fun invalidAmount() =
        issue(400, "invalid_input", "1원부터 ${String.format(Locale.US, "%,d", amountMax)}원까지 정수로 입력해 주세요.", "amount")
    private fun conflict() = issue(409, "request_conflict", "이 요청에 이미 다른 거래가 연결되어 있습니다.")
    private fun storageUnconfirmed() = issue(503, "storage_unconfirmed", "결과 저장을 확인할 수 없습니다. 같은 요청으로 다시 확인해 주세요.")

    private fun issue(status: Int, code: String, message: String, field: String? = null): ResponseEntity<Any> =
        ResponseEntity.status(status).body(mapOf("code" to code, "message" to message, "field" to field))

    private companion object {
        // Both models reject the next integer after conversion to double rounds it up to 1e17.
        const val amountMax = 99_999_999_999_999_991L
        val amountPattern = Regex("[1-9][0-9]{0,16}")
        val keyPattern = Regex("[A-Za-z0-9._~-]{1,64}")
        val datePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2})?")
    }
}

internal data class DashboardDecision(
    val id: String,
    val occurredAt: String,
    val displayName: String,
    val amount: String,
    val alert: Boolean,
    val score: Double,
    val threshold: Double,
    val policyVersion: String?,
    val historyCount: Long,
    val limitations: List<String>,
)
