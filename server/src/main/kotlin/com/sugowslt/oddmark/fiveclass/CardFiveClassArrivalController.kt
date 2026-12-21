package com.sugowslt.oddmark.fiveclass

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@ConditionalOnProperty(name = ["fraud.card-fiveclass.enabled"], havingValue = "true")
@RequestMapping("/api/card/fiveclass-candidate/events")
internal class CardFiveClassArrivalController(private val repository: CardFiveClassArrivalRepository) {
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE], produces = [MediaType.APPLICATION_JSON_VALUE])
    fun create(@RequestBody body: ByteArray, @RequestHeader("Idempotency-Key", required = false) key: String?): ResponseEntity<ByteArray> {
        val command = ArrivalContract.parse(key,body) ?: return error(400,"Invalid request")
        val result = try { repository.ingest(command) } catch (_: Exception) { return error(503,"Storage unavailable") }
        return when (result) {
            is ArrivalOutcome.Retained -> json(201,result.body)
            ArrivalOutcome.Conflict -> error(409,"Identity conflict")
            ArrivalOutcome.Unverified -> error(422,"Unverified origin")
        }
    }
    @GetMapping("/{eventId}", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun get(@PathVariable eventId: String): ResponseEntity<ByteArray> {
        val id = ArrivalContract.id(eventId) ?: return error(400,"Invalid event ID")
        val body = try { repository.find(id) } catch (_: Exception) { return error(503,"Storage unavailable") }
            ?: return error(404,"Event not found")
        return json(200,body)
    }
    @GetMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
    fun list(@RequestParam(required = false) limit: String?, @RequestParam(required = false) cursor: String?): ResponseEntity<ByteArray> {
        val size = if (limit == null) 50 else {
            if (!limit.matches(Regex("[1-9][0-9]{0,2}"))) return error(400,"Invalid limit")
            limit.toInt().also { if (it !in 1..100) return error(400,"Invalid limit") }
        }
        val after = if (cursor == null) null else {
            if (!cursor.startsWith("v1:") || cursor.length != 39) return error(400,"Invalid cursor")
            ArrivalContract.id(cursor.substring(3)) ?: return error(400,"Invalid cursor")
        }
        val page = try { repository.page(size,after) } catch (_: Exception) { return error(503,"Storage unavailable") }
        val records = page.rows.map { row -> when (row) {
            is ArrivalRow.Available -> mapOf("eventId" to row.id,"status" to "available","receipt" to mapper.readTree(row.body))
            is ArrivalRow.Corrupt -> mapOf("eventId" to row.id,"status" to "storage_error")
        } }
        return json(200,mapper.writeValueAsBytes(mapOf("order" to "id_ascending", "consistency" to "live_refresh_required", "records" to records, "nextCursor" to page.nextCursor)))
    }
    private fun json(status: Int, body: ByteArray): ResponseEntity<ByteArray> = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body)
    private fun error(status: Int, message: String): ResponseEntity<ByteArray> = json(status,mapper.writeValueAsBytes(mapOf("error" to message)))
}
