package com.sugowslt.oddmark.fiveclass

import com.sugowslt.oddmark.CardCalendarTransaction
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Base64
import java.util.Collections
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal val mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
private fun <T> frozenList(values: Collection<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
private fun <K, V> frozenMap(values: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(values))
private fun checkValue(ok: Boolean) { if (!ok) throw IllegalArgumentException("Invalid five-class contract data") }
private fun JsonNode.keys(): Set<String> = properties().map { it.key }.toSet()
private fun JsonNode.objectFields(names: Set<String>) { checkValue(isObject && keys() == names) }
private fun JsonNode.text(): String { checkValue(isString); return stringValue() }
private fun JsonNode.bool(): Boolean { checkValue(isBoolean); return booleanValue() }
private fun JsonNode.integer(): Long { checkValue(isIntegralNumber && canConvertToLong()); return longValue() }
private fun JsonNode.f32(): Float {
    checkValue(isNumber)
    val d = doubleValue(); val f = d.toFloat()
    checkValue(d.isFinite() && f.isFinite() && f.toDouble() == d)
    return f
}
private fun JsonNode.strings(): List<String> { checkValue(isArray); return values().map { it.text() } }
private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

class CardFiveClassRequest private constructor(
    val transaction: Map<String, String?>, val history: List<Map<String, String?>>, val datasetMonths: List<String>
) {
    companion object {
        fun create(transaction: Map<String, String?>, history: List<Map<String, String?>>, datasetMonths: List<String>): CardFiveClassRequest {
            checkValue(history.size <= 40000 && datasetMonths.size in 1..120 && datasetMonths.toSet().size == datasetMonths.size)
            val format = DateTimeFormatter.ofPattern("uuuuMM").withResolverStyle(ResolverStyle.STRICT)
            val months = datasetMonths.map { value ->
                checkValue(value.matches(Regex("[0-9]{6}")))
                try { YearMonth.parse(value, format).also { checkValue(it.year in 1..9999) } } catch (_: Exception) { throw IllegalArgumentException("Invalid request") }
            }.toSet()
            fun parse(fields: Map<String, String?>): CardCalendarTransaction {
                val node = mapper.valueToTree<JsonNode>(fields)
                val result = CardCalendarTransaction.parse(node) ?: throw IllegalArgumentException("Invalid request")
                checkValue(result.fields.getValue("통합승인금액")!!.toDouble() < 1e17)
                return result
            }
            val current = parse(transaction)
            val previous = history.map { parse(it) }
            checkValue(previous.all { it.tick < current.tick && (it.card == current.card || it.merchant == current.merchant) && YearMonth.from(it.date) in months })
            return CardFiveClassRequest(frozenMap(current.fields), frozenList(previous.map { frozenMap(it.fields) }), frozenList(datasetMonths))
        }
    }
}

class CardPolicyComparison internal constructor(val policyId: String, val role: String, val threshold: Float, val alert: Boolean)
class CardFeatureSnapshot internal constructor(numerical: Map<String, Float?>, categorical: Map<String, String?>, encoded: Map<String, Long>) {
    val numerical = frozenMap(numerical)
    val categorical = frozenMap(categorical)
    val encodedCategories = frozenMap(encoded)
}
class CardObservedContext internal constructor(
    val historyRowsSupplied: Long, val relevantHistoryRowsUsed: Long,
    val cardPastTransactionCount: Long, val merchantPastTransactionCount: Long,
    val cardPreviousMonthCount: Long?, val cardPreviousMonthAmount: Double?,
    val merchantPreviousMonthCount: Long?, val merchantPreviousMonthAmount: Double?,
    val previousMonthObserved: Boolean, val historyScope: String, val evidenceType: String
)
class CardInputSupport internal constructor(
    val cardColdStart: Boolean, val merchantColdStart: Boolean,
    missingNumericalFields: List<String>, unknownCategories: List<String>, missingCategories: List<String>,
    val previousMonthCoverageAvailable: Boolean, val sourceDatasetIsSynthetic: Boolean
) {
    val missingNumericalFields = frozenList(missingNumericalFields)
    val unknownCategories = frozenList(unknownCategories)
    val missingCategories = frozenList(missingCategories)
}
class CardFiveClassResult internal constructor(
    val riskScore: Float, probabilities: List<Float>, classOrder: List<Int>, identities: Map<String, String>,
    policies: List<CardPolicyComparison>, val featureSnapshot: CardFeatureSnapshot,
    val observedContext: CardObservedContext, val inputSupport: CardInputSupport,
    val exactEncodedInputSha256: String, val semanticEncodedInputSha256: String, val deploymentReady: Boolean
) {
    val classProbabilities = frozenList(probabilities)
    val classOrder = frozenList(classOrder)
    val identities = frozenMap(identities)
    val policyComparisons = frozenList(policies)
}

object CardFiveClassCodec {
    private val contract: JsonNode
    private val header: ByteArray
    private val numerical: List<String>
    private val categorical: List<String>
    private val mappings: List<Map<String, Long>>
    internal val identities: Map<String, String> get() = frozenMap(contract["identities"].properties().associate { it.key to it.value.text() })
    internal val policyIds: List<String> get() = frozenList(contract["policies"].values().map { it["policyId"].text() })
    internal fun policyThreshold(id: String): Double = contract["policies"].values()
        .single { it["policyId"].text() == id }["threshold"].f32().toDouble()
    init {
        val bytes = javaClass.getResourceAsStream("/model-contracts/card-fiveclass-v1.json")!!.use { it.readBytes() }
        checkValue(sha(bytes) == "7f40b844cf1d473fc180328dbdba8b332496320a3cc6e2796dbb1d596e444e8e")
        contract = mapper.readTree(bytes)
        header = Base64.getDecoder().decode(contract["semanticHeaderBase64"].text())
        val h = mapper.readTree(header)
        h.objectFields(setOf("categorical_dtype", "categorical_names", "categorical_shape", "manifest_sha256", "numerical_dtype", "numerical_names", "numerical_shape", "preprocessing_sha256", "stage", "version"))
        val identities = contract["identities"]
        checkValue(h["categorical_dtype"].text() == "<u4" && h["numerical_dtype"].text() == "<f4" && h["stage"].text() == "pre-imputation-scaling" && h["version"].text() == identities["inputHashProtocolVersion"].text())
        checkValue(h["manifest_sha256"].text() == identities["manifestSha256"].text() && h["preprocessing_sha256"].text() == identities["preprocessingSha256"].text())
        checkValue(h["categorical_shape"].values().map { it.integer() } == listOf(1L, 15L) && h["numerical_shape"].values().map { it.integer() } == listOf(1L, 134L))
        numerical = h["numerical_names"].strings(); categorical = h["categorical_names"].strings()
        checkValue(numerical.size == 134 && numerical.toSet().size == 134 && categorical.size == 15 && categorical.toSet().size == 15)
        mappings = contract["categoryMappings"].values().map { node -> node.properties().associate { it.key to it.value.integer() } }
        checkValue(mappings.size == 15)
    }
    fun decode(bytes: ByteArray): CardFiveClassResult {
        try { return decodeChecked(bytes) } catch (_: Exception) { throw IllegalArgumentException("Invalid five-class response") }
    }
    private fun decodeChecked(bytes: ByteArray): CardFiveClassResult {
        checkValue(bytes.size <= 65536)
        val utf8 = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val parser = mapper.createParser(utf8)
        val root = parser.use { val node = mapper.readTree(it); checkValue(it.nextToken() == null); node }
        root.objectFields(contract["expectedRootFields"].strings().toSet())
        val identityNode = contract["identities"]
        val identities = identityNode.properties().associate { entry -> entry.key to root[entry.key].text().also { checkValue(it == entry.value.text()) } }
        checkValue(!root["deploymentReady"].bool())
        val score = root["riskScore"].f32(); checkValue(score in 0f..1f)
        val probabilities = root["classProbabilities"].values().map { it.f32().also { v -> checkValue(v in 0f..1f) } }
        checkValue(root["classProbabilities"].isArray && probabilities.size == 5 && kotlin.math.abs(probabilities.sumOf { it.toDouble() } - 1.0) <= 2e-6)
        val sourceOrder = root["classOrder"].values().map { it.integer() }
        checkValue(root["classOrder"].isArray && sourceOrder == listOf(0L, 3L, 5L, 9L, 17L))
        val order = sourceOrder.map { it.toInt() }
        val policyNodes = root["policyComparisons"]; checkValue(policyNodes.isArray && policyNodes.size() == 3)
        val policies = policyNodes.values().mapIndexed { i, p ->
            p.objectFields(setOf("policyId", "role", "threshold", "alert")); val expected = contract["policies"][i]
            val id = p["policyId"].text(); val role = p["role"].text(); val threshold = p["threshold"].f32(); val alert = p["alert"].bool()
            checkValue(id == expected["policyId"].text() && role == expected["role"].text() && threshold == expected["threshold"].f32() && alert == (score >= threshold))
            CardPolicyComparison(id, role, threshold, alert)
        }
        val snapshot = root["featureSnapshot"]; snapshot.objectFields(contract["expectedSnapshotFields"].strings().toSet())
        val n = snapshot["numerical"]; val c = snapshot["categorical"]; val e = snapshot["encodedCategories"]
        n.objectFields(numerical.toSet()); c.objectFields(categorical.toSet()); e.objectFields(categorical.toSet())
        val nums = numerical.associateWith { name -> n[name].let { if (it.isNull) null else it.f32() } }
        val cats = categorical.associateWith { name -> c[name].let { if (it.isNull) null else it.text() } }
        val enc = categorical.mapIndexed { i, name ->
            val actual = e[name].integer(); val raw = cats[name]
            val expected = if (raw.isNullOrEmpty()) 1L else mappings[i][raw] ?: 0L
            checkValue(actual == expected); name to actual
        }.toMap()
        val digest = semanticHash(nums, enc)
        val exact = root["exactEncodedInputSha256"].text(); val semantic = root["semanticEncodedInputSha256"].text()
        checkValue(exact.matches(Regex("[0-9a-f]{64}")) && semantic.matches(Regex("[0-9a-f]{64}")) && semantic == digest)
        val observed = root["observedContext"]; observed.objectFields(contract["expectedObservedContextFields"].strings().toSet())
        fun count(name: String, optional: Boolean = false): Long? {
            val value = observed[name]
            if (optional && value.isNull) return null
            checkValue(value.isNumber)
            val number = value.doubleValue()
            checkValue(number.isFinite() && number in 0.0..40000.0 && number == number.toLong().toDouble())
            return number.toLong()
        }
        fun amount(name: String): Double? {
            val value = observed[name]
            if (value.isNull) return null
            checkValue(value.isNumber)
            return value.doubleValue().also { checkValue(it.isFinite() && it >= 0) }
        }
        fun fixedText(name: String): String = observed[name].text().also { checkValue(it == contract["fixedObservedStrings"][name].text()) }
        val context = CardObservedContext(count("history_rows_supplied")!!,count("relevant_history_rows_used")!!,
            count("card_past_transaction_count")!!,count("merchant_past_transaction_count")!!,
            count("card_previous_calendar_month_observed_count",true),amount("card_previous_calendar_month_observed_amount"),
            count("merchant_previous_calendar_month_observed_count",true),amount("merchant_previous_calendar_month_observed_amount"),
            observed["previous_calendar_month_in_observed_dataset"].bool(),fixedText("history_scope"),fixedText("evidence_type"))
        checkValue(context.relevantHistoryRowsUsed <= context.historyRowsSupplied &&
            context.cardPastTransactionCount <= context.relevantHistoryRowsUsed && context.merchantPastTransactionCount <= context.relevantHistoryRowsUsed &&
            context.cardPastTransactionCount + context.merchantPastTransactionCount >= context.relevantHistoryRowsUsed)
        val previousValues = listOf(context.cardPreviousMonthCount,context.cardPreviousMonthAmount,context.merchantPreviousMonthCount,context.merchantPreviousMonthAmount)
        checkValue(if (context.previousMonthObserved) previousValues.none { it == null } else previousValues.all { it == null })
        checkValue(context.cardPreviousMonthCount?.let { it <= context.cardPastTransactionCount } != false &&
            context.merchantPreviousMonthCount?.let { it <= context.merchantPastTransactionCount } != false)
        val support = root["inputSupport"]; support.objectFields(contract["expectedInputSupportFields"].strings().toSet())
        val missingNumbers = support["missing_numerical_fields"].strings()
        val unknownCats = support["unknown_categories"].strings()
        val missingCats = support["missing_categories"].strings()
        checkValue(missingNumbers == numerical.filter { nums[it] == null } &&
            unknownCats == categorical.filter { enc[it] == 0L } && missingCats == categorical.filter { enc[it] == 1L })
        val inputSupport = CardInputSupport(support["card_cold_start"].bool(),support["merchant_cold_start"].bool(),
            missingNumbers,unknownCats,missingCats,support["previous_month_coverage_available"].bool(),support["source_dataset_is_synthetic"].bool())
        checkValue(inputSupport.sourceDatasetIsSynthetic && inputSupport.cardColdStart == (context.cardPastTransactionCount == 0L) &&
            inputSupport.merchantColdStart == (context.merchantPastTransactionCount == 0L) && inputSupport.previousMonthCoverageAvailable == context.previousMonthObserved)
        return CardFiveClassResult(score, probabilities, order, identities, policies, CardFeatureSnapshot(nums, cats, enc), context, inputSupport, exact, semantic, false)
    }
    private fun semanticHash(nums: Map<String, Float?>, enc: Map<String, Long>): String {
        val nb = ByteBuffer.allocate(numerical.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        numerical.forEach { val v = nums[it]; nb.putInt(if (v == null) 0x7fc00000 else java.lang.Float.floatToRawIntBits(v)) }
        val cb = ByteBuffer.allocate(categorical.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        categorical.forEach { cb.putInt(enc.getValue(it).toInt()) }
        return semanticInputHash(header, nb.array(), cb.array())
    }
}

internal fun semanticInputHash(header: ByteArray, numbers: ByteArray, categories: ByteArray): String {
    require(numbers.size % 4 == 0 && categories.size % 4 == 0)
    val canonical = numbers.copyOf()
    val floats = ByteBuffer.wrap(canonical).order(ByteOrder.LITTLE_ENDIAN)
    for (index in canonical.indices step 4) {
        val bits = floats.getInt(index)
        val magnitude = bits and 0x7fffffff
        if (magnitude == 0) floats.putInt(index, 0)
        else if (magnitude > 0x7f800000) floats.putInt(index, 0x7fc00000)
    }
    val md = MessageDigest.getInstance("SHA-256")
    fun add(bytes: ByteArray) {
        md.update(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(bytes.size.toLong()).array())
        md.update(bytes)
    }
    md.update("C5-INPUT-SEMANTIC-v1\u0000".toByteArray(Charsets.UTF_8))
    add(header); add(canonical); add(categories)
    return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

