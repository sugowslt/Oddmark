package com.sugowslt.oddmark

import org.springframework.beans.factory.annotation.Value
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class DashboardSessionController(
    @Value("\${fraud.dashboard-preview:false}") private val preview: Boolean,
    @Value("\${fraud.bank-v2-candidate-enabled:false}") private val candidateEnabled: Boolean,
) {
    @GetMapping("/api/dashboard/session")
    fun session(): Map<String, Any> = mapOf(
        "preview" to preview,
        "ledgerScope" to if (preview) "isolated_preview" else "existing_local",
        "replayEnabled" to (preview && candidateEnabled),
        "releaseReady" to false,
        "activeTransferAlgorithm" to "HistGradientBoostingClassifier",
        "latestXgboostCandidateServed" to (preview && candidateEnabled),
        "closedWindowAlgorithm" to if (preview) "XGBoost" else "HistGradientBoostingClassifier",
    )
}
