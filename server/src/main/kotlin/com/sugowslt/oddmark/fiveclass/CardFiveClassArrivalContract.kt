package com.sugowslt.oddmark.fiveclass

import com.sugowslt.oddmark.CardCalendarTransaction
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import tools.jackson.databind.JsonNode
import tools.jackson.databind.cfg.JsonNodeFeature

internal sealed interface ArrivalOrigin {
    data object NewArrival : ArrivalOrigin
    data class DatasetReplay(val datasetId: String, val sourceEventId: String) : ArrivalOrigin
    fun wire(): Map<String, String> = when (this) {
        NewArrival -> mapOf("kind" to "new_arrival")
        is DatasetReplay -> mapOf("kind" to "dataset_replay", "datasetId" to datasetId, "sourceEventId" to sourceEventId)
    }
}
internal data class ArrivalCommand(val key: String, val eventId: String, val origin: ArrivalOrigin, val transaction: CardCalendarTransaction) {
    fun binding(): String = mapper.writeValueAsString(mapOf("eventId" to eventId, "origin" to origin.wire(), "transaction" to transaction.fields))
    fun eventBinding(): String = mapper.writeValueAsString(mapOf("origin" to origin.wire(), "transaction" to transaction.fields))
}
internal sealed interface ArrivalOutcome {
    data class Retained(val body: ByteArray) : ArrivalOutcome
    data object Conflict : ArrivalOutcome
    data object Unverified : ArrivalOutcome
}
internal sealed interface ArrivalRow {
    val id: String
    data class Available(override val id: String, val body: ByteArray) : ArrivalRow
    data class Corrupt(override val id: String) : ArrivalRow
}
internal data class ArrivalPage(val rows: List<ArrivalRow>, val nextCursor: String?)

internal object ArrivalContract {
    private val reader = mapper.reader().with(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    fun id(value: String): String? = try { UUID.fromString(value).toString().also { require(it == value) } } catch (_: IllegalArgumentException) { null }
    fun json(bytes: ByteArray): JsonNode {
        require(bytes.size <= 65536)
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        return mapper.createParser(text).use { parser -> reader.readTree(parser).also { require(parser.nextToken() == null) } }
    }
    fun parse(key: String?, bytes: ByteArray): ArrivalCommand? { return try {
        require(key != null && key.matches(Regex("[A-Za-z0-9._~-]{1,64}")))
        val root = json(bytes)
        require(root.isObject && root.properties().map { it.key }.toSet() == setOf("eventId", "origin", "transaction"))
        val idNode = root["eventId"]; require(idNode.isString)
        val eventId = id(idNode.stringValue()) ?: return null
        val originNode = root["origin"]; require(originNode.isObject && originNode["kind"]?.isString == true)
        val origin = when (originNode["kind"].stringValue()) {
            "new_arrival" -> { require(originNode.properties().map { it.key }.toSet() == setOf("kind")); ArrivalOrigin.NewArrival }
            "dataset_replay" -> {
                require(originNode.properties().map { it.key }.toSet() == setOf("kind", "datasetId", "sourceEventId"))
                val dataset = originNode["datasetId"]; val source = originNode["sourceEventId"]
                require(dataset.isString && source.isString && dataset.stringValue().matches(Regex("[a-f0-9]{64}")) && source.stringValue().matches(Regex("[a-f0-9]{64}")))
                ArrivalOrigin.DatasetReplay(dataset.stringValue(), source.stringValue())
            }
            else -> return null
        }
        val transaction = CardCalendarTransaction.parse(root["transaction"]) ?: return null
        require(transaction.fields.getValue("통합승인금액")!!.toDouble() < 1e17)
        ArrivalCommand(key, eventId, origin, transaction)
    } catch (_: Exception) { null } }
}


