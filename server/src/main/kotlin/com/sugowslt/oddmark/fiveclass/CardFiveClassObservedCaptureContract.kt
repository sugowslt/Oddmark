package com.sugowslt.oddmark.fiveclass

import java.util.Collections
import com.sugowslt.oddmark.CardCalendarTransaction
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import tools.jackson.databind.JsonNode

internal sealed interface CaptureMember {
    data class Dataset(val datasetId: String, val eventId: String) : CaptureMember
    data class Arrival(val eventId: String) : CaptureMember
}

internal enum class CaptureOverflow { ROWS, MONTHS, BYTES }

internal sealed interface CaptureResult {
    class Prepared(
        val targetId: String,
        val datasetId: String,
        members: List<CaptureMember>,
        completeMonths: List<String>,
        input: ByteArray,
        val inputSha256: String,
    ) : CaptureResult {
        val members: List<CaptureMember> = Collections.unmodifiableList(members.toList())
        val completeMonths: List<String> = Collections.unmodifiableList(completeMonths.toList())
        private val storedInput = input.copyOf()
        val input: ByteArray get() = storedInput.copyOf()
    }
    data object InvalidTargetId : CaptureResult
    data object TargetMissing : CaptureResult
    data object SourceUnavailable : CaptureResult
    data class Overflow(val kind: CaptureOverflow) : CaptureResult
    data object Corrupt : CaptureResult
}

internal class CaptureLimit(val kind: CaptureOverflow) : RuntimeException()

internal const val INPUT_LIMIT = 64 * 1024 * 1024
internal const val METADATA_LIMIT = 8 * 1024 * 1024
internal const val SOURCE_LIMIT = 16 * 1024
internal const val ARRIVAL_LIMIT = 65536
internal val captureDigestPattern = Regex("[a-f0-9]{64}")
private const val POLICY = "observed-only-unverified-v1"

internal fun utf8(value: String): ByteArray {
    val encoded = Charsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(value))
    return ByteArray(encoded.remaining()).also { encoded.get(it) }
}

internal class BoundedBytes(private val limit: Int) : java.io.OutputStream() {
    private val out = java.io.ByteArrayOutputStream()
    override fun write(b: Int) {
        if (out.size() == limit) throw CaptureLimit(CaptureOverflow.BYTES)
        out.write(b)
    }
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (out.size().toLong() + length > limit) throw CaptureLimit(CaptureOverflow.BYTES)
        out.write(bytes, offset, length)
    }
    fun literal(text: String) = write(text.toByteArray(Charsets.US_ASCII))
    fun bytes(): ByteArray = out.toByteArray()
}

internal fun captureSha(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

internal fun framedDigest(metadata: ByteArray, input: ByteArray): String {
    val hash = MessageDigest.getInstance("SHA-256")
    hash.update("observed-capture-v1\n".toByteArray(Charsets.US_ASCII))
    for (bytes in listOf(metadata, input)) {
        hash.update(ByteBuffer.allocate(8).putLong(bytes.size.toLong()).array())
        hash.update(bytes)
    }
    return HexFormat.of().formatHex(hash.digest())
}

internal fun transaction(node: JsonNode?): CardCalendarTransaction {
    val parsed = requireNotNull(CardCalendarTransaction.parse(node))
    require(node == mapper.valueToTree<JsonNode>(parsed.fields))
    require(parsed.fields.getValue("통합승인금액")!!.toDouble() < 1e17)
    return parsed
}

internal fun checkedBinding(id: String, binding: JsonNode): ArrivalCommand {
    require(binding.isObject && binding.properties().map { it.key }.toSet() == setOf("origin", "transaction"))
    val command = requireNotNull(ArrivalContract.parse("capture", mapper.writeValueAsBytes(mapOf(
        "eventId" to id, "origin" to binding["origin"], "transaction" to binding["transaction"]))))
    require(binding == mapper.readTree(command.eventBinding()))
    return command
}

private val CaptureMember.id: String get() = when (this) {
    is CaptureMember.Dataset -> eventId
    is CaptureMember.Arrival -> eventId
}
private fun CaptureMember.wire(): List<String> = when (this) {
    is CaptureMember.Dataset -> listOf("dataset", datasetId, eventId)
    is CaptureMember.Arrival -> listOf("arrival", eventId)
}

internal class CaptureMembership(private val target: ArrivalCommand, private val dataset: String) {
    val members = ArrayList<CaptureMember>()
    private val identities = HashSet<CaptureMember>()
    private val months = HashSet<java.time.YearMonth>()
    private var lastTick = Long.MIN_VALUE

    fun append(member: CaptureMember, row: CardCalendarTransaction) {
        if (members.size == 40000) throw CaptureLimit(CaptureOverflow.ROWS)
        when (member) {
            is CaptureMember.Dataset -> require(member.datasetId == dataset && captureDigestPattern.matches(member.eventId))
            is CaptureMember.Arrival -> require(ArrivalContract.id(member.eventId) != null && member.eventId != target.eventId)
        }
        require(identities.add(member))
        require(row.tick < target.transaction.tick && (row.card == target.transaction.card || row.merchant == target.transaction.merchant))
        require(row.tick >= lastTick)
        if (row.tick == lastTick) {
            val prior = members.last()
            require(if ((prior is CaptureMember.Dataset) == (member is CaptureMember.Dataset)) prior.id < member.id
                else prior is CaptureMember.Dataset)
        }
        months.add(java.time.YearMonth.from(row.date))
        if (months.size > 120) throw CaptureLimit(CaptureOverflow.MONTHS)
        lastTick = row.tick
        members.add(member)
    }
}

internal class CaptureDocument(val metadata: ByteArray, val input: ByteArray, val prepared: CaptureResult.Prepared)

internal class CaptureEncoder(val target: ArrivalCommand, private val dataset: String) {
    private val membership = CaptureMembership(target, dataset)
    private val input = BoundedBytes(INPUT_LIMIT)
    init {
        input.literal("{\"transaction\":")
        input.write(fieldBytes(target.transaction))
        input.literal(",\"history\":[")
    }
    fun append(member: CaptureMember, row: CardCalendarTransaction) {
        membership.append(member, row)
        if (membership.members.size > 1) input.literal(",")
        input.write(fieldBytes(row))
    }
    fun finish(): CaptureDocument {
        input.literal("]}")
        val bytes = input.bytes()
        val digest = captureSha(bytes)
        val members = membership.members
        return CaptureDocument(metadata(target, dataset, members, digest), bytes,
            CaptureResult.Prepared(target.eventId, dataset, members, emptyList(), bytes, digest))
    }
}

private fun fieldBytes(row: CardCalendarTransaction) = utf8(mapper.writeValueAsString(row.fields))

private fun metadata(target: ArrivalCommand, dataset: String, members: List<CaptureMember>, digest: String): ByteArray {
    val bytes = BoundedBytes(METADATA_LIMIT)
    bytes.literal("{\"version\":1,\"targetId\":\"")
    bytes.literal(target.eventId)
    bytes.literal("\",\"binding\":")
    bytes.write(utf8(target.eventBinding()))
    bytes.literal(",\"datasetId\":\"")
    bytes.literal(dataset)
    bytes.literal("\",\"policy\":\"")
    bytes.literal(POLICY)
    bytes.literal("\",\"completeMonths\":[],\"rowCount\":")
    bytes.literal(members.size.toString())
    bytes.literal(",\"members\":[")
    members.forEachIndexed { i, member ->
        if (i > 0) bytes.literal(",")
        bytes.write(mapper.writeValueAsBytes(member.wire()))
    }
    bytes.literal("],\"inputSha256\":\"")
    bytes.literal(digest)
    bytes.literal("\"}")
    return bytes.bytes()
}

private class CaptureCursor(private val input: ByteArray) {
    private var pos = 0
    fun expect(bytes: ByteArray) {
        require(bytes.size <= input.size - pos &&
            java.util.Arrays.equals(bytes, 0, bytes.size, input, pos, pos + bytes.size))
        pos += bytes.size
    }
    fun literal(value: String) = expect(value.toByteArray(Charsets.US_ASCII))
    fun digest(): String {
        require(input.size - pos >= 64)
        val value = String(input, pos, 64, Charsets.US_ASCII)
        require(captureDigestPattern.matches(value))
        pos += 64
        return value
    }
    fun rowCount(): Int {
        val start = pos
        while (pos < input.size && input[pos].toInt() in '0'.code..'9'.code) {
            require(pos - start < 5)
            pos++
        }
        val raw = String(input, start, pos - start, Charsets.US_ASCII)
        return raw.toInt().also { require(it in 0..40000 && it.toString() == raw) }
    }
    fun fragment(open: Char, close: Char, limit: Int): ByteArray {
        val start = pos
        require(pos < input.size && input[pos].toInt() == open.code)
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in start until minOf(input.size, start + limit)) {
            val c = input[i].toInt()
            if (escaped) escaped = false
            else if (quoted && c == '\\'.code) escaped = true
            else if (c == '"'.code) quoted = !quoted
            else if (!quoted && c == open.code) depth++
            else if (!quoted && c == close.code && --depth == 0) {
                pos = i + 1
                return input.copyOfRange(start, pos)
            }
        }
        throw IllegalArgumentException("Invalid bounded JSON value")
    }
    fun member(): CaptureMember {
        val raw = fragment('[', ']', 192)
        val node = ArrivalContract.json(raw)
        require(node.isArray && node.size() in 2..3 && node.values().all { it.isString })
        val member = when (node[0].stringValue()) {
            "dataset" -> { require(node.size() == 3); CaptureMember.Dataset(node[1].stringValue(), node[2].stringValue()) }
            "arrival" -> { require(node.size() == 2); CaptureMember.Arrival(node[1].stringValue()) }
            else -> throw IllegalArgumentException("Invalid member")
        }
        require(raw.contentEquals(mapper.writeValueAsBytes(member.wire())))
        return member
    }
    fun row(): CardCalendarTransaction {
        val raw = fragment('{', '}', SOURCE_LIMIT)
        return transaction(ArrivalContract.json(raw)).also { require(raw.contentEquals(fieldBytes(it))) }
    }
    fun end() = require(pos == input.size)
}

internal fun decodeCapture(id: String, version: Int, metadataBytes: ByteArray, input: ByteArray, framed: String): CaptureResult.Prepared {
    require(version == 1 && metadataBytes.size <= METADATA_LIMIT && input.size <= INPUT_LIMIT)
    require(framed == framedDigest(metadataBytes, input))
    val meta = CaptureCursor(metadataBytes)
    meta.literal("{\"version\":1,\"targetId\":\"$id\",\"binding\":")
    val rawBinding = meta.fragment('{', '}', ARRIVAL_LIMIT)
    val command = checkedBinding(id, ArrivalContract.json(rawBinding))
    require(rawBinding.contentEquals(utf8(command.eventBinding())))
    meta.literal(",\"datasetId\":\"")
    val dataset = meta.digest()
    meta.literal("\",\"policy\":\"$POLICY\",\"completeMonths\":[],\"rowCount\":")
    val count = meta.rowCount()
    meta.literal(",\"members\":[")
    val history = CaptureCursor(input)
    history.literal("{\"transaction\":")
    history.expect(fieldBytes(command.transaction))
    history.literal(",\"history\":[")
    val membership = CaptureMembership(command, dataset)
    repeat(count) { i ->
        if (i > 0) { meta.literal(","); history.literal(",") }
        membership.append(meta.member(), history.row())
    }
    val digest = captureSha(input)
    meta.literal("],\"inputSha256\":\"$digest\"}")
    meta.end()
    history.literal("]}")
    history.end()
    return CaptureResult.Prepared(id, dataset, membership.members, emptyList(), input, digest)
}
