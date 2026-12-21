package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.service

import mu.KotlinLogging
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonNoPositionsException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonNotFoundException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonOutsideOrderPeriodException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonWrongEnforceableConditionException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.service.CurrentUserService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PagedPeople
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.Person
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository.PersonSearchCacheRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.EventType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.service.TimelineEventsService
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException

private val log = KotlinLogging.logger {}

@Service
class PersonSearchCache(
  private val repository: PersonSearchCacheRepository,
  private val transaction: TransactionTemplate,
  private val worker: PersonSearchCacheWorker,
  private val mapper: ObjectMapper,
  private val timelineEventsService: TimelineEventsService,
  private val currentUserService: CurrentUserService,
  @Value("\${person-search-cache.reset-hour:7}") resetHour: Int,
  @Value("\${person-search-cache.enabled:false}") private val enabled: Boolean,
) {
  private val resetTime = LocalTime.of(resetHour, 0)
  private val zone = ZoneId.of("Europe/London")
  private val pending = ConcurrentHashMap.newKeySet<String>()
  private val activeLeases = ConcurrentHashMap<UUID, String>()
  private val currentLease = ThreadLocal<SearchLease>()

  private data class SearchLease(val crn: String, val owner: UUID)

  fun clear(crn: String) {
    repository.invalidate(crn, Instant.now())
  }

  fun prefetch(crn: String, search: () -> Unit) {
    if (!enabled || !pending.add(crn)) return

    try {
      worker.populate {
        withSearchLease(crn) {
          if (shouldPrefetch(crn)) search()
        }
      }.whenComplete { _, exception ->
        pending.remove(crn)
        if (exception != null) {
          log.warn(exception) { "Background person search cache population failed for CRN $crn" }
        }
      }
    } catch (exception: RejectedExecutionException) {
      pending.remove(crn)
      log.warn(exception) { "Could not queue person search cache population for CRN $crn" }
    }
  }

  private fun <T : Any> withSearchLease(crn: String, allowUncachedFallback: Boolean = false, action: () -> T): T? {
    // The prefetch callback calls search on the same worker and already owns the lease.
    val previousLease = currentLease.get()
    if (previousLease?.crn == crn) return action()

    val lease = SearchLease(crn, UUID.randomUUID())
    while (true) {
      val acquired = try {
        repository.tryAcquireLease(crn, lease.owner) > 0
      } catch (exception: Exception) {
        if (!allowUncachedFallback) throw exception

        log.warn(exception) { "Could not acquire person search lease for CRN $crn. Searching without the cache." }
        return null
      }
      if (acquired) break

      try {
        Thread.sleep(250)
      } catch (exception: InterruptedException) {
        Thread.currentThread().interrupt()
        throw exception
      }
    }

    activeLeases[lease.owner] = crn
    currentLease.set(lease)
    try {
      return action()
    } finally {
      if (previousLease == null) currentLease.remove() else currentLease.set(previousLease)
      activeLeases.remove(lease.owner)
      try {
        repository.releaseLease(crn, lease.owner)
      } catch (exception: Exception) {
        log.warn(exception) { "Could not release person search lease for CRN $crn" }
      }
    }
  }

  @Scheduled(fixedDelay = 5000, scheduler = "personSearchLeaseScheduler")
  fun renewActiveLeases() {
    activeLeases.forEach { (owner, crn) ->
      try {
        if (repository.renewLease(crn, owner) == 0) activeLeases.remove(owner)
      } catch (exception: Exception) {
        log.warn(exception) { "Could not renew person search lease for CRN $crn" }
      }
    }
  }

  fun search(crn: String, filter: (List<Person>) -> PagedPeople, lookup: () -> List<Person>): PagedPeople {
    if (!enabled) return filter(lookup())

    val now = Instant.now()
    read(crn, cutoff(now))?.let { return filter(it) }

    return withSearchLease(crn, allowUncachedFallback = true) { searchWithLease(crn, filter, lookup) }
      ?: filter(lookup())
  }

  private fun searchWithLease(crn: String, filter: (List<Person>) -> PagedPeople, lookup: () -> List<Person>): PagedPeople {
    val lookupAt = Instant.now()
    read(crn, cutoff(lookupAt))?.let { return filter(it) }

    val startedAt = System.nanoTime()
    var cached = false
    var results: Int? = null
    try {
      val candidates = lookup()
      val people = try {
        filter(candidates)
      } catch (exception: Exception) {
        if (exception.isConfirmedNoMatch()) {
          results = 0
          if (lookupAt >= cutoff(Instant.now())) {
            // Store only the prefetch marker. Foreground searches still retry Athena.
            cached = write(crn, null, lookupAt, emptyList())
          }
        }
        throw exception
      }
      val personId = people.persons.firstOrNull()?.personId
      if (personId != null && lookupAt >= cutoff(Instant.now())) {
        cached = write(crn, personId, lookupAt, candidates)
      }
      results = people.persons.size
      return people
    } finally {
      try {
        timelineEventsService.record(
          startedAt = startedAt,
          userName = currentUserService.username(),
          crn = crn,
          eventType = EventType.POPULATE_SEARCH_PERSON_CACHE,
          results = results,
          detail = mapOf("cached" to cached),
        )
      } catch (exception: Exception) {
        log.warn(exception) { "Could not record person search cache population for CRN $crn" }
      }
    }
  }

  private fun Exception.isConfirmedNoMatch() = this is PersonNotFoundException ||
    this is PersonWrongEnforceableConditionException ||
    this is PersonOutsideOrderPeriodException ||
    this is PersonNoPositionsException

  private fun shouldPrefetch(crn: String): Boolean = try {
    !repository.hasConfirmedNoMatchOrFreshMatch(crn, cutoff(Instant.now()))
  } catch (exception: Exception) {
    log.warn(exception) { "Could not check person search cache for CRN $crn" }
    true
  }

  private fun read(crn: String, cutoff: Instant): List<Person>? = try {
    repository.findCandidates(crn, cutoff)
      ?.let { mapper.readValue(it, Array<Person>::class.java).toList() }
  } catch (exception: Exception) {
    log.warn(exception) { "Could not read person search cache for CRN $crn" }
    null
  }

  private fun write(crn: String, personId: String?, lookupAt: Instant, candidates: List<Person>): Boolean = try {
    val lease = checkNotNull(currentLease.get())
    val json = mapper.writeValueAsString(candidates)
    transaction.execute {
      // Renewing locks the lease row until the cache write commits and fences out expired owners.
      if (repository.renewLease(crn, lease.owner) == 0) return@execute false

      val cached = repository.upsert(crn, personId, lookupAt, json) > 0
      repository.releaseLease(crn, lease.owner)
      cached
    } == true
  } catch (exception: Exception) {
    log.warn(exception) { "Could not write person search cache for CRN $crn" }
    false
  }

  @Scheduled(cron = "0 0 \${person-search-cache.reset-hour:7} * * *", zone = "Europe/London")
  @SchedulerLock(name = "removeExpiredPersonSearchCacheEntries")
  fun removeExpiredEntries() {
    if (enabled) {
      repository.deleteExpired(cutoff(Instant.now()))
      repository.deleteExpiredLeases()
    }
  }

  private fun cutoff(now: Instant): Instant {
    val date = now.atZone(zone).toLocalDate()
    val today = date.atTime(resetTime).atZone(zone).toInstant()
    return if (now < today) date.minusDays(1).atTime(resetTime).atZone(zone).toInstant() else today
  }
}
