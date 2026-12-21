package com.sugowslt.oddmark

import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import tools.jackson.databind.JsonNode

/** The22 label-free source fields; identities are used for history lookup only. */
data class CardCalendarTransaction(val fields: Map<String, String?>, val date: LocalDate, val hour: Int) {
    val card: String get() = fields.getValue("카드KEY")!!
    val merchant: String get() = fields.getValue("가맹점KEY")!!
    val tick: Long get() = (date.toEpochDay() + 719163L) * 24 + hour

    companion object {
        val fields = listOf("가맹점KEY", "가맹점광역시도코드", "가맹점상태코드", "가맹점승인업종코드", "가맹점형태구분코드",
            "개인법인구분코드_가맹점", "개인법인구분코드_회원", "국내해외여부", "남녀구분코드", "로고구분코드", "승인거래코드",
            "승인발생경로코드", "승인시간대", "승인일자", "연령", "인터넷판매여부", "일시불할부구분코드", "카드KEY",
            "카드구분코드", "카드이용한도금액", "통합승인금액", "할부가능개월수")
        val categories = fields.toSet() - setOf("가맹점KEY", "카드KEY", "승인시간대", "승인일자", "카드이용한도금액", "통합승인금액", "할부가능개월수")
        private val dateFormat = DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT)

        fun parse(node: JsonNode?): CardCalendarTransaction? {
            if (node?.isObject != true || node.properties().map { it.key }.toSet() != fields.toSet()) return null
            val values = linkedMapOf<String, String?>()
            for (name in fields) {
                val value = node[name] ?: return null
                if (name in categories) {
                    if (!value.isNull && (!value.isString || value.stringValue().length > 64)) return null
                    values[name] = if (value.isNull) null else value.stringValue()
                } else if (name in setOf("카드KEY", "가맹점KEY", "승인일자")) {
                    if (!value.isString || value.stringValue().length !in 1..64 || value.stringValue().trim() != value.stringValue()) return null
                    values[name] = value.stringValue()
                } else {
                    if (name != "통합승인금액" && name != "승인시간대" && (value.isNull || value.isString && value.stringValue().isEmpty())) {
                        values[name] = null; continue
                    }
                    if (!value.isNumber && !value.isString) return null
                    val text = if (value.isString) value.stringValue() else value.toString()
                    if (text.length !in 1..64) return null
                    val decimal = text.toBigDecimalOrNull() ?: return null
                    val number = decimal.toDouble()
                    if (decimal.signum() < 0 || !number.isFinite() || decimal.signum() > 0 && number == 0.0) return null
                    if (name == "통합승인금액" && decimal >= BigDecimal("1E17")) return null
                    values[name] = decimal.stripTrailingZeros().toString()
                }
            }
            val rawDate = values["승인일자"] ?: return null
            if (!rawDate.matches(Regex("[0-9]{8}"))) return null
            val day = try { LocalDate.parse(rawDate, dateFormat) } catch (_: IllegalArgumentException) { return null }
                catch (_: java.time.format.DateTimeParseException) { return null }
            if (day.year < 1) return null
            val hour = try { values.getValue("승인시간대")!!.toBigDecimal().intValueExact() } catch (_: ArithmeticException) { return null }
            if (hour !in 0..23) return null
            values["승인시간대"] = hour.toString()
            return CardCalendarTransaction(values, day, hour)
        }
    }
}
