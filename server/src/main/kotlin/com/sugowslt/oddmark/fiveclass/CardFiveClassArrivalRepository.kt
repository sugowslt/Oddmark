package com.sugowslt.oddmark.fiveclass

import com.sugowslt.oddmark.CardCalendarCandidateRepository
import java.sql.Clob
import java.time.Instant
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate

@Repository
@ConditionalOnProperty(name = ["fraud.card-fiveclass.enabled"], havingValue = "true")
internal class CardFiveClassArrivalRepository(private val jdbc: JdbcTemplate, private val source: CardCalendarCandidateRepository) {
    private val tx = TransactionTemplate(DataSourceTransactionManager(requireNotNull(jdbc.dataSource)))
    private data class Event(val binding: String, val body: String)
    private data class Operation(val binding: String, val body: String)
    init {
        jdbc.execute("""CREATE TABLE IF NOT EXISTS card_fiveclass_arrival(
            event_id VARCHAR(36) PRIMARY KEY, binding CLOB NOT NULL, receipt CLOB NOT NULL,
            dataset_id VARCHAR(64), source_event_id VARCHAR(64), tick BIGINT NOT NULL,
            card_key VARCHAR(64) NOT NULL, merchant_key VARCHAR(64) NOT NULL, origin_kind VARCHAR(24) NOT NULL,
            UNIQUE(dataset_id,source_event_id))""")
        jdbc.execute("CREATE INDEX IF NOT EXISTS card_fiveclass_arrival_card_tick ON card_fiveclass_arrival(origin_kind,card_key,tick)")
        jdbc.execute("CREATE INDEX IF NOT EXISTS card_fiveclass_arrival_merchant_tick ON card_fiveclass_arrival(origin_kind,merchant_key,tick)")
        jdbc.execute("""CREATE TABLE IF NOT EXISTS card_fiveclass_arrival_operation(
            operation_key VARCHAR(64) PRIMARY KEY, binding CLOB NOT NULL, receipt CLOB NOT NULL,
            event_id VARCHAR(36) NOT NULL REFERENCES card_fiveclass_arrival(event_id))""")
    }
    private fun text(clob: Clob?): String {
        try {
            require(clob != null && clob.length() <= 65536)
            return clob.characterStream.use { reader ->
                val result=StringBuilder(); val buffer=CharArray(2048)
                while (true) {
                    val count=reader.read(buffer)
                    if (count < 0) break
                    require(result.length + count <= 65536)
                    result.append(buffer,0,count)
                }
                result.toString().also { require(it.toByteArray(Charsets.UTF_8).size <= 65536) }
            }
        } finally { clob?.free() }
    }
    private fun event(id: String): Event? = jdbc.query("SELECT binding,receipt FROM card_fiveclass_arrival WHERE event_id=?",
        RowMapper { rs, _ -> Event(text(rs.getClob(1)),text(rs.getClob(2))) },id).singleOrNull()
    private fun operation(key: String): Operation? = jdbc.query("SELECT binding,receipt FROM card_fiveclass_arrival_operation WHERE operation_key=?",
        RowMapper { rs, _ ->
            val binding=text(rs.getClob(1)); val parsed=ArrivalContract.parse("verify",binding.toByteArray(Charsets.UTF_8))
            require(parsed != null && parsed.binding() == binding)
            Operation(binding,text(rs.getClob(2)))
        },key).singleOrNull()
    private fun checkedBody(id: String, body: String, binding: String): ByteArray {
        try {
        val node = ArrivalContract.json(body.toByteArray(Charsets.UTF_8))
        require(node.isObject && node["eventId"]?.stringValue() == id && node["analysisStatus"]?.stringValue() == "NOT_REQUESTED_BY_INGESTION")
        require(node["recordedAt"]?.isString == true && node["origin"]?.isObject == true && node["transaction"]?.isObject == true)
        require(node.properties().map { it.key }.toSet() == setOf("eventId", "recordedAt", "origin", "transaction", "analysisStatus"))
        Instant.parse(node["recordedAt"].stringValue())
        val command = ArrivalContract.parse("verify",mapper.writeValueAsBytes(mapOf("eventId" to id, "origin" to node["origin"], "transaction" to node["transaction"])))
        require(command != null && command.eventBinding() == binding)
        require(node["transaction"] == mapper.valueToTree<tools.jackson.databind.JsonNode>(command.transaction.fields) &&
            node["origin"] == mapper.valueToTree<tools.jackson.databind.JsonNode>(command.origin.wire()))
        return body.toByteArray(Charsets.UTF_8)
        } catch (e: Exception) { throw IllegalArgumentException("Corrupt receipt",e) }
    }
    fun ingest(command: ArrivalCommand): ArrivalOutcome {
        repeat(3) { attempt ->
            try { return requireNotNull(tx.execute { ingestOnce(command) }) }
            catch (e: DuplicateKeyException) { if (attempt == 2) throw e }
        }
        error("Unreachable")
    }
    private fun ingestOnce(command: ArrivalCommand): ArrivalOutcome {
        val binding = command.binding()
        operation(command.key)?.let { operation ->
            if (operation.binding != binding) return ArrivalOutcome.Conflict
            val retained = requireNotNull(event(command.eventId))
            require(operation.body == retained.body)
            return ArrivalOutcome.Retained(checkedBody(command.eventId,operation.body,retained.binding))
        }
        val prior = event(command.eventId)
        if (prior != null) {
            if (prior.binding != command.eventBinding()) return ArrivalOutcome.Conflict
            val bytes = checkedBody(command.eventId,prior.body,prior.binding)
            jdbc.update("INSERT INTO card_fiveclass_arrival_operation VALUES(?,?,?,?)",command.key,binding,prior.body,command.eventId)
            return ArrivalOutcome.Retained(bytes)
        }
        val origin = command.origin
        if (origin is ArrivalOrigin.DatasetReplay) {
            val existing = jdbc.query("SELECT event_id FROM card_fiveclass_arrival WHERE dataset_id=? AND source_event_id=?",
                RowMapper { rs, _ -> rs.getString(1) },origin.datasetId,origin.sourceEventId).singleOrNull()
            if (existing != null) return ArrivalOutcome.Conflict
            if (source.completedSourceEvent(origin.datasetId,origin.sourceEventId) != command.transaction.fields) return ArrivalOutcome.Unverified
        }
        val receipt = mapper.writeValueAsString(mapOf("eventId" to command.eventId, "recordedAt" to Instant.now().toString(),
            "origin" to origin.wire(), "transaction" to command.transaction.fields, "analysisStatus" to "NOT_REQUESTED_BY_INGESTION"))
        jdbc.update("INSERT INTO card_fiveclass_arrival VALUES(?,?,?,?,?,?,?,?,?)",command.eventId,command.eventBinding(),receipt,
            (origin as? ArrivalOrigin.DatasetReplay)?.datasetId,(origin as? ArrivalOrigin.DatasetReplay)?.sourceEventId,
            command.transaction.tick,command.transaction.card,command.transaction.merchant,origin.wire().getValue("kind"))
        jdbc.update("INSERT INTO card_fiveclass_arrival_operation VALUES(?,?,?,?)",command.key,binding,receipt,command.eventId)
        return ArrivalOutcome.Retained(receipt.toByteArray(Charsets.UTF_8))
    }
    fun find(id: String): ByteArray? = event(id)?.let { checkedBody(id,it.body,it.binding) }
    fun page(limit: Int, after: String?): ArrivalPage {
        val rows = if (after == null) jdbc.query("SELECT event_id,receipt,binding FROM card_fiveclass_arrival ORDER BY event_id LIMIT ?", mapperRow,limit+1)
            else jdbc.query("SELECT event_id,receipt,binding FROM card_fiveclass_arrival WHERE event_id>? ORDER BY event_id LIMIT ?",mapperRow,after,limit+1)
        val selected = rows.take(limit)
        return ArrivalPage(selected,if (rows.size > limit) "v1:${selected.last().id}" else null)
    }
    private val mapperRow = RowMapper { rs: java.sql.ResultSet, _: Int ->
        val id = rs.getString(1)
        try { ArrivalRow.Available(id,checkedBody(id,text(rs.getClob(2)),text(rs.getClob(3)))) }
        catch (_: IllegalArgumentException) { ArrivalRow.Corrupt(id) }
    }
}



