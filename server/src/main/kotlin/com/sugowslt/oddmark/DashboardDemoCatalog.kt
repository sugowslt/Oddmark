package com.sugowslt.oddmark

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.springframework.beans.factory.ObjectProvider
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

data class DashboardTransactionDisplay(val occurredAt: LocalDateTime, val name: String)

internal data class DashboardOption(val id: String, val label: String)

internal fun dashboardBankToday(): LocalDate = LocalDate.now(ZoneId.of("Asia/Seoul"))

internal enum class DashboardCardIndustry(
    val option: DashboardOption,
    vararg val merchantCodes: String,
) {
    // AI Hub 71925 guide v1.4 defines approval 60 as overseas purchase and card type 4 as shared.
    // The Visa Merchant Data Standards Manual defines these overseas MCCs.
    DINING(DashboardOption("dining", "식당·카페"), "5812"),
    FAST_FOOD(DashboardOption("fast-food", "패스트푸드"), "5814"),
    BAR(DashboardOption("bar", "주점"), "5813"),
    BAKERY(DashboardOption("bakery", "베이커리"), "5462"),
    GROCERY(DashboardOption("grocery", "마트·슈퍼마켓"), "5411"),
    TAXI(DashboardOption("taxi", "택시·차량 호출"), "4121"),
    LODGING(DashboardOption("lodging", "호텔·숙박"), "7011"),
    TRAVEL(DashboardOption("travel", "여행사·투어"), "4722"),
    AIRLINE(DashboardOption("airline", "항공사"), "4511"),
    RAIL(DashboardOption("rail", "철도"), "4112"),
    DEPARTMENT_STORE(DashboardOption("department-store", "백화점"), "5311"),
    BEAUTY(DashboardOption("beauty", "뷰티"), "5977", "7230", "7298"),
    BOOKSTORE(DashboardOption("bookstore", "서점"), "5942"),
    PHARMACY(DashboardOption("pharmacy", "약국"), "5912"),
    CLINIC(DashboardOption("clinic", "의원·치과"), "8011", "8021"),
    FUEL(DashboardOption("fuel", "주유소"), "5541", "5542"),
    ;

    companion object {
        // Compatibility with the first verified three-industry seed.
        val legacyAnchors = mapOf(
            "dining" to "c787095d67412e98e79c8288af47d32c12881a0b76026d5b2619dfbdd2ca8dd3",
            "fast-food" to "e1620dfb1e2451425c92d81fcab4818c6fa914667ba63e5eb77481258f0e195a",
            "bookstore" to "c62e2864ae825775870d2104ca1a1321360115579581cc4663cc433adad61ec7",
        )
    }
}

internal fun dashboardCardIndustryLabel(fields: Map<String, String?>): String? =
    if (fields["국내해외여부"] == "1" && fields["승인거래코드"] == "60") {
        DashboardCardIndustry.entries.firstOrNull { fields["가맹점승인업종코드"] in it.merchantCodes }?.option?.label
    } else null

@Component
class DashboardDemoCatalog(
    private val references: ObjectProvider<CardCalendarCandidateRepository>,
    private val jdbc: JdbcTemplate,
    private val mapper: ObjectMapper,
) {
    internal data class CardContext(
        val industry: DashboardCardIndustry,
        val template: CardCalendarTransaction,
        val paymentMethod: DashboardOption,
    ) {
        val availableFrom: LocalDateTime = template.date.atTime(template.hour, 0).plusHours(1)

        fun transaction(occurredAt: LocalDateTime, amount: String, mapper: ObjectMapper): CardCalendarTransaction? {
            if (occurredAt < availableFrom) return null
            val fields = template.fields + mapOf(
                "승인일자" to occurredAt.toLocalDate().format(DateTimeFormatter.BASIC_ISO_DATE),
                "승인시간대" to occurredAt.hour.toString(),
                "통합승인금액" to amount,
            )
            return CardCalendarTransaction.parse(mapper.valueToTree<JsonNode>(fields))
        }
    }

    internal fun cardContexts(): List<CardContext> {
        val dataset = references.ifAvailable?.activeDescriptor() ?: return emptyList()
        val anchors = dataset.dashboardAnchors ?: DashboardCardIndustry.legacyAnchors
        return DashboardCardIndustry.entries.mapNotNull { industry ->
            val anchor = anchors[industry.option.id] ?: return@mapNotNull null
            val template = jdbc.query(
                "SELECT raw_values FROM card_calendar_history WHERE dataset_id=? AND event_id=?",
                { rs, _ ->
                    val values = mapper.readTree(rs.getString(1))
                    val fields = CardCalendarTransaction.fields.mapIndexed { index, name ->
                        name to values[index].takeUnless { it.isNull }?.stringValue()
                    }.toMap()
                    CardCalendarTransaction.parse(mapper.valueToTree<JsonNode>(fields))
                },
                dataset.datasetId,
                anchor,
            ).singleOrNull()
            val transaction = template?.takeIf {
                dashboardCardIndustryLabel(it.fields) == industry.option.label &&
                    it.fields["승인발생경로코드"] == "O"
            } ?: return@mapNotNull null
            val paymentMethod = paymentMethods[transaction.fields["카드구분코드"]] ?: return@mapNotNull null
            CardContext(industry, transaction, paymentMethod)
        }
    }

    internal companion object {
        val paymentMethods = mapOf(
            "4" to DashboardOption("shared-overseas", "공용 카드 · 해외 구매"),
            "1" to DashboardOption("personal-overseas", "본인 카드 · 해외 구매"),
        )

        // AI Hub 71925 guide v1.4: 일반 자금 0, 인터넷 뱅킹 2, 휴대전화 4.
        val bankMethods = linkedMapOf(
            DashboardOption("internet", "인터넷 뱅킹") to "2",
            DashboardOption("mobile", "휴대전화") to "4",
        )
        val bankRecipient = DashboardOption("demo-recipient", "시연 수취처")

        // Existing synthetic account pair used in dashboard and contextual model integration.
        const val bankSourceAccount = "DEMO-SENDER-01"
        const val bankDestinationAccount = "DEMO-RECEIVER-01"
        const val bankSourceInstitution = "DEMO-BANK-01"
        const val bankDestinationInstitution = "DEMO-BANK-02"
        const val bankFundType = "0"
    }
}
