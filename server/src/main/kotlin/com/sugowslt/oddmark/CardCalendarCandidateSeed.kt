package com.sugowslt.oddmark

import java.nio.file.Path
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Component

/** Explicit seed path only. Default application startup never imports card data. */
@Component
@ConditionalOnExpression("\${fraud.card-calendar.enabled:false} or \${fraud.card-fiveclass.enabled:false}")
class CardCalendarCandidateSeed(
    private val reference: CardCalendarCandidateRepository,
    @Value("\${fraud.card-calendar.seed-manifest:}") private val seedManifest: String,
) : ApplicationRunner {
    override fun run(args: ApplicationArguments) {
        if (seedManifest.isNotBlank()) reference.importSeed(Path.of(seedManifest))
    }
}
