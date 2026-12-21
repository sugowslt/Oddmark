package com.sugowslt.oddmark

import com.sugowslt.oddmark.fiveclass.CardFiveClassAnalysisRepository
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ln1p
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

class BankContextualEventControllerTest {
    private val mapper = JsonMapper.builder().build()
    @TempDir lateinit var reports: Path
    private val report get() = reports.resolve("bank_contextual_v1.json")
    private val digest = "a".repeat(64)
    private val version = "bank-context-v1-${digest.take(12)}"

    @BeforeEach
    fun prepareModelReport() {
        Files.writeString(report, mapper.writeValueAsString(mapOf(
            "feature_schema_version" to "bank-context-v1",
            "artifact_sha256" to digest,
            "model_version" to version,
            "threshold_policy" to mapOf("threshold" to 0.3),
        )))
    }

    @Test
    fun `dashboard transfer uses the real request contract and retains precision policy and limitations`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            fun dashboard(threshold: String) = dashboard(
                jdbc, url, controller(server, decisions, contextual, AlertPolicies(bankThreshold = threshold)),
            )
            val date = "2025-06-14T13:42:27"
            val input = dashboardInput(date, "mobile", "14500")
            val initial = dashboard("0.5")
            val dateRange = initial.inputCatalog().getValue("bank") as Map<*, *>
            val today = dashboardBankToday()
            assertNull(dateRange["minDate"])
            assertEquals(today.toString(), dateRange["maxDate"])
            val future = initial.bank(dashboardInput("${today.plusDays(1)}T00:00", "mobile", "14500"), "dashboard-future")
            assertEquals(400, future.statusCode.value())
            assertEquals("future_date", (future.body as Map<*, *>)["code"])
            val outsideAmount = initial.bank(dashboardInput(date, "mobile", "99999999999999992"), "dashboard-large")
            assertEquals(400, outsideAmount.statusCode.value())
            assertEquals("amount", (outsideAmount.body as Map<*, *>)["field"])
            assertTrue(received.isEmpty())
            val original = initial.bank(input, "dashboard-original")
            assertEquals(201, original.statusCode.value())
            val decision = original.body as DashboardDecision
            assertEquals(date, decision.occurredAt)
            assertEquals("시연 수취처", decision.displayName)
            assertEquals("14500", decision.amount)
            assertFalse(decision.alert)
            assertEquals(0.4, decision.score)
            assertEquals(0.5, decision.threshold)
            assertEquals(AlertPolicies(bankThreshold = "0.5").bank(0.3).version, decision.policyVersion)
            assertEquals(0L, decision.historyCount)
            assertTrue(decision.limitations.any { "2024년" in it })
            assertTrue(decision.limitations.any { "출금 이력" in it })
            val request = mapper.readTree(received.single())
            val transaction = request["transaction"]
            assertEquals("20250614", transaction["거래일자"].stringValue())
            assertEquals(12, transaction["거래시간대"].intValue())
            assertEquals(14500, transaction["거래금액"].intValue())
            assertEquals("4", transaction["매체구분"].stringValue())
            assertEquals("0", transaction["자금구분"].stringValue())
            assertEquals(DashboardDemoCatalog.bankSourceAccount, transaction["출금계좌일련번호"].stringValue())
            assertEquals(DashboardDemoCatalog.bankDestinationAccount, transaction["입금계좌일련번호"].stringValue())
            assertTrue(request["history"].isEmpty)

            val saved = jdbc.query("SELECT display_occurred_at,display_name FROM bank_contextual_event", { row, _ ->
                DashboardTransactionDisplay(row.getObject(1, LocalDateTime::class.java), row.getString(2))
            }).single()
            assertEquals(DashboardTransactionDisplay(LocalDateTime.parse(date), decision.displayName), saved)
            val savedRange = initial.inputCatalog().getValue("bank") as Map<*, *>
            assertEquals("2025-06-14", savedRange["minDate"])
            val earlier = initial.bank(dashboardInput("2025-06-13T23:59", "mobile", "14500"), "dashboard-earlier")
            assertEquals(409, earlier.statusCode.value())
            assertEquals("date_order", (earlier.body as Map<*, *>)["code"])
            assertEquals(1, received.size)

            val adjusted = dashboard("0.2")
            val replay = adjusted.bank(input, "dashboard-original")
            assertEquals(200, replay.statusCode.value())
            assertEquals(decision, replay.body)
            assertEquals(409, adjusted.bank(dashboardInput("2025-06-14T13:42:28", "mobile", "14500"), "dashboard-original").statusCode.value())
            val changed = adjusted.bank(dashboardInput("2025-06-15T02:15:01", "internet", "28000"), "dashboard-next")
            assertEquals(201, changed.statusCode.value())
            val next = changed.body as DashboardDecision
            assertTrue(next.alert)
            assertEquals(1L, next.historyCount)
            assertEquals(0.2, next.threshold)
            assertEquals(2, received.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `dashboard transfer distinguishes model failure from uncertain storage and retries with one saved record`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        val url = "http://127.0.0.1:${server.address.port}"
        try {
            val dashboard = dashboard(jdbc, url, controller(server, decisions, contextual))
            val input = dashboardInput("2024-06-14T13:42", "internet", "14500")
            jdbc.execute("ALTER TABLE bank_contextual_event ADD CONSTRAINT reject_dashboard CHECK (display_name IS NULL)")
            val uncertain = dashboard.bank(input, "dashboard-retry")
            assertEquals(503, uncertain.statusCode.value())
            assertEquals("storage_unconfirmed", (uncertain.body as Map<*, *>)["code"])
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))

            jdbc.execute("ALTER TABLE bank_contextual_event DROP CONSTRAINT reject_dashboard")
            assertEquals(201, dashboard.bank(input, "dashboard-retry").statusCode.value())
            server.stop(0)
            jdbc.execute("ALTER TABLE bank_decision RENAME TO unavailable_bank_decision")
            try {
                val cannotReadSaved = dashboard.bank(input, "dashboard-retry")
                assertEquals(503, cannotReadSaved.statusCode.value())
                assertEquals("storage_unconfirmed", (cannotReadSaved.body as Map<*, *>)["code"])
            } finally {
                jdbc.execute("ALTER TABLE unavailable_bank_decision RENAME TO bank_decision")
            }
            assertEquals(200, dashboard.bank(input, "dashboard-retry").statusCode.value())
            val unavailable = dashboard.bank(input, "dashboard-model-offline")
            assertEquals(503, unavailable.statusCode.value())
            assertEquals("model_unavailable", (unavailable.body as Map<*, *>)["code"])
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
            assertEquals(2, received.size)
        } finally {
            server.stop(0)
        }
    }

    private fun dashboard(jdbc: JdbcTemplate, url: String, controller: BankContextualEventController): DashboardInputController {
        val factory = DefaultListableBeanFactory()
        return DashboardInputController(
            DashboardDemoCatalog(factory.getBeanProvider(CardCalendarCandidateRepository::class.java), jdbc, mapper),
            factory.getBeanProvider(CardFiveClassAnalysisRepository::class.java), controller, mapper, url, url,
        )
    }

    private fun dashboardInput(occurredAt: String, method: String, amount: String): tools.jackson.databind.JsonNode =
        mapper.valueToTree(mapOf("occurredAt" to occurredAt, "method" to method, "recipient" to "demo-recipient", "amount" to amount))

    @Test
    fun `configured bank policy changes the stored alert without changing the model response contract`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        try {
            val policies = AlertPolicies(bankThreshold = "0.5")
            val controller = controller(server, decisions, contextual, policies)
            val result = controller.scoreAndStore(input("A", "B", "20240502", 100), "policy-override")
            assertEquals(201, result.statusCode.value())
            val evidence = mapper.readTree(result.body!!)
            val decision = evidence["decision"]
            assertEquals(0.4, decision["riskScore"].doubleValue())
            assertEquals(0.5, decision["threshold"].doubleValue())
            assertFalse(decision["alert"].booleanValue())
            assertEquals(version, decision["modelVersion"].stringValue())
            assertEquals(policies.bank(0.3).version, evidence["policyVersion"].stringValue())
            assertEquals(setOf("id", "createdAt", "amount", "timeBucket", "fundType", "channel", "riskScore", "alert", "threshold", "modelVersion"),
                decision.properties().map { it.key }.toSet())
            assertEquals(setOf("transaction", "history", "priorSummary"), mapper.readTree(received.single()).properties().map { it.key }.toSet())
            val stored = decisions.findByRequestKey("policy-override")!!.decision
            assertEquals(0.5, stored.threshold)
            assertFalse(stored.alert)
            assertEquals(version, stored.modelVersion)
            assertEquals(evidence["policyVersion"].stringValue(), stored.policyVersion)
            assertEquals(result.body, controller.evidence(stored.id).body)
            assertEquals(stored.policyVersion, controller.evidencePage(10, alert = false).items.single().policyVersion)
            assertEquals(0, controller.evidencePage(10, alert = true).items.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `default policy retains upstream threshold and policy boundary is inclusive`() {
        listOf(null to 0.3, "0.4" to 0.4).forEachIndexed { index, (override, expectedThreshold) ->
            val jdbc = database()
            val decisions = BankDecisionRepository(jdbc)
            val contextual = BankContextualEventRepository(jdbc, decisions)
            val server = fakeModel(CopyOnWriteArrayList())
            try {
                val controller = controller(server, decisions, contextual, AlertPolicies(bankThreshold = override.orEmpty()))
                val response = controller.scoreAndStore(input("A", "B", "20240502", 100), "policy-boundary-$index")
                assertEquals(201, response.statusCode.value())
                val evidence = mapper.readTree(response.body!!)
                assertEquals(expectedThreshold, evidence["decision"]["threshold"].doubleValue())
                assertTrue(evidence["decision"]["alert"].booleanValue())
                assertTrue(evidence["policyVersion"].stringValue().isNotBlank())
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `policy changes do not rewrite stored evidence on idempotent replay`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        try {
            val oldController = controller(server, decisions, contextual, AlertPolicies(bankThreshold = "0.5"))
            val body = input("A", "B", "20240502", 100)
            val original = oldController.scoreAndStore(body, "policy-replay")
            val newController = controller(server, decisions, contextual, AlertPolicies(bankThreshold = "0.2"))
            val replay = newController.scoreAndStore(body, "policy-replay")
            assertEquals(200, replay.statusCode.value())
            assertEquals(original.body, replay.body)
            assertEquals(1, received.size)
            assertEquals(409, newController.scoreAndStore(input("A", "B", "20240502", 200), "policy-replay").statusCode.value())
            val changed = newController.scoreAndStore(input("A", "C", "20240503", 100), "policy-new")
            assertEquals(201, changed.statusCode.value())
            val evidence = mapper.readTree(changed.body!!)
            assertEquals(0.2, evidence["decision"]["threshold"].doubleValue())
            assertTrue(evidence["decision"]["alert"].booleanValue())
            assertFalse(evidence["policyVersion"].stringValue() == mapper.readTree(original.body!!)["policyVersion"].stringValue())
            assertEquals(2, received.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `override cannot hide an inconsistent upstream alert or enter through the request`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received) { it.replace("\"alert\":true", "\"alert\":false") }
        try {
            val controller = controller(server, decisions, contextual, AlertPolicies(bankThreshold = "0.5"))
            val body = input("A", "B", "20240502", 100)
            assertEquals(502, controller.scoreAndStore(body, "invalid-upstream-with-policy").statusCode.value())
            assertEquals(400, controller.scoreAndStore(body.dropLast(1) + ",\"threshold\":0.2}", "invalid-user-policy").statusCode.value())
            assertEquals(1, received.size)
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `schema upgrade preserves old bank decisions without inventing a policy version`() {
        val source = DriverManagerDataSource("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "sa", "")
        val jdbc = JdbcTemplate(source)
        jdbc.execute("""CREATE TABLE bank_decision (
            id VARCHAR(36) PRIMARY KEY, created_at TIMESTAMP WITH TIME ZONE NOT NULL,
            amount DECIMAL(19, 2) NOT NULL, time_bucket INTEGER NOT NULL,
            fund_type VARCHAR(10) NOT NULL, channel VARCHAR(10) NOT NULL,
            risk_score DOUBLE PRECISION NOT NULL, alert BOOLEAN NOT NULL,
            threshold DOUBLE PRECISION NOT NULL, model_version VARCHAR(64) NOT NULL
        )""")
        val id = UUID.randomUUID().toString()
        jdbc.update("""INSERT INTO bank_decision VALUES (?, CURRENT_TIMESTAMP, 100, 9, '0', '2', 0.4, TRUE, 0.3, 'legacy-v1')""", id)
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(source)
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(source)
        val decisions = BankDecisionRepository(jdbc)
        val legacy = decisions.findAlerts(10).single()
        assertEquals(id, legacy.id)
        assertEquals(null, legacy.policyVersion)
        assertEquals("legacy-v1", legacy.modelVersion)
        assertEquals(0.3, legacy.threshold)
        assertTrue(legacy.alert)
        assertEquals(legacy, decisions.findDecisions(10, null, null).single())
        val current = decisions.save(BigDecimal("200"), 9, "0", "2", 0.4, false, 0.5, "new-v1", policyVersion = "bank-policy-new")
        assertEquals("bank-policy-new", decisions.findDecisions(10, false, null).single().policyVersion)
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
        assertEquals(current.id, decisions.findDecisions(10, false, null).single().id)
    }

    @Test
    fun `v1 low scores retain amount history and temporal support limitations on replay`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val server = fakeModel(CopyOnWriteArrayList())
        try {
            val controller = controller(server, decisions, contextual)
            val cold = mapper.readTree(controller.scoreAndStore(input("A", "B", "20240101", 100), "cold-support").body!!)
            assertEquals("insufficient_context", cold["supportAssessment"]["status"].stringValue())
            val warm = mapper.readTree(controller.scoreAndStore(input("A", "B", "20240102", 100), "warm-support").body!!)
            assertEquals("within_observed_support", warm["supportAssessment"]["status"].stringValue())
            assertFalse(warm["supportAssessment"]["reasons"].values().any { it.stringValue() == "research_candidate" })
            val outsideBody = input("A", "B", "20240103", 500000001)
            val outside = controller.scoreAndStore(outsideBody, "outside-support")
            val limited = mapper.readTree(outside.body!!)
            assertEquals("outside_fit_support", limited["supportAssessment"]["status"].stringValue())
            assertEquals(500000001, limited["decision"]["amount"].intValue())
            val future = mapper.readTree(controller.scoreAndStore(input("A", "B", "20250101", 100), "future-support").body!!)
            assertEquals("outside_temporal_validation", future["supportAssessment"]["status"].stringValue())
            assertEquals(outside.body, controller.scoreAndStore(outsideBody, "outside-support").body)
            assertEquals(outside.body, controller.evidence(limited["decision"]["id"].stringValue()).body)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `same account identifiers at different institutions do not share history or chronology`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        try {
            val controller = controller(server, decisions, contextual)
            assertEquals(201, controller.scoreAndStore(input("A", "B", "20240601", 900, "99", "99"), "foreign-source").statusCode.value())
            val first = controller.scoreAndStore(input("A", "B", "20240501", 100), "local-first")
            assertEquals(201, first.statusCode.value())
            assertEquals("cold_start", mapper.readTree(first.body!!)["contextStatus"].stringValue())
            assertEquals(201, controller.scoreAndStore(input("A", "B", "20240502", 200, "10", "99"), "foreign-recipient").statusCode.value())
            val third = controller.scoreAndStore(input("A", "B", "20240503", 300), "local-next")
            assertEquals(201, third.statusCode.value())
            val request = mapper.readTree(received.last())
            val history = request["history"].values().toList()
            assertEquals(listOf(100, 200), history.map { it["거래금액"].intValue() }.sorted())
            assertTrue(history.all { it["출금금융회사일련번호"].stringValue() == "10" })
            val summary = request["priorSummary"]
            assertEquals(2, summary["senderCount"].intValue())
            assertEquals(300, summary["senderAmountSum"].intValue())
            assertEquals(2, summary["distinctRecipients"].intValue())
            assertEquals(1, summary["recipientCount"].intValue())
            assertEquals("20240501", summary["lastRecipientDate"].stringValue())
            val evidence = mapper.readTree(third.body!!)
            assertEquals(2.0, evidence["observedContext"]["distinctRecipients90d"].doubleValue())
            assertEquals(1.0, evidence["observedContext"]["recipient90dCount"].doubleValue())
            assertEquals(2.0, evidence["observedContext"]["daysSinceLastRecipient"].doubleValue())
            assertEquals(409, controller.scoreAndStore(input("A", "C", "20240502", 400), "local-backdate").statusCode.value())
            assertEquals(4, received.size)
            assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `contextual scoring uses only earlier same-sender transactions within ninety days`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        try {
            val controller = controller(server, decisions, contextual)
            assertEquals(201, controller.scoreAndStore(input("A", "B", "20240101", 100), "a-old").statusCode.value())
            assertEquals(201, controller.scoreAndStore(input("A", "B", "20240430", 200), "a-one").statusCode.value())
            assertEquals(201, controller.scoreAndStore(input("A", "C", "20240430", 300), "a-same-day").statusCode.value())
            assertEquals(201, controller.scoreAndStore(input("X", "B", "20240430", 900), "other-account").statusCode.value())
            val response = controller.scoreAndStore(input("A", "D", "20240501", 400), "a-next-day")

            assertEquals(201, response.statusCode.value())
            val finalRequest = mapper.readTree(received.last())
            assertEquals("20240501", finalRequest["transaction"]["거래일자"].stringValue())
            val history = finalRequest["history"].values().toList()
            assertEquals(2, history.size)
            assertEquals(listOf(200, 300), history.map { it["거래금액"].intValue() }.sorted())
            assertTrue(history.all { it["출금계좌일련번호"].stringValue() == "A" })
            assertTrue(history.all { it["거래일자"].stringValue() == "20240430" })
            assertFalse(received.last().contains("이상거래여부"))
            val decisionId = mapper.readTree(response.body!!)["decision"]["id"].stringValue()
            val evidence = mapper.readTree(controller.evidence(decisionId).body!!)
            assertEquals(2, evidence["historyCount"].intValue())
            assertEquals(3, evidence["priorSummary"]["senderCount"].intValue())
            assertEquals(600, evidence["priorSummary"]["senderAmountSum"].intValue())
            assertEquals("local_history_unverified", evidence["historyStatus"].stringValue())
            assertEquals("bank-context-v1", evidence["featureSchemaVersion"].stringValue())
            assertEquals(ln1p(2.0), evidence["featureSnapshot"]["sender_90d_count_log"].doubleValue())
            assertEquals(2.0, evidence["observedContext"]["sender90dCount"].doubleValue())
            assertEquals(5, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
            assertEquals(5, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))
            val firstPage = controller.evidencePage(2)
            assertEquals(5L, firstPage.totalCount)
            assertEquals(5L, firstPage.totalAlerts)
            val secondPage = controller.evidencePage(2, cursor = firstPage.nextCursor!!)
            val thirdPage = controller.evidencePage(2, cursor = secondPage.nextCursor!!)
            assertEquals(5, (firstPage.items + secondPage.items + thirdPage.items).map { it.decision.id }.toSet().size)
            assertEquals(null, thirdPage.nextCursor)
            assertFalse(response.body!!.contains("출금계좌일련번호"))
            assertFalse(response.body!!.contains("입금계좌일련번호"))
            assertTrue(controller.evidencePage(2, alert = false).items.isEmpty())
            assertEquals(5L, controller.evidencePage(2, alert = false).totalCount)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `cold start is explicit and late sender events are rejected before model call`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        try {
            val controller = controller(server, decisions, contextual)
            val first = controller.scoreAndStore(input("A", "B", "20240502", 100), "first")
            assertEquals(201, first.statusCode.value())
            assertEquals("cold_start", mapper.readTree(first.body!!)["historyStatus"].stringValue())
            assertEquals("cold_start", mapper.readTree(first.body!!)["contextStatus"].stringValue())

            val late = controller.scoreAndStore(input("A", "C", "20240501", 500), "late")
            assertEquals(409, late.statusCode.value())
            assertEquals(1, received.size)
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `idempotency replay does not rescore or add duplicate history`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        try {
            val controller = controller(server, decisions, contextual)
            val body = input("A", "B", "20240502", 100)
            val first = controller.scoreAndStore(body, "transfer-1")
            val replay = controller.scoreAndStore(body, "transfer-1")
            val conflict = controller.scoreAndStore(input("A", "B", "20240502", 200), "transfer-1")
            assertEquals(201, first.statusCode.value())
            assertEquals(200, replay.statusCode.value())
            assertEquals(first.body, replay.body)
            assertEquals(409, conflict.statusCode.value())
            assertEquals(1, received.size)
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `same sender requests serialize history read model call and save`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val firstReachedModel = CountDownLatch(1)
        val secondReachedModel = CountDownLatch(1)
        val secondTaskStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val received = CopyOnWriteArrayList<String>()
        val modelWorkers = Executors.newFixedThreadPool(2)
        val requestWorkers = Executors.newFixedThreadPool(2)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = modelWorkers
        server.createContext("/score/bank/contextual") { exchange ->
            val request = exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            received += request
            if (received.size == 1) {
                firstReachedModel.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            } else {
                secondReachedModel.countDown()
            }
            val response = modelResponse(request)
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val controller = controller(server, decisions, contextual)
            val first = requestWorkers.submit<Int> {
                controller.scoreAndStore(input("A", "B", "20240501", 100), "concurrent-1").statusCode.value()
            }
            assertTrue(firstReachedModel.await(5, TimeUnit.SECONDS))
            val second = requestWorkers.submit<Int> {
                secondTaskStarted.countDown()
                controller.scoreAndStore(input("A", "C", "20240502", 200), "concurrent-2").statusCode.value()
            }
            assertTrue(secondTaskStarted.await(5, TimeUnit.SECONDS))
            assertFalse(secondReachedModel.await(200, TimeUnit.MILLISECONDS))
            releaseFirst.countDown()
            assertEquals(201, first.get(10, TimeUnit.SECONDS))
            assertEquals(201, second.get(10, TimeUnit.SECONDS))
            assertEquals(2, received.size)
            assertEquals(1, mapper.readTree(received.last())["history"].values().count())
        } finally {
            releaseFirst.countDown()
            requestWorkers.shutdownNow()
            server.stop(0)
            modelWorkers.shutdownNow()
        }
    }

    @Test
    fun `contextual model evidence mismatch is rejected without saving`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/score/bank/contextual") { exchange ->
            calls.incrementAndGet()
            val request = exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            val body = modelResponse(request).toString(StandardCharsets.UTF_8)
                .replace("\"historyCount\":0", "\"historyCount\":1")
                .toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val result = controller(server, decisions, contextual).scoreAndStore(input("A", "B", "20240502", 100), "mismatch")
            assertEquals(502, result.statusCode.value())
            assertEquals(1, calls.get())
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `model observations must match server history and the complete feature schema`() {
        listOf(
            "\"senderLifetimeCount\":0.0" to "\"senderLifetimeCount\":1.0",
            "\"sender90dMeanAmount\":0.0" to "\"sender90dMeanAmount\":100.0",
            "\"amount_log\"" to "\"unexpected_feature\"",
        ).forEachIndexed { index, (before, after) ->
            val jdbc = database()
            val decisions = BankDecisionRepository(jdbc)
            val contextual = BankContextualEventRepository(jdbc, decisions)
            val server = fakeModel(CopyOnWriteArrayList()) { it.replace(before, after) }
            try {
                val result = controller(server, decisions, contextual).scoreAndStore(input("A", "B", "20240502", 100), "invalid-$index")
                assertEquals(502, result.statusCode.value())
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `correct observations cannot hide a stale feature snapshot and retries stay idempotent`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val received = CopyOnWriteArrayList<String>()
        val mutation = AtomicReference<Pair<String, Double>?>(null)
        val server = fakeModel(received) { response ->
            val model = mapper.readTree(response)
            mutation.get()?.let { (name, value) -> (model["featureSnapshot"] as ObjectNode).put(name, value) }
            mapper.writeValueAsString(model)
        }
        try {
            val events = controller(server, decisions, BankContextualEventRepository(jdbc, decisions))
            // D-91 is lifetime only, D-90/30/7 are inclusive, and D itself is excluded.
            // The account B at bank 99 must not count as B at bank 10.
            val seeds = listOf(
                input("A", "X", "20240101", 5000, "10", "10"),
                input("A", "B", "20240102", 6000, "10", "10"),
                input("A", "C", "20240302", 7000, "10", "10"),
                input("A", "B", "20240325", 8000, "10", "99"),
                input("A", "B", "20240331", 9000, "10", "99"),
                input("A", "D", "20240401", 10000, "10", "10"),
            )
            seeds.forEachIndexed { index, body ->
                assertEquals(201, events.scoreAndStore(body, "seed-$index").statusCode.value())
            }
            val body = input("A", "B", "20240401", 30000, "10", "10")
            val key = "retry-after-feature-drift"
            val mismatches = listOf(
                "day_of_week" to 1.0, "same_institution" to 0.0,
                "days_since_sender" to 0.0, "days_since_recipient" to 1.0,
                "sender_7d_count_log" to ln1p(1.0), "sender_30d_count_log" to ln1p(2.0),
                "sender_90d_count_log" to ln1p(5.0), "sender_90d_distinct_recipients_log" to ln1p(2.0),
                "recipient_90d_count_log" to ln1p(3.0), "recipient_bank_90d_count_log" to ln1p(3.0),
                "sender_all_count_log" to ln1p(6.0), "sender_all_distinct_recipients_log" to ln1p(5.0),
                "recipient_all_count_log" to ln1p(3.0), "recipient_bank_all_count_log" to ln1p(4.0),
            )
            mismatches.forEach { change ->
                mutation.set(change)
                assertEquals(502, events.scoreAndStore(body, key).statusCode.value(), change.first)
            }
            assertEquals(seeds.size, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
            assertEquals(seeds.size, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))

            mutation.set(null)
            val accepted = events.scoreAndStore(body, key)
            assertEquals(201, accepted.statusCode.value())
            val snapshot = mapper.readTree(accepted.body!!)["featureSnapshot"]
            assertEquals(ln1p(4.0), snapshot["sender_90d_count_log"].doubleValue(), 1e-12)
            assertEquals(ln1p(5.0), snapshot["sender_all_count_log"].doubleValue(), 1e-12)
            assertEquals(90.0, snapshot["days_since_recipient"].doubleValue())
            val replay = events.scoreAndStore(body, key)
            assertEquals(200, replay.statusCode.value())
            assertEquals(accepted.body, replay.body)
            assertEquals(seeds.size + mismatches.size + 1, received.size)
            assertEquals(seeds.size + 1, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
            assertEquals(seeds.size + 1, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `wrong time bucket saves nothing and allows a corrected retry`() {
        rejectTransferFeatureAndRetry("time_bucket", 12.0)
    }

    @Test
    fun `amount log off by one cent saves nothing and allows a corrected retry`() {
        rejectTransferFeatureAndRetry("amount_log", ln1p(100.24))
    }

    private fun rejectTransferFeatureAndRetry(field: String, wrongValue: Double) {
        val body = input("A", "B", "20240502", BigDecimal("100.25"))
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received) { response ->
            val model = mapper.readTree(response)
            if (received.size == 1) (model["featureSnapshot"] as ObjectNode).put(field, wrongValue)
            mapper.writeValueAsString(model)
        }
        try {
            val events = controller(server, decisions, BankContextualEventRepository(jdbc, decisions))
            val key = "wrong-$field"
            assertEquals(502, events.scoreAndStore(body, key).statusCode.value(), field)
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))

            val accepted = events.scoreAndStore(body, key)
            assertEquals(201, accepted.statusCode.value())
            val snapshot = mapper.readTree(accepted.body!!)["featureSnapshot"]
            assertEquals(9.0, snapshot["time_bucket"].doubleValue())
            assertEquals(ln1p(100.25), snapshot["amount_log"].doubleValue(), 1e-12)
            assertEquals(2, received.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `invalid transaction and cursor inputs are rejected without a model call`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        try {
            val controller = controller(server, decisions, contextual)
            val valid = input("A", "B", "20240502", 100)
            listOf(
                valid.replace("20240502", "20240230"),
                valid.replace("\"거래시간대\":9", "\"거래시간대\":9.5"),
                valid.replace("\"거래금액\":100", "\"거래금액\":1e100"),
                valid.replace("\"거래금액\":100", "\"거래금액\":0.001"),
                valid.replace("\"매체구분\":\"2\"", "\"매체구분\":\"9\""),
                valid.dropLast(1) + ",\"history\":[]}",
            ).forEachIndexed { index, body ->
                assertEquals(400, controller.scoreAndStore(body, "bad-$index").statusCode.value())
            }
            assertThrows(org.springframework.web.server.ResponseStatusException::class.java) { controller.evidencePage(0) }
            assertThrows(org.springframework.web.server.ResponseStatusException::class.java) { controller.evidencePage(10, cursor = "invalid-cursor") }
            assertEquals(0, received.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `database evidence failure rolls back the decision as one transaction`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val transaction = BankContextualTransaction("A", "B", "10", "20", "0", BigDecimal("100"), 9, "2", LocalDate.of(2024, 5, 2))
        val summary = contextual.priorSummary(transaction)
        assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) {
            contextual.save(transaction, 0.4, true, 0.3, "test-v1", "atomic-failure", "hash", -1,
                transaction.transactionDate.minusDays(90), "cold_start", "cold_start",
                "observed transaction history; not a causal explanation", summary, mapper.writeValueAsString(summary.modelInput()),
                "bank-context-v1", "{}", emptyMap(), "{}", emptyMap())
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))
    }

    @Test
    fun `oversized history is rejected without truncation or scoring`() {
        listOf(20_001 to false, 12_000 to true).forEach { (rows, longIdentifiers) ->
            val jdbc = database()
            val decisions = BankDecisionRepository(jdbc)
            val contextual = BankContextualEventRepository(jdbc, decisions)
            val sender = if (longIdentifiers) "A".repeat(64) else "A"
            val destination = if (longIdentifiers) "B".repeat(64) else "B"
            val institution = if (longIdentifiers) "I".repeat(64) else "10"
            jdbc.update(
                """INSERT INTO bank_decision (id, created_at, amount, time_bucket, fund_type, channel, risk_score, alert, threshold, model_version)
                   SELECT '00000000-0000-0000-0000-' || LPAD(CAST(X AS VARCHAR), 12, '0'), CURRENT_TIMESTAMP, 100, 9, '0', '2', 0.4, TRUE, 0.3, 'test-v1'
                   FROM SYSTEM_RANGE(1, ?)""".trimIndent(), rows)
            jdbc.update(
                """INSERT INTO bank_contextual_event (decision_id, transaction_date, source_account, destination_account, source_institution, destination_institution,
                   history_count, history_window_start, history_status, context_status, evidence_type, feature_schema_version, prior_summary, observed_context, feature_snapshot)
                   SELECT id, DATE '2024-05-01', ?, ?, ?, ?, 0, DATE '2024-02-01', 'cold_start', 'cold_start',
                   'observed transaction history; not a causal explanation', 'bank-context-v1', '{}', '{}', '{}' FROM bank_decision""".trimIndent(),
                sender, destination, institution, institution)
            val received = CopyOnWriteArrayList<String>()
            val server = fakeModel(received)
            try {
                val body = input(sender, destination, "20240502", 100)
                    .replace("\"출금금융회사일련번호\":\"10\"", "\"출금금융회사일련번호\":\"$institution\"")
                    .replace("\"입금금융회사일련번호\":\"20\"", "\"입금금융회사일련번호\":\"$institution\"")
                val response = controller(server, decisions, contextual).scoreAndStore(body, "overflow-$rows")
                assertEquals(413, response.statusCode.value())
                assertTrue(response.body!!.contains(if (longIdentifiers) "request size" else "20000 transactions"))
                assertEquals(0, received.size)
                assertEquals(rows, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
            } finally {
                server.stop(0)
            }
        }
    }

    @Test
    fun `model failure and inconsistent alert are rejected without storing a result`() {
        listOf(503 to { body: String -> body }, 200 to { body: String -> body.replace("\"alert\":true", "\"alert\":false") })
            .forEachIndexed { index, (status, transform) ->
                val jdbc = database()
                val decisions = BankDecisionRepository(jdbc)
                val contextual = BankContextualEventRepository(jdbc, decisions)
                val server = fakeModel(CopyOnWriteArrayList(), status, transform)
                try {
                    val response = controller(server, decisions, contextual).scoreAndStore(input("A", "B", "20240502", 100), "failure-$index")
                    assertEquals(502, response.statusCode.value())
                    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
                } finally {
                    server.stop(0)
                }
            }
    }

    @Test
    fun `a policy override cannot mask an unexpected model version schema or raw threshold`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val contextual = BankContextualEventRepository(jdbc, decisions)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received) { body ->
            when (received.size) {
                1 -> body.replace(version, "bank-context-v1-bbbbbbbbbbbb")
                2 -> body.replace("\"bank-context-v1\"", "\"bank-context-v2\"")
                // Score 0.4 still agrees with alert=true under either model threshold.
                3 -> body.replace("\"threshold\":0.3", "\"threshold\":0.31")
                else -> body
            }
        }
        try {
            val controller = controller(server, decisions, contextual, AlertPolicies(bankThreshold = "0.5"))
            val body = input("A", "B", "20240502", 100)
            repeat(3) {
                assertEquals(502, controller.scoreAndStore(body, "same-key").statusCode.value())
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))
            }
            val accepted = controller.scoreAndStore(body, "same-key")
            assertEquals(201, accepted.statusCode.value())
            assertEquals(0.5, mapper.readTree(accepted.body!!)["decision"]["threshold"].doubleValue())

            Files.delete(report)
            server.stop(0)
            val replay = controller.scoreAndStore(body, "same-key")
            assertEquals(200, replay.statusCode.value())
            assertEquals(accepted.body, replay.body)
            assertEquals(409, controller.scoreAndStore(input("A", "B", "20240502", 200), "same-key").statusCode.value())
            assertEquals(503, controller.scoreAndStore(body, "new-key").statusCode.value())
            assertEquals(4, received.size)
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM bank_contextual_event", Int::class.java))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `invalid reports disable fresh scoring without a model call`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val received = CopyOnWriteArrayList<String>()
        val server = fakeModel(received)
        try {
            val events = controller(server, decisions, BankContextualEventRepository(jdbc, decisions))
            val valid = Files.readString(report)
            val body = input("A", "B", "20240502", 100)
            val invalid = listOf(
                "", "{", "null", "{}",
                valid.replace("bank-context-v1\"", "bank-context-v2\""),
                valid.replace(digest, digest.dropLast(1)),
                valid.replace(digest, digest.dropLast(1) + "z"),
                valid.replace(digest, "b".repeat(64)),
                valid.replace("0.3", "true"),
                valid.replace("0.3", "\"0.3\""),
                valid.replace("0.3", "-0.1"),
                valid.replace("0.3", "1.1"),
            )
            for (badReport in invalid) {
                Files.writeString(report, badReport)
                assertEquals(503, events.scoreAndStore(body, "unavailable").statusCode.value())
            }
            Files.delete(report)
            assertEquals(503, events.scoreAndStore(body, "unavailable").statusCode.value())
            assertTrue(received.isEmpty())
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `dashboard compares health identity and checks raw threshold before applying its own policy`() {
        val jdbc = database()
        val decisions = BankDecisionRepository(jdbc)
        val received = CopyOnWriteArrayList<String>()
        val shippedDigest = "5d4d2a74a9b5a7f32ebecd4332d06aaf078ade464bb46bad01060bed69b9787e"
        val shippedVersion = "bank-context-v1-${shippedDigest.take(12)}"
        val raw = 0.46325034672633636
        val dashboardThreshold = 0.3666146858287779
        val server = fakeModel(received) { body ->
            val threshold = if (received.size == 1) dashboardThreshold else raw
            body.replace(version, shippedVersion).replace("\"threshold\":0.3", "\"threshold\":$threshold")
                .replace("\"alert\":true", "\"alert\":${0.4 >= threshold}")
        }
        try {
            server.createContext("/health") { exchange ->
                val body = """{"status":"ok","models":{"bank_contextual":"$shippedVersion"}}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            val events = controller(server, decisions, BankContextualEventRepository(jdbc, decisions))
            val dashboard = dashboard(jdbc, "http://127.0.0.1:${server.address.port}", events)
            fun ready() = (dashboard.inputCatalog().getValue("bank") as Map<*, *>)["ready"]
            assertEquals(false, ready())
            Files.writeString(report, Files.readString(report).replace(digest, shippedDigest)
                .replace(version, shippedVersion).replace("0.3", raw.toString()))
            assertEquals(true, ready())

            val input = dashboardInput("2025-06-14T13:42:27", "mobile", "14500")
            assertEquals(502, dashboard.bank(input, "dashboard-model").statusCode.value())
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM bank_decision", Int::class.java))
            val accepted = dashboard.bank(input, "dashboard-model")
            assertEquals(201, accepted.statusCode.value())
            val decision = accepted.body as DashboardDecision
            assertTrue(decision.alert)
            assertEquals(dashboardThreshold, decision.threshold)

            Files.delete(report)
            assertEquals(false, ready())
            assertEquals(decision, dashboard.bank(input, "dashboard-model").body)
            assertEquals(2, received.size)
        } finally {
            server.stop(0)
        }
    }

    private fun database(): JdbcTemplate {
        val source = DriverManagerDataSource("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "sa", "")
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(source)
        return JdbcTemplate(source)
    }

    private fun controller(
        server: HttpServer, decisions: BankDecisionRepository, contextual: BankContextualEventRepository,
        policies: AlertPolicies = AlertPolicies(),
    ) = BankContextualEventController(
        "http://127.0.0.1:${server.address.port}", decisions, contextual, mapper, policies, reports.toString(),
    )

    private fun fakeModel(received: MutableList<String>, status: Int = 200, transform: (String) -> String = { it }): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/score/bank/contextual") { exchange ->
            val request = exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            received += request
            val response = transform(modelResponse(request).toString(StandardCharsets.UTF_8)).toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        return server
    }

    private fun modelResponse(request: String): ByteArray {
        val input = mapper.readTree(request)
        val historyCount = input["history"].values().count()
        val senderCount = input["priorSummary"]["senderCount"].longValue()
        val date = LocalDate.parse(input["transaction"]["거래일자"].stringValue(), DateTimeFormatter.BASIC_ISO_DATE)
        val window = date.minusDays(90).format(DateTimeFormatter.BASIC_ISO_DATE)
        val status = if (senderCount == 0L) "cold_start" else "history_provided"
        val history = input["history"].values().toList()
        val summary = input["priorSummary"]
        fun age(row: tools.jackson.databind.JsonNode) = ChronoUnit.DAYS.between(
            LocalDate.parse(row["거래일자"].stringValue(), DateTimeFormatter.BASIC_ISO_DATE), date).toDouble()
        val recent7 = history.filter { age(it) <= 7 }
        val recent30 = history.filter { age(it) <= 30 }
        val recipient = input["transaction"]["입금계좌일련번호"].stringValue()
        val bank = input["transaction"]["입금금융회사일련번호"].stringValue()
        val sameRecipient = history.filter { it["입금계좌일련번호"].stringValue() == recipient && it["입금금융회사일련번호"].stringValue() == bank }
        fun mean(rows: List<tools.jackson.databind.JsonNode>) = if (rows.isEmpty()) 0.0 else rows.sumOf { it["거래금액"].doubleValue() } / rows.size
        val observed = mapOf(
            "sender7dCount" to recent7.size.toDouble(), "sender30dCount" to recent30.size.toDouble(), "sender90dCount" to historyCount.toDouble(),
            "sender30dMeanAmount" to mean(recent30), "sender90dMeanAmount" to mean(history),
            "sender90dMaxAmount" to (history.maxOfOrNull { it["거래금액"].doubleValue() } ?: 0.0),
            "distinctRecipients90d" to history.map { it["입금금융회사일련번호"].stringValue() to it["입금계좌일련번호"].stringValue() }.toSet().size.toDouble(),
            "recipient90dCount" to sameRecipient.size.toDouble(), "recipientBank90dCount" to history.count { it["입금금융회사일련번호"].stringValue() == bank }.toDouble(),
            "senderLifetimeCount" to senderCount.toDouble(), "senderLifetimeMeanAmount" to (if (senderCount == 0L) 0.0 else summary["senderAmountSum"].doubleValue() / senderCount),
            "senderLifetimeMaxAmount" to summary["senderAmountMax"].doubleValue(), "distinctRecipientsLifetime" to summary["distinctRecipients"].doubleValue(),
            "recipientLifetimeCount" to summary["recipientCount"].doubleValue(),
            "daysSinceLastSender" to (history.minOfOrNull { age(it) } ?: 91.0), "daysSinceLastRecipient" to (sameRecipient.minOfOrNull { age(it) } ?: 91.0),
        )
        val features = listOf(
            "amount_log", "time_bucket", "fund_code", "channel_code", "same_institution", "day_of_week",
            "sender_7d_count_log", "sender_30d_count_log", "sender_90d_count_log",
            "sender_30d_mean_amount_log", "sender_90d_mean_amount_log", "sender_90d_max_amount_log",
            "amount_to_30d_mean", "amount_to_90d_mean", "amount_to_90d_max", "sender_90d_distinct_recipients_log",
            "recipient_90d_count_log", "recipient_bank_90d_count_log", "same_channel_90d_share", "same_fund_90d_share", "same_time_90d_share",
            "days_since_sender", "days_since_recipient", "sender_all_count_log", "sender_all_mean_amount_log", "sender_all_max_amount_log",
            "amount_to_all_mean", "amount_to_all_max", "sender_all_distinct_recipients_log", "recipient_all_count_log", "recipient_bank_all_count_log",
            "same_channel_all_share", "same_fund_all_share", "days_since_first_sender", "days_since_last_sender_all", "days_since_last_recipient_all",
        ).associateWith { name ->
            when (name) {
                "amount_log" -> ln1p(input["transaction"]["거래금액"].doubleValue())
                "time_bucket" -> input["transaction"]["거래시간대"].doubleValue()
                "day_of_week" -> (date.dayOfWeek.value - 1).toDouble()
                "same_institution" -> if (input["transaction"]["출금금융회사일련번호"].stringValue() == bank) 1.0 else 0.0
                "days_since_sender" -> observed.getValue("daysSinceLastSender")
                "days_since_recipient" -> observed.getValue("daysSinceLastRecipient")
                "sender_7d_count_log" -> ln1p(recent7.size.toDouble())
                "sender_30d_count_log" -> ln1p(recent30.size.toDouble())
                "sender_90d_count_log" -> ln1p(historyCount.toDouble())
                "sender_90d_distinct_recipients_log" -> ln1p(observed.getValue("distinctRecipients90d"))
                "recipient_90d_count_log" -> ln1p(sameRecipient.size.toDouble())
                "recipient_bank_90d_count_log" -> ln1p(observed.getValue("recipientBank90dCount"))
                "sender_all_count_log" -> ln1p(senderCount.toDouble())
                "sender_all_distinct_recipients_log" -> ln1p(summary["distinctRecipients"].doubleValue())
                "recipient_all_count_log" -> ln1p(summary["recipientCount"].doubleValue())
                "recipient_bank_all_count_log" -> ln1p(summary["recipientBankCount"].doubleValue())
                else -> 0.0
            }
        }
        return mapper.writeValueAsString(mapOf(
            "riskScore" to 0.4,
            "alert" to true,
            "threshold" to 0.3,
            "modelVersion" to version,
            "featureSchemaVersion" to "bank-context-v1",
            "historyCount" to historyCount,
            "historyWindowStart" to window,
            "contextStatus" to status,
            "evidenceType" to "observed transaction history; not a causal explanation",
            "observedContext" to observed,
            "featureSnapshot" to features,
        )).toByteArray(StandardCharsets.UTF_8)
    }

    private fun input(source: String, destination: String, date: String, amount: Number, sourceInstitution: String = "10", destinationInstitution: String = "20") =
        """{"출금계좌일련번호":"$source","입금계좌일련번호":"$destination","출금금융회사일련번호":"$sourceInstitution","입금금융회사일련번호":"$destinationInstitution","자금구분":"0","거래금액":$amount,"거래시간대":9,"매체구분":"2","거래일자":"$date"}"""
}
