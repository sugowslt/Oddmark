package com.sugowslt.oddmark

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

data class CardCalendarStoredAnalysis(val id: String, val createdMillis: Long, val requestHash: String, val response: String)
data class CardCalendarReferenceEvent(val id: String, val fields: Map<String, String?>)
data class CardCalendarReferenceSnapshot(val datasetId: String, val months: List<String>, val events: List<CardCalendarReferenceEvent>)
internal data class CardCalendarActiveDescriptor(
    val datasetId: String,
    val declaredMonths: List<String>,
    val dashboardAnchors: Map<String, String>? = null,
)

@Repository
@ConditionalOnExpression("\${fraud.card-calendar.enabled:false} or \${fraud.card-fiveclass.enabled:false}")
class CardCalendarCandidateRepository(private val jdbc: JdbcTemplate, private val mapper: ObjectMapper) {
    private val transactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(jdbc.dataSource)))
    private data class Reference(
        val id: String, val months: List<String>, val numbers: Set<String>, val categories: Set<String>, val rows: Long,
        val dashboardAnchors: Map<String, String>?,
    )
    @Volatile private var reference: Reference? = null
    @Volatile private var processedRows = 0L
    @Volatile private var activeReferenceRows = 0L
    val importProcessedRows: Long get() = processedRows
    val months: List<String> get() = reference?.months ?: emptyList()
    val numericalNames: Set<String> get() = reference?.numbers ?: emptySet()
    val categoricalNames: Set<String> get() = reference?.categories ?: emptySet()

    init {
        jdbc.execute("CREATE TABLE IF NOT EXISTS card_calendar_import_lock(id INTEGER PRIMARY KEY)")
        try { jdbc.update("INSERT INTO card_calendar_import_lock(id) VALUES(1)") } catch (_: org.springframework.dao.DuplicateKeyException) { }
        jdbc.execute("""CREATE TABLE IF NOT EXISTS card_calendar_dataset(
            id VARCHAR(64) PRIMARY KEY, expected_rows BIGINT NOT NULL, complete BOOLEAN NOT NULL)""")
        jdbc.execute("""CREATE TABLE IF NOT EXISTS card_calendar_history(
            dataset_id VARCHAR(64) NOT NULL, event_id VARCHAR(64) NOT NULL, tick BIGINT NOT NULL,
            card_key VARCHAR(64) NOT NULL, merchant_key VARCHAR(64) NOT NULL, raw_values CLOB NOT NULL,
            PRIMARY KEY(dataset_id,event_id))""")
        jdbc.execute("CREATE INDEX IF NOT EXISTS card_calendar_card_tick ON card_calendar_history(dataset_id,card_key,tick)")
        jdbc.execute("CREATE INDEX IF NOT EXISTS card_calendar_merchant_tick ON card_calendar_history(dataset_id,merchant_key,tick)")
        jdbc.execute("""CREATE TABLE IF NOT EXISTS card_calendar_analysis(
            id VARCHAR(36) PRIMARY KEY, created_millis BIGINT NOT NULL, request_key VARCHAR(64) NOT NULL UNIQUE,
            request_hash VARCHAR(64) NOT NULL, alert BOOLEAN NOT NULL, response_json CLOB NOT NULL)""")
        jdbc.execute("CREATE INDEX IF NOT EXISTS card_calendar_analysis_time ON card_calendar_analysis(created_millis DESC,id DESC)")
        jdbc.execute("""CREATE TABLE IF NOT EXISTS card_calendar_observed_event(
            analysis_id VARCHAR(36) PRIMARY KEY REFERENCES card_calendar_analysis(id), tick BIGINT NOT NULL,
            card_key VARCHAR(64) NOT NULL, merchant_key VARCHAR(64) NOT NULL, event_month VARCHAR(6) NOT NULL,
            raw_values CLOB NOT NULL)""")
        jdbc.execute("CREATE INDEX IF NOT EXISTS card_calendar_observed_card_tick ON card_calendar_observed_event(card_key,tick)")
        jdbc.execute("CREATE INDEX IF NOT EXISTS card_calendar_observed_merchant_tick ON card_calendar_observed_event(merchant_key,tick)")
        jdbc.execute("CREATE INDEX IF NOT EXISTS card_calendar_observed_month ON card_calendar_observed_event(event_month)")
    }

    internal fun activeDescriptor(): CardCalendarActiveDescriptor? {
        val current = reference ?: return null
        return CardCalendarActiveDescriptor(current.id, current.months, current.dashboardAnchors)
    }

    fun ready(): Boolean = reference != null

    /** Validated, hash-bound seed. Partial imports are not made active. No deletion. */
    @Synchronized fun importSeed(manifestPath: Path) {
        val loaded = transactions.execute {
            jdbc.queryForObject("SELECT id FROM card_calendar_import_lock WHERE id=1 FOR UPDATE", Int::class.java)
            importSeedLocked(manifestPath)
        } ?: error("Reference import failed")
        processedRows = loaded.rows; activeReferenceRows = loaded.rows; reference = loaded
    }

    private fun importSeedLocked(manifestPath: Path): Reference {
        val manifest = manifestPath.toAbsolutePath().normalize()
        val node = mapper.readTree(Files.readString(manifest))
        require(node["version"].stringValue() == "card-calendar-reference-seed-v1")
        val names = node["raw_fields"].values().map { it.stringValue() }.toList()
        require(names == CardCalendarTransaction.fields)
        val coverage = node["dataset_months"].values().map { it.stringValue() }.toList()
        require(coverage.isNotEmpty() && coverage.distinct().size == coverage.size && coverage.all { it.matches(Regex("[0-9]{6}")) })
        require(coverage.all { YearMonth.parse(it,DateTimeFormatter.ofPattern("uuuuMM")).year >= 1 })
        val numbers = node["numerical_names"].values().map { it.stringValue() }.toSet()
        val categories = node["categorical_names"].values().map { it.stringValue() }.toSet()
        require(numbers.size == 134 && categories == CardCalendarTransaction.categories)
        val dashboardAnchors = node.get("dashboard_anchors")?.let { anchors ->
            require(anchors.isObject && anchors.size() <= 32)
            anchors.properties().associate { (industry, event) ->
                require(industry.matches(Regex("[a-z][a-z0-9-]{0,31}")))
                val eventId = requireNotNull(event.stringValue())
                require(eventId.matches(Regex("[a-f0-9]{64}")))
                industry to eventId
            }.let { java.util.Map.copyOf(it) }
        }
        val member = node["file"].stringValue(); require(member.matches(Regex("[A-Za-z0-9._-]+")) && member != "." && member != "..")
        val data = manifest.parent.resolve(member).normalize(); require(data.startsWith(manifest.parent) && !Files.isSymbolicLink(data))
        val expectedHash = node["sha256"].stringValue(); val expectedRows = node["rows"].longValue()
        require(expectedRows >= 1 && digest(data) == expectedHash)
        val id = digest(manifest)
        val complete = jdbc.query("SELECT complete FROM card_calendar_dataset WHERE id=?", RowMapper { rs, _ -> rs.getBoolean(1) }, id).singleOrNull() == true
        if (!complete) {
            jdbc.update("MERGE INTO card_calendar_dataset(id,expected_rows,complete) KEY(id) VALUES(?,?,FALSE)", id, expectedRows)
            val pending = mutableListOf<Array<Any>>(); var count = 0L
            fun flush() {
                if (pending.isNotEmpty()) {
                    transactions.executeWithoutResult {
                        jdbc.batchUpdate("MERGE INTO card_calendar_history(dataset_id,event_id,tick,card_key,merchant_key,raw_values) KEY(dataset_id,event_id) VALUES(?,?,?,?,?,?)", pending)
                    }
                    pending.clear()
                    processedRows = count
                }
            }
            Files.newBufferedReader(data).useLines { lines -> lines.forEach { line ->
                require(line.length <= 8192)
                val row = mapper.readTree(line); require(row.isArray && row.size() == 5)
                val eventId = row[0].stringValue(); require(eventId.matches(Regex("[a-f0-9]{64}")))
                val raw = row[4]; require(raw.isArray && raw.size() == names.size)
                require(raw.values().all { it.isNull || it.isString })
                val rawMap = names.mapIndexed { i, name -> name to if (raw[i].isNull) null else raw[i].stringValue() }.toMap()
                val parsed = CardCalendarTransaction.parse(mapper.valueToTree(rawMap)) ?: error("Invalid reference transaction")
                require(parsed.fields.getValue("승인일자")!!.take(6) in coverage)
                require(parsed.tick == row[1].longValue() && parsed.card == row[2].stringValue() && parsed.merchant == row[3].stringValue())
                pending.add(arrayOf(id,eventId,parsed.tick,parsed.card,parsed.merchant,mapper.writeValueAsString(names.map { parsed.fields[it] })))
                count++; if (pending.size == 1000) flush()
            } }
            flush()
            require(count == expectedRows && digest(data) == expectedHash)
            require(jdbc.queryForObject("SELECT COUNT(*) FROM card_calendar_history WHERE dataset_id=?", Long::class.java, id) == expectedRows)
            jdbc.update("UPDATE card_calendar_dataset SET complete=TRUE WHERE id=?", id)
        } else require(jdbc.queryForObject("SELECT expected_rows FROM card_calendar_dataset WHERE id=?", Long::class.java, id) == expectedRows)
        return Reference(id, java.util.Collections.unmodifiableList(coverage.toList()),
            java.util.Collections.unmodifiableSet(numbers.toSet()), java.util.Collections.unmodifiableSet(categories.toSet()),
            expectedRows, dashboardAnchors)
    }

    fun history(transaction: CardCalendarTransaction, maximum: Int, includeObserved: Boolean = false): List<Map<String, String?>> {
        val id = reference?.id ?: error("Reference dataset not ready")
        return historyFor(id, transaction, maximum, includeObserved).map { it.fields }
    }

    fun snapshot(transaction: CardCalendarTransaction, maximum: Int): CardCalendarReferenceSnapshot {
        val current = reference ?: error("Reference dataset not ready")
        val events = historyFor(current.id, transaction, maximum, false)
        return CardCalendarReferenceSnapshot(current.id, current.months, java.util.Collections.unmodifiableList(events))
    }

    private fun historyFor(id: String, transaction: CardCalendarTransaction, maximum: Int, includeObserved: Boolean): List<CardCalendarReferenceEvent> {
        val historyMapper = RowMapper { rs: java.sql.ResultSet, _: Int ->
                val values = mapper.readTree(rs.getString(2))
                CardCalendarReferenceEvent(rs.getString(1), java.util.Collections.unmodifiableMap(CardCalendarTransaction.fields.mapIndexed { i, name -> name to if (values[i].isNull) null else values[i].stringValue() }.toMap()))
        }
        var query = """SELECT tick,event_id,raw_values FROM card_calendar_history WHERE dataset_id=? AND card_key=? AND tick<?
            UNION ALL SELECT tick,event_id,raw_values FROM card_calendar_history WHERE dataset_id=? AND merchant_key=? AND tick<? AND card_key<>?"""
        val arguments = mutableListOf<Any>(id,transaction.card,transaction.tick,id,transaction.merchant,transaction.tick,transaction.card)
        if (includeObserved) {
            query += """ UNION ALL SELECT tick,analysis_id AS event_id,raw_values FROM card_calendar_observed_event WHERE card_key=? AND tick<?
                UNION ALL SELECT tick,analysis_id AS event_id,raw_values FROM card_calendar_observed_event WHERE merchant_key=? AND tick<? AND card_key<>?"""
            arguments.addAll(listOf(transaction.card,transaction.tick,transaction.merchant,transaction.tick,transaction.card))
        }
        arguments.add(maximum+1)
        return jdbc.query("SELECT event_id,raw_values FROM ($query) ORDER BY tick,event_id LIMIT ?",historyMapper,*arguments.toTypedArray())
    }

    fun latestObservedTick(transaction: CardCalendarTransaction): Long? = jdbc.queryForObject(
        """SELECT MAX(tick) FROM (SELECT MAX(tick) AS tick FROM card_calendar_observed_event WHERE card_key=?
            UNION ALL SELECT MAX(tick) AS tick FROM card_calendar_observed_event WHERE merchant_key=?)""",Long::class.java,transaction.card,transaction.merchant)
    fun coverageMonths(includeObserved: Boolean): List<String> = if (!includeObserved) months else
        (months + jdbc.query("SELECT DISTINCT event_month FROM card_calendar_observed_event",RowMapper { rs, _ -> rs.getString(1) })).distinct().sorted()
    fun observedEventCount(): Long = jdbc.queryForObject("SELECT COUNT(*) FROM card_calendar_observed_event",Long::class.java) ?: 0L
    fun completedSourceEvent(datasetId: String, eventId: String): Map<String, String?>? = jdbc.query(
        """SELECT h.raw_values FROM card_calendar_history h JOIN card_calendar_dataset d ON d.id=h.dataset_id
            WHERE d.complete=TRUE AND h.dataset_id=? AND h.event_id=?""",
        RowMapper { rs, _ ->
            val values = mapper.readTree(rs.getString(1))
            require(values.isArray && values.size() == CardCalendarTransaction.fields.size)
            require(values.values().all { it.isNull || it.isString })
            val fields = CardCalendarTransaction.fields.mapIndexed { i, name ->
                name to if (values[i].isNull) null else values[i].stringValue()
            }.toMap()
            val parsed = CardCalendarTransaction.parse(mapper.valueToTree<tools.jackson.databind.JsonNode>(fields)) ?: error("Corrupt reference event")
            java.util.Collections.unmodifiableMap(LinkedHashMap(parsed.fields))
        }, datasetId, eventId).singleOrNull()
    fun referenceDatasetId(): String? = reference?.id

    private val analysisMapper = RowMapper { rs: java.sql.ResultSet, _: Int ->
        CardCalendarStoredAnalysis(rs.getString("id"),rs.getLong("created_millis"),rs.getString("request_hash"),rs.getString("response_json"))
    }
    fun byKey(key: String): CardCalendarStoredAnalysis? = jdbc.query("SELECT * FROM card_calendar_analysis WHERE request_key=?",analysisMapper,key).singleOrNull()
    fun byId(id: String): CardCalendarStoredAnalysis? = jdbc.query("SELECT * FROM card_calendar_analysis WHERE id=?",analysisMapper,id).singleOrNull()
    fun save(id: String, created: Long, key: String, hash: String, alert: Boolean, response: String, observed: CardCalendarTransaction? = null) {
        transactions.executeWithoutResult {
            jdbc.update("INSERT INTO card_calendar_analysis VALUES(?,?,?,?,?,?)",id,created,key,hash,alert,response)
            if (observed != null) jdbc.update("INSERT INTO card_calendar_observed_event VALUES(?,?,?,?,?,?)",id,observed.tick,
                observed.card,observed.merchant,observed.fields.getValue("승인일자")!!.take(6),
                mapper.writeValueAsString(CardCalendarTransaction.fields.map { observed.fields[it] }))
        }
    }
    fun page(limit: Int, afterTime: Long?, afterId: String?): List<CardCalendarStoredAnalysis> =
        if (afterTime == null) jdbc.query("SELECT * FROM card_calendar_analysis ORDER BY created_millis DESC,id DESC LIMIT ?",analysisMapper,limit)
        else jdbc.query("SELECT * FROM card_calendar_analysis WHERE created_millis<? OR (created_millis=? AND id<?) ORDER BY created_millis DESC,id DESC LIMIT ?",analysisMapper,afterTime,afterTime,afterId,limit)
    fun totals(): Pair<Long,Long> = jdbc.query("SELECT COUNT(*),COALESCE(SUM(CASE WHEN alert THEN 1 ELSE 0 END),0) FROM card_calendar_analysis",RowMapper { rs, _ -> rs.getLong(1) to rs.getLong(2) }).single()
    fun referenceRows(): Long = activeReferenceRows

    companion object {
        fun digest(path: Path): String = Files.newInputStream(path).use { input ->
            val hash = MessageDigest.getInstance("SHA-256");val bytes = ByteArray(65536)
            while (true) { val n = input.read(bytes);if (n < 0) break;hash.update(bytes,0,n) }
            HexFormat.of().formatHex(hash.digest())
        }
    }
}

