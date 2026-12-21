package com.sugowslt.oddmark

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class CardCalendarCandidateTest {
    private val mapper = JsonMapper.builder().build()
    @TempDir lateinit var temporary: Path

    private fun transaction(day: String = "20240201", hour: Int = 12, amount: String = "1500", card: String = "C1", merchant: String = "M1"): Map<String,String?> {
        val row = CardCalendarTransaction.fields.associateWith { "A" as String? }.toMutableMap()
        row.putAll(mapOf("승인일자" to day,"승인시간대" to hour.toString(),"통합승인금액" to amount,"카드KEY" to card,"가맹점KEY" to merchant,
            "카드이용한도금액" to "100000","할부가능개월수" to "12"))
        return row
    }

    private fun repository(): CardCalendarCandidateRepository {
        val data = DriverManagerDataSource("jdbc:h2:mem:card_${UUID.randomUUID()};DB_CLOSE_DELAY=-1","sa","")
        return CardCalendarCandidateRepository(JdbcTemplate(data),mapper)
    }

    private fun seed(reference: CardCalendarCandidateRepository, rows: List<Map<String,String?>> = listOf(
        transaction("20240101",9,"1000"),transaction("20240102",10,"2000",merchant="M2"),
        transaction("20240103",11,"3000",card="C9"),transaction("20240201",12,"4000"),transaction("20240202",7,"5000")
    )): Path {
        val root = Files.createTempDirectory(temporary,"seed")
        val data = root.resolve("records.jsonl")
        val lines = rows.mapIndexed { i,row ->
            val parsed = CardCalendarTransaction.parse(mapper.valueToTree(row))!!
            mapper.writeValueAsString(listOf(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(i.toString().toByteArray())),
                parsed.tick,parsed.card,parsed.merchant,CardCalendarTransaction.fields.map { row[it] }))
        }
        Files.writeString(data,lines.joinToString("\n",postfix="\n"))
        val manifest = root.resolve("manifest.json")
        Files.writeString(manifest,mapper.writeValueAsString(mapOf("version" to "card-calendar-reference-seed-v1",
            "raw_fields" to CardCalendarTransaction.fields,"dataset_months" to (rows.map { it.getValue("승인일자")!!.take(6) }+listOf("202401","202402")).distinct(),
            "numerical_names" to (0..133).map { "n$it" },"categorical_names" to CardCalendarTransaction.categories,
            "file" to "records.jsonl","sha256" to CardCalendarCandidateRepository.digest(data),"rows" to rows.size)))
        reference.importSeed(manifest)
        return manifest
    }

    private fun fakeModel(reference: CardCalendarCandidateRepository, received: MutableList<String>, corrupt: String? = null): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/score/card/calendar-candidate") { exchange ->
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8);received.add(body)
            val request = mapper.readTree(body);val tx = request["transaction"]
            val history = request["history"].values().toList();val prior = tx["승인일자"].stringValue().take(6).let { java.time.YearMonth.parse(it,java.time.format.DateTimeFormatter.ofPattern("uuuuMM")).minusMonths(1).toString().replace("-","") }
            val covered = request["datasetMonths"].values().any { it.stringValue() == prior }
            val observed = mutableMapOf<String,Any?>("history_rows_supplied" to history.size,"relevant_history_rows_used" to history.size,
                "card_past_transaction_count" to history.count { it["카드KEY"].stringValue() == tx["카드KEY"].stringValue() },
                "merchant_past_transaction_count" to history.count { it["가맹점KEY"].stringValue() == tx["가맹점KEY"].stringValue() },
                "previous_calendar_month_in_observed_dataset" to covered)
            for ((prefix,key) in listOf("card" to "카드KEY","merchant" to "가맹점KEY")) {
                val rows = history.filter { it[key].stringValue() == tx[key].stringValue() && it["승인일자"].stringValue().startsWith(prior) }
                observed["${prefix}_previous_calendar_month_observed_count"] = if (covered) rows.size else null
                observed["${prefix}_previous_calendar_month_observed_amount"] = if (covered) rows.sumOf { it["통합승인금액"].stringValue().toBigDecimal() } else null
            }
            if (corrupt == "history") observed["history_rows_supplied"] = 999
            val result = mutableMapOf<String,Any?>("riskScore" to .9,"threshold" to CardCalendarCandidateController.THRESHOLD,"alert" to true,
                "modelVersion" to "tabm-calendar-C-v1-epoch9-candidate","modelWeightsSha256" to CardCalendarCandidateController.WEIGHTS,
                "modelInputSha256" to "0".repeat(64),"deploymentReady" to false,"featureSchemaVersion" to "transaction-history-v2+observed-calendar-v1",
                "observedContext" to observed,"featureSnapshot" to mapOf("numerical" to reference.numericalNames.associateWith { 0.0 },
                    "categorical" to reference.categoricalNames.associateWith { name -> if (tx[name].isNull) null else tx[name].stringValue() }))
            if (corrupt == "weights") result["modelWeightsSha256"] = "0".repeat(64)
            if (corrupt == "alert") result["alert"] = false
            if (corrupt == "versionType") result["modelVersion"] = 1
            val bytes = mapper.writeValueAsBytes(result)
            exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start();return server
    }

    @Test fun `candidate beans are absent by default`() {
        ApplicationContextRunner().withUserConfiguration(CardCalendarCandidateController::class.java,CardCalendarCandidateRepository::class.java,CardCalendarCandidateSeed::class.java)
            .run { context -> assertTrue(context.getBeansOfType(CardCalendarCandidateController::class.java).isEmpty());assertTrue(context.getBeansOfType(CardCalendarCandidateRepository::class.java).isEmpty()) }
    }

    @Test fun `source raw schema has22 fields and Python ordinal hour matches`() {
        assertEquals(22,CardCalendarTransaction.fields.size)
        val t = CardCalendarTransaction.parse(mapper.valueToTree(transaction("20240101",7)))!!
        assertEquals(17733271L,t.tick)
    }

    @Test fun `H2 history excludes current hour and future and joins both card and merchant`() {
        val reference = repository();seed(reference)
        val rows = reference.history(CardCalendarTransaction.parse(mapper.valueToTree(transaction()))!!,40000)
        assertEquals(3,rows.size);assertEquals(setOf("1E+3","2E+3","3E+3"),rows.map { it["통합승인금액"] }.toSet())
    }

    @Test fun `history retains old source records and refuses to silently truncate`() {
        val reference = repository();seed(reference,listOf(transaction("20100101"),transaction("20240101"),transaction("20240102")))
        val tx = CardCalendarTransaction.parse(mapper.valueToTree(transaction()))!!
        assertEquals(3,reference.history(tx,40000).size);assertEquals(2,reference.history(tx,1).size)
    }

    @Test fun `seed digest mismatch leaves reference unavailable`() {
        val reference = repository();val path = seed(reference)
        val other = repository();Files.writeString(path.parent.resolve("records.jsonl"),"changed")
        assertThrows(IllegalArgumentException::class.java) { other.importSeed(path) };assertFalse(other.ready())
    }

    @Test fun `analysis is stored and canonical replay avoids another model call`() {
        val reference = repository();seed(reference);val received = CopyOnWriteArrayList<String>();val server = fakeModel(reference,received)
        try {
            val controller = CardCalendarCandidateController(reference,mapper,"http://127.0.0.1:${server.address.port}")
            val first = controller.analyze(mapper.writeValueAsString(transaction()),"same-key");assertEquals(201,first.statusCode.value())
            val replay = controller.analyze(mapper.writeValueAsString(transaction().entries.reversed().associate { it.toPair() }),"same-key")
            assertEquals(first.body,replay.body);assertEquals(200,replay.statusCode.value());assertEquals(1,received.size)
            val id = mapper.readTree(first.body!!)["id"].stringValue();assertEquals(first.body,controller.analysis(id).body)
            assertEquals(409,controller.analyze(mapper.writeValueAsString(transaction(amount="1600")),"same-key").statusCode.value())
            assertEquals(5L,reference.referenceRows());assertEquals(1L,reference.totals().first)
        } finally { server.stop(0) }
    }

    @Test fun `invalid evidence never persists an analysis`() {
        for (fault in listOf("weights","history","alert","versionType")) {
            val reference = repository();seed(reference);val server = fakeModel(reference,CopyOnWriteArrayList(),fault)
            try {
                val controller = CardCalendarCandidateController(reference,mapper,"http://127.0.0.1:${server.address.port}")
                assertEquals(502,controller.analyze(mapper.writeValueAsString(transaction()),"bad").statusCode.value(),fault)
                assertEquals(0L,reference.totals().first)
            } finally { server.stop(0) }
        }
    }

    @Test fun `pagination traverses every stored analysis without duplicates`() {
        val reference = repository();seed(reference);val server = fakeModel(reference,CopyOnWriteArrayList())
        try {
            val controller = CardCalendarCandidateController(reference,mapper,"http://127.0.0.1:${server.address.port}")
            repeat(3) { assertEquals(201,controller.analyze(mapper.writeValueAsString(transaction()),"p$it").statusCode.value()) }
            val a = mapper.readTree(controller.analyses(2,null).body!!);val b = mapper.readTree(controller.analyses(2,a["nextCursor"].stringValue()).body!!)
            val ids = (a["items"].values().toList()+b["items"].values().toList()).map { it["id"].stringValue() }
            assertEquals(3,ids.size);assertEquals(3,ids.toSet().size);assertTrue(b["nextCursor"].isNull)
            assertEquals(3,a["totalCount"].intValue())
        } finally { server.stop(0) }
    }

    @Test fun `labels duplicate fields and invalid clock rejected before inference`() {
        val reference = repository();val controller = CardCalendarCandidateController(reference,mapper,"http://127.0.0.1:1")
        val body = mapper.writeValueAsString(transaction())
        for (invalid in listOf(mapper.writeValueAsString(transaction()+mapOf("이상거래여부" to "1")),body.dropLast(1)+",\"통합승인금액\":\"1\"}",mapper.writeValueAsString(transaction(hour=24)))) {
            assertEquals(400,controller.analyze(invalid,"invalid").statusCode.value())
        }
        assertEquals(503,controller.analyze(body,"unready").statusCode.value())
    }

    @Test fun `model URL must stay on loopback`() {
        assertThrows(IllegalArgumentException::class.java) { CardCalendarCandidateController(repository(),mapper,"https://example.com") }
    }

    @Test fun `observed events update only later-hour contexts while analyses stay reference-only`() {
        val reference = repository();seed(reference);val received = CopyOnWriteArrayList<String>();val server = fakeModel(reference,received)
        try {
            val controller = CardCalendarCandidateController(reference,mapper,"http://127.0.0.1:${server.address.port}")
            val firstBody = mapper.writeValueAsString(transaction())
            val first = controller.observe(firstBody,"event1");assertEquals(201,first.statusCode.value())
            assertEquals(201,controller.observe(mapper.writeValueAsString(transaction(amount="1600")),"event2").statusCode.value())
            assertEquals(201,controller.observe(mapper.writeValueAsString(transaction(hour=13,amount="1700")),"event3").statusCode.value())
            assertEquals(listOf(3,3,6),received.map { mapper.readTree(it)["history"].size() })
            assertEquals(3L,reference.observedEventCount());assertEquals(5L,reference.referenceRows())
            assertEquals(first.body,controller.observe(firstBody,"event1").body)
            assertEquals(409,controller.analyze(firstBody,"event1").statusCode.value())
            assertEquals(409,controller.observe(mapper.writeValueAsString(transaction(hour=11)),"late-old-event").statusCode.value())
            assertEquals(3,received.size)
            assertEquals(201,controller.analyze(mapper.writeValueAsString(transaction(hour=13)),"historical-only").statusCode.value())
            assertEquals(4,mapper.readTree(received.last())["history"].size());assertEquals(3L,reference.observedEventCount())
        } finally { server.stop(0) }
    }

    @Test fun `observed month becomes available without pretending missing previous month exists`() {
        val reference = repository();seed(reference);val received = CopyOnWriteArrayList<String>();val server = fakeModel(reference,received)
        try {
            val controller = CardCalendarCandidateController(reference,mapper,"http://127.0.0.1:${server.address.port}")
            assertEquals(201,controller.observe(mapper.writeValueAsString(transaction("20250101")),"january").statusCode.value())
            assertEquals(201,controller.observe(mapper.writeValueAsString(transaction("20250201")),"february").statusCode.value())
            val second = mapper.readTree(received.last())
            assertTrue(second["datasetMonths"].values().any { it.stringValue() == "202501" })
            assertEquals(2L,reference.observedEventCount())
        } finally { server.stop(0) }
    }

    @Test fun `event row failure rolls back its saved analysis atomically`() {
        val reference = repository();seed(reference)
        val invalid = CardCalendarTransaction(transaction(card="C".repeat(65)),java.time.LocalDate.of(2024,2,1),12)
        assertThrows(org.springframework.dao.DataAccessException::class.java) {
            reference.save(UUID.randomUUID().toString(),1L,"rollback","0".repeat(64),false,"{}",invalid)
        }
        assertNull(reference.byKey("rollback"));assertEquals(0L,reference.totals().first);assertEquals(0L,reference.observedEventCount())
    }

    @Test fun `concurrent retries store one observed event and invoke the model once`() {
        val reference = repository();seed(reference);val received = CopyOnWriteArrayList<String>();val server = fakeModel(reference,received)
        val pool = Executors.newFixedThreadPool(4);val start = CountDownLatch(1)
        try {
            val controller = CardCalendarCandidateController(reference,mapper,"http://127.0.0.1:${server.address.port}")
            val body = mapper.writeValueAsString(transaction())
            val work = (1..4).map { pool.submit<String> { start.await();controller.observe(body,"parallel-event").body!! } }
            start.countDown();val results = work.map { it.get(10,TimeUnit.SECONDS) }
            assertEquals(1,results.toSet().size);assertEquals(1,received.size);assertEquals(1L,reference.observedEventCount())
        } finally { start.countDown();pool.shutdownNow();pool.awaitTermination(5,TimeUnit.SECONDS);server.stop(0) }
    }
}
