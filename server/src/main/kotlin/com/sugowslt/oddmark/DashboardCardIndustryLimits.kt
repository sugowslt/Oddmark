package com.sugowslt.oddmark

// Highest positive amount among normal 2021–2023 Q3 AI Hub card payments
// in each exact dashboard cohort with at least 100 fit examples.
private val overseasPointOfSaleSharedCardLimits = mapOf(
    "5814" to 284_000L, // Fast food, 123 normal fit payments.
    "4121" to 290_000L, // Taxi, 168 normal fit payments.
)

internal fun dashboardCardIndustryReviewLimit(fields: Map<String, String?>): Long? {
    if (fields["국내해외여부"] != "1" || fields["승인거래코드"] != "60" ||
        fields["승인발생경로코드"] != "O" || fields["카드구분코드"] != "4") return null
    return overseasPointOfSaleSharedCardLimits[fields["가맹점승인업종코드"]]
}
