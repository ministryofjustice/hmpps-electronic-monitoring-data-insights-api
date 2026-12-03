package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.person

import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.cache.CacheManager
import org.springframework.cache.interceptor.SimpleKey
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.reactive.server.expectBody
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.api.ExistsInEMDI
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.api.PersonResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository.PersonSearchCacheRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatus
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatusResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.service.ServiceStatusCacheConfig
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.EventType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.repository.TimelineEventsRepository
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

@TestPropertySource(properties = ["person-search-cache.enabled=true"])
class PersonSearchTest : IntegrationTestBase() {

  @Autowired
  private lateinit var personSearchCacheRepository: PersonSearchCacheRepository

  @Autowired
  private lateinit var timelineEventsRepository: TimelineEventsRepository

  @Autowired
  private lateinit var cacheManager: CacheManager

  private val serviceStatusCache get() = requireNotNull(cacheManager.getCache(ServiceStatusCacheConfig.SERVICE_STATUS_CACHE_NAME))

  private fun givenServiceStatus(vararg statuses: ServiceStatus) {
    serviceStatusCache.put(SimpleKey.EMPTY, ServiceStatusResponse(statuses = statuses.toList()))
  }

  @Test
  fun `Search people returns mapped people`() {
    givenServiceStatus()
    stubProbationSearch("X234567")
    stubQueryExecution(
      "123",
      1,
      "SUCCEEDED",
      "athenaResponses/people.search.success.json",
    )

    val response = webTestClient.get()
      .uri("/people?nomisId=A1234BC&deliusId=X234567&enrichIds=false")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody<PersonResponse>()
      .returnResult()
      .responseBody!!

    assertThat(response.persons).hasSize(1)
    assertThat(response.nextToken).isNull()

    val person = response.persons.first()
    assertThat(person.personId).isEqualTo("123456")
    assertThat(person.consumerId).isEqualTo("consumer-123")
    assertThat(person.personName).isEqualTo("John Smith")
    assertThat(person.nomisId).isEqualTo("A1234BC")
    assertThat(person.pncId).isEqualTo("2000/123456A")
    assertThat(person.deliusId).isEqualTo("DEL12346")
    assertThat(person.horId).isEqualTo("HOR123")
    assertThat(person.ceprId).isEqualTo("CEPR001")
    assertThat(person.prisonId).isEqualTo("PRISON123")
    assertThat(person.dob).isEqualTo(LocalDate.parse("1980-01-15"))
    assertThat(person.postCode).isEqualTo("SW1A 1AA")
    assertThat(person.city).isEqualTo("London")
    assertThat(person.street).isEqualTo("1 Test Street")
    assertThat(person.orderId).isEqualTo("ORDER123")

    verifyAthenaStartQueryExecutionWithQuery("WITH matching_records AS", listOf("A1234BC", "X234567"))
    webTestClient.get()
      .uri("/people/123456/locations/latest?crn=X234567")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody()
      .jsonPath("$.latestPositionGpsDate").isEqualTo("2026-10-27T12:00:00Z")
    verifyAthenaStartQueryExecutionWithQuery("WITH matching_records AS", listOf("A1234BC", "X234567"))
  }

  @Test
  fun `Search people returns 404 when no people found`() {
    stubQueryExecution(
      "123",
      1,
      "SUCCEEDED",
      "athenaResponses/people.search.empty.json",
    )

    webTestClient.get()
      .uri("/people?nomisId=A1234BC")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isNotFound
      .expectBody()
      .jsonPath("$.code").isEqualTo("PERSON_NOT_FOUND")
  }

  @Test
  fun `Search people returns bad request when query parameters are invalid`() {
    webTestClient.get()
      .uri("/people")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isBadRequest
  }

  @Test
  fun `Exists endpoint returns the correct URL and warms the person search cache`() {
    personSearchCacheRepository.deleteById("X123456")
    val startedAt = Instant.now()
    stubProbationSearch("X123456")
    stubQueryExecution(
      "123",
      1,
      "SUCCEEDED",
      "athenaResponses/people.search.success.json",
    )

    val response = webTestClient.get()
      .uri("/people/exists/X123456")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody<ExistsInEMDI>()
      .returnResult()
      .responseBody!!

    assertThat(response.uri.toString()).isEqualTo("http://localhost:8081/people/X123456/locations")

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      assertThat(personSearchCacheRepository.findById("X123456"))
        .hasValueSatisfying { entry -> assertThat(entry.personId).isEqualTo("123456") }
      assertThat(timelineEventsRepository.findAll())
        .anySatisfy { event ->
          assertThat(event.crn).isEqualTo("X123456")
          assertThat(event.eventType).isEqualTo(EventType.POPULATE_SEARCH_PERSON_CACHE)
          assertThat(event.occurredAt).isAfterOrEqualTo(startedAt)
          assertThat(event.durationMs).isNotNull().isNotNegative()
        }
    }

    assertThat(searchByCrn("X123456").persons.single().personId).isEqualTo("123456")
    verifyAthenaStartQueryExecutionWithQuery("WITH matching_records AS", listOf("X123456"))
  }

  @Test
  fun `Direct search refreshes an expired mapping and serves the next request from the cache`() {
    stubProbationSearch("X654321")
    stubQueryExecution("456", 1, "SUCCEEDED", "athenaResponses/people.search.success.json")
    personSearchCacheRepository.deleteById("X654321")
    personSearchCacheRepository.upsert("X654321", "old-id", Instant.now().minus(Duration.ofDays(2)), "[]")

    val response = searchByCrn("X654321")
    assertThat(response.persons.single().personId).isEqualTo("123456")
    assertThat(searchByCrn("X654321")).isEqualTo(response)
    verifyAthenaStartQueryExecutionWithQuery("WITH matching_records AS", listOf("X654321"))
  }

  @Test
  fun `Clearing one CRN forces a fresh lookup and blocks an older cache write`() {
    val crn = "X654322"
    personSearchCacheRepository.deleteById(crn)
    val previousLookup = Instant.now().minusSeconds(1)
    personSearchCacheRepository.upsert(crn, "old-id", previousLookup, "[]")
    stubProbationSearch(crn)
    stubQueryExecution("789", 1, "SUCCEEDED", "athenaResponses/people.search.success.json")

    webTestClient.delete()
      .uri("/people/search-cache/$crn")
      .headers(setAuthorisation(roles = listOf("ROLE_EM_DATA_INSIGHTS__RO")))
      .exchange()
      .expectStatus().isForbidden
    assertThat(personSearchCacheRepository.findById(crn).orElseThrow().personId).isEqualTo("old-id")

    webTestClient.delete()
      .uri("/people/search-cache/$crn")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isNoContent

    assertThat(personSearchCacheRepository.findById(crn).orElseThrow().candidates).isNull()
    assertThat(personSearchCacheRepository.upsert(crn, "old-id", previousLookup, "[]")).isZero()
    assertThat(searchByCrn(crn).persons.single().personId).isEqualTo("123456")
    verifyAthenaStartQueryExecutionWithQuery("WITH matching_records AS", listOf(crn))
  }

  private fun searchByCrn(crn: String): PersonResponse = webTestClient.get()
    .uri("/people?deliusId=$crn")
    .headers(setAuthorisation())
    .exchange()
    .expectStatus().isOk
    .expectBody<PersonResponse>()
    .returnResult()
    .responseBody!!
}
