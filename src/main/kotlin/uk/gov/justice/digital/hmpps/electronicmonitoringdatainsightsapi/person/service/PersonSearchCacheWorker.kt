package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.service

import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Component
import java.util.concurrent.CompletableFuture

// PersonSearchCache deduplicates requests before submitting them, then calls the worker through Spring’s @Async proxy.
@Component
class PersonSearchCacheWorker {
  @Async("personSearchCacheExecutor")
  fun populate(search: () -> Unit): CompletableFuture<Void> {
    search()
    return CompletableFuture.completedFuture(null)
  }
}
