package com.sugowslt.oddmark.fiveclass

import com.sugowslt.oddmark.CardCalendarActiveDescriptor
import com.sugowslt.oddmark.CardCalendarCandidateRepository
import com.sugowslt.oddmark.CardCalendarTransaction
import java.io.OutputStreamWriter
import java.nio.charset.CharacterCodingException
import java.sql.Blob
import java.sql.Clob
import java.sql.ResultSet
import java.sql.SQLException
import java.time.DateTimeException
import java.time.Instant
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.ResultSetExtractor
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.stereotype.Repository
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode

@Repository
@ConditionalOnProperty(name = ["fraud.card-fiveclass.enabled"], havingValue = "true")
internal class CardFiveClassObservedCaptureRepository(
    private val jdbc: JdbcTemplate, private val source: CardCalendarCandidateRepository,
    @Suppress("UNUSED_PARAMETER") arrivals: CardFiveClassArrivalRepository,
) {
    private val tx = TransactionTemplate(DataSourceTransactionManager(requireNotNull(jdbc.dataSource))).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    init {
        jdbc.execute("""CREATE TABLE IF NOT EXISTS card_fiveclass_observed_capture(
            target_id VARCHAR(36) PRIMARY KEY, format_version INTEGER NOT NULL, metadata_bytes BLOB NOT NULL,
            input_bytes BLOB NOT NULL, framed_sha256 VARCHAR(64) NOT NULL)""")
    }

    fun capture(targetEventId: String): CaptureResult {
        val id = ArrivalContract.id(targetEventId) ?: return CaptureResult.InvalidTargetId
        repeat(3) { attempt ->
            try {
                val result = requireNotNull(tx.execute {
                    saved(id) ?: acquire(id)
                })
                if (result is CaptureResult.Prepared) return result
                return tx.execute { saved(id) } ?: result
            } catch (failure: DataAccessException) {
                val sql = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().firstOrNull()
                if (sql?.sqlState !in setOf("23505", "40001")) throw failure
                tx.execute { saved(id) }?.let { return it }
                if (attempt == 2 || sql?.sqlState == "23505") throw failure
            }
        }
        error("Unreachable")
    }

    private fun saved(id: String): CaptureResult? = jdbc.query(
        """SELECT format_version,metadata_bytes,input_bytes,framed_sha256
           FROM card_fiveclass_observed_capture WHERE target_id=?""",
        RowMapper { rs, _ -> checked(saved = true) {
            decodeCapture(id, rs.getInt(1), blob(rs.getBlob(2), METADATA_LIMIT),
                blob(rs.getBlob(3), INPUT_LIMIT), rs.getString(4))
        } }, id).singleOrNull()

    private fun acquire(id: String): CaptureResult {
        val descriptor = source.activeDescriptor() ?: return CaptureResult.SourceUnavailable
        return checked(saved = false) {
            val args = mutableListOf(descriptor.datasetId, id)
            repeat(2) { args.add(id); args.add(descriptor.datasetId) }
            repeat(2) { args.add(id) }
            val document = jdbc.query(captureSql, ResultSetExtractor { rows ->
                readStatement(rows, id, descriptor)
            }, *args.toTypedArray())
            when (document) {
                is Selection.Missing -> document.reason
                is Selection.Available -> {
                    val data = document.document
                    jdbc.update("""INSERT INTO card_fiveclass_observed_capture
                        (target_id,format_version,metadata_bytes,input_bytes,framed_sha256) VALUES(?,1,?,?,?)""",
                        id, data.metadata, data.input, framedDigest(data.metadata, data.input))
                    data.prepared
                }
            }
        }
    }

    private sealed interface Selection {
        data class Missing(val reason: CaptureResult) : Selection
        data class Available(val document: CaptureDocument) : Selection
    }

    private fun readStatement(rows: ResultSet, id: String, descriptor: CardCalendarActiveDescriptor): Selection {
        if (!rows.next() || rows.getInt("tag") != 0) return Selection.Missing(CaptureResult.SourceUnavailable)
        require(rows.getString("dataset_id") == descriptor.datasetId && captureDigestPattern.matches(descriptor.datasetId))
        if (!rows.getBoolean("complete")) return Selection.Missing(CaptureResult.SourceUnavailable)
        if (!rows.next()) return Selection.Missing(CaptureResult.TargetMissing)
        require(rows.getInt("tag") == 1 && rows.getString("event_id") == id)
        val target = arrival(rows)
        val encoder = CaptureEncoder(target, descriptor.datasetId)
        val declaredMonths = descriptor.declaredMonths.toSet()
        while (rows.next()) {
            require(rows.getInt("tag") == 2)
            val memberId = requireNotNull(rows.getString("event_id"))
            when (rows.getInt("origin_rank")) {
                0 -> {
                    require(rows.getString("dataset_id") == descriptor.datasetId && rows.getString("origin_kind") == "dataset")
                    require(rows.getString("source_event_id") == null && rows.getObject("binding") == null && rows.getObject("receipt") == null)
                    val values = ArrivalContract.json(clob(rows.getClob("raw_values"), SOURCE_LIMIT))
                    val names = CardCalendarTransaction.fields
                    require(values.isArray && values.size() == names.size && values.values().all { it.isString || it.isNull })
                    val fields = names.mapIndexed { i, name -> name to if (values[i].isNull) null else values[i].stringValue() }.toMap()
                    val row = transaction(mapper.valueToTree<JsonNode>(fields))
                    checkIndexes(rows, row)
                    require(row.fields.getValue("승인일자")!!.take(6) in declaredMonths)
                    encoder.append(CaptureMember.Dataset(descriptor.datasetId, memberId), row)
                }
                1 -> {
                    val command = arrival(rows)
                    require(command.origin == ArrivalOrigin.NewArrival)
                    encoder.append(CaptureMember.Arrival(memberId), command.transaction)
                }
                else -> throw IllegalArgumentException("Unknown member origin")
            }
        }
        return Selection.Available(encoder.finish())
    }

    private fun arrival(rs: ResultSet): ArrivalCommand {
        val id = requireNotNull(rs.getString("event_id"))
        val bindingBytes = clob(rs.getClob("binding"), ARRIVAL_LIMIT)
        val binding = ArrivalContract.json(bindingBytes)
        val command = checkedBinding(id, binding)
        require(utf8(command.eventBinding()).contentEquals(bindingBytes))
        val receipt = ArrivalContract.json(clob(rs.getClob("receipt"), ARRIVAL_LIMIT))
        require(receipt.isObject && receipt.properties().map { it.key }.toSet() ==
            setOf("eventId", "recordedAt", "origin", "transaction", "analysisStatus"))
        require(receipt["eventId"]?.isString == true && receipt["eventId"].stringValue() == id && receipt["recordedAt"]?.isString == true)
        Instant.parse(receipt["recordedAt"].stringValue())
        require(receipt["analysisStatus"]?.isString == true && receipt["analysisStatus"].stringValue() == "NOT_REQUESTED_BY_INGESTION" &&
            receipt["origin"] == binding["origin"] && receipt["transaction"] == binding["transaction"])
        val replay = command.origin as? ArrivalOrigin.DatasetReplay
        require(rs.getString("dataset_id") == replay?.datasetId && rs.getString("source_event_id") == replay?.sourceEventId)
        require(rs.getString("origin_kind") == command.origin.wire().getValue("kind") && rs.getObject("raw_values") == null)
        checkIndexes(rs, command.transaction)
        return command
    }

    private fun checkIndexes(rs: ResultSet, row: CardCalendarTransaction) {
        require(rs.getLong("tick") == row.tick && !rs.wasNull() &&
            rs.getString("card_key") == row.card && rs.getString("merchant_key") == row.merchant)
    }

    private fun clob(value: Clob?, limit: Int): ByteArray {
        val lob = requireNotNull(value)
        try {
            if (lob.length() > limit) throw CaptureLimit(CaptureOverflow.BYTES)
            val bytes = BoundedBytes(limit)
            OutputStreamWriter(bytes, Charsets.UTF_8.newEncoder()).use { writer ->
                lob.characterStream.use { it.copyTo(writer) }
            }
            return bytes.bytes()
        } finally { lob.free() }
    }

    private fun blob(value: Blob?, limit: Int): ByteArray {
        val lob = requireNotNull(value)
        try {
            val length = lob.length()
            require(length in 0..limit.toLong())
            return java.io.DataInputStream(lob.binaryStream).use { stream ->
                ByteArray(length.toInt()).also { stream.readFully(it); require(stream.read() == -1) }
            }
        } finally { lob.free() }
    }

    private inline fun checked(saved: Boolean, action: () -> CaptureResult): CaptureResult = try {
        action()
    } catch (limit: CaptureLimit) {
        if (saved) CaptureResult.Corrupt else CaptureResult.Overflow(limit.kind)
    } catch (_: IllegalArgumentException) { CaptureResult.Corrupt }
      catch (_: CharacterCodingException) { CaptureResult.Corrupt }
      catch (_: JacksonException) { CaptureResult.Corrupt }
      catch (_: DateTimeException) { CaptureResult.Corrupt }

    private companion object {
        private val arrivalColumns = """a.event_id,a.dataset_id,a.source_event_id,a.tick,a.card_key,a.merchant_key,
            a.origin_kind,NULL AS raw_values,a.binding,a.receipt"""
        private val sourceColumns = """h.event_id,h.dataset_id,NULL AS source_event_id,h.tick,h.card_key,h.merchant_key,
            'dataset' AS origin_kind,h.raw_values,NULL AS binding,NULL AS receipt"""
        private fun branch(dataset: Boolean, merchant: Boolean): String {
            val table = if (dataset) "card_calendar_history h" else "card_fiveclass_arrival a"
            val alias = if (dataset) "h" else "a"
            val selected = if (dataset) "h.dataset_id=?" else "a.origin_kind='new_arrival'"
            val match = if (merchant) "$alias.merchant_key=t.merchant_key AND $alias.card_key<>t.card_key"
                else "$alias.card_key=t.card_key"
            val columns = if (dataset) sourceColumns else arrivalColumns
            val rank = if (dataset) 0 else 1
            return """SELECT 2 AS tag,$rank AS origin_rank,NULL AS complete,$columns FROM $table
                JOIN card_fiveclass_arrival t ON t.event_id=? WHERE $selected AND $alias.tick<t.tick AND $match"""
        }
        private val branches = listOf(branch(true, false), branch(true, true),
            branch(false, false), branch(false, true)).joinToString(" UNION ALL ")
        private val captureSql = """SELECT * FROM (
            SELECT 0 AS tag,-1 AS origin_rank,d.complete,CAST(NULL AS VARCHAR(64)) AS event_id,d.id AS dataset_id,
              CAST(NULL AS VARCHAR(64)) AS source_event_id,CAST(NULL AS BIGINT) AS tick,
              CAST(NULL AS VARCHAR(64)) AS card_key,CAST(NULL AS VARCHAR(64)) AS merchant_key,
              CAST(NULL AS VARCHAR(24)) AS origin_kind,CAST(NULL AS CLOB) AS raw_values,
              CAST(NULL AS CLOB) AS binding,CAST(NULL AS CLOB) AS receipt
            FROM card_calendar_dataset d WHERE d.id=?
            UNION ALL SELECT 1,-1,NULL,$arrivalColumns FROM card_fiveclass_arrival a WHERE a.event_id=?
            UNION ALL SELECT * FROM (
                SELECT * FROM ($branches) eligible ORDER BY tick,origin_rank,event_id LIMIT 40001
            ) limited_members
        ) tagged ORDER BY tag,tick,origin_rank,event_id"""
    }
}
