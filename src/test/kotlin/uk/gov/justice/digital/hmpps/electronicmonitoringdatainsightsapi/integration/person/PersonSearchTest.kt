package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.person

import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.cache.CacheManager
import org.springframework.cache.interceptor.SimpleKey
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.reactive.server.expectBody
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonNoPositionsException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonOutsideOrderPeriodException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonWrongEnforceableConditionException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.wiremock.HmppsAuthApiExtension.Companion.hmppsAuth
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.repository.LatestGpsPingRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.api.ExistsInEMDI
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.api.PersonResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.Person
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository.PersonSearchCacheRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.service.PersonSearchCache
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatus
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatusResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.service.ServiceStatusCacheConfig
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.EventType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.repository.TimelineEventsRepository
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

@TestPropertySource(properties = ["person-match-alert.score-reject-threshold=30", "person-search-cache.enabled=true"])
class PersonSearchTest : IntegrationTestBase() {

  @Autowired
  private lateinit var timelineEventsRepository: TimelineEventsRepository

  @Autowired
  private lateinit var latestGpsPingRepository: LatestGpsPingRepository

  @Autowired
  private lateinit var personSearchCache: PersonSearchCache

  @Autowired
  private lateinit var personSearchCacheRepository: PersonSearchCacheRepository

  @Autowired
  private lateinit var cacheManager: CacheManager

  private val serviceStatusCache get() = requireNotNull(cacheManager.getCache(ServiceStatusCacheConfig.SERVICE_STATUS_CACHE_NAME))

  @BeforeEach
  fun clearServiceStatusCache() {
    serviceStatusCache.clear()
  }

  @Test
  fun `Search people returns mapped people`() {
    givenServiceStatus()
    stubProbationSearch("X234567")
    stubPersonSearch("123")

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
    assertThat(person.horId).isNull()
    assertThat(person.ceprId).isNull()
    assertThat(person.prisonId).isNull()
    assertThat(person.dob).isEqualTo(LocalDate.parse("1980-01-15"))
    assertThat(person.postCode).isEqualTo("SW1A 1AA")
    assertThat(person.city).isEqualTo("London")
    assertThat(person.street).isEqualTo("1 Test Street")
    assertThat(person.orderId).isEqualTo("ORDER123")
    assertThat(person.isMonitored).isTrue()
    assertThat(person.positionData?.latestPositionGpsDate).isEqualTo(Instant.parse("2026-10-27T12:00:00Z"))
    verifyAthenaStartQueryExecutionWithQuery("SELECT person_id, MAX(position_gps_date)", listOf("123456"))
    verifyAthenaStartQueryExecutionWithQuery("CASE WHEN c.is_monitored = TRUE THEN 0 ELSE 1 END", listOf("A1234BC", "X234567"))
    webTestClient.get()
      .uri("/people/123456/locations/latest?crn=X234567")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody()
      .jsonPath("$.latestPositionGpsDate").isEqualTo("2026-10-27T12:00:00Z")
    verifyAthenaStartQueryExecutionWithQuery("CASE WHEN c.is_monitored = TRUE THEN 0 ELSE 1 END", listOf("A1234BC", "X234567"))
  }

  @Test
  fun `Search people returns all eligible distinct people ordered by latest GPS date`() {
    stubPersonSearch(
      "123",
      "athenaResponses/people.search.multiple.caseload.json",
      "athenaResponses/people.search.multiple.latest-position.json",
    )

    val response = webTestClient.get()
      .uri("/people?nomisId=A1234BC")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody<PersonResponse>()
      .returnResult()
      .responseBody!!

    assertThat(response.persons.map { it.personId }).containsExactly("123457", "123456")
    assertThat(response.persons.map { it.orderId }).containsExactly("ORDER125", "ORDER124")
    assertThat(response.persons.map { it.positionData?.latestPositionGpsDate }).containsExactly(
      Instant.parse("2026-10-28T12:00:00Z"),
      Instant.parse("2026-10-27T12:00:00Z"),
    )
    assertThat(response.nextToken).isNull()
    verifyAthenaStartQueryExecutionWithQuery("WHERE c.grouped_date = (SELECT max(grouped_date) FROM matching_records)", listOf("A1234BC"))
    verifyAthenaStartQueryExecutionWithQuery(
      "WHERE person_id IN (CAST(? AS BIGINT), CAST(? AS BIGINT))",
      listOf("123456", "123457"),
    )
  }

  @Test
  fun `Search people only returns recent candidates when at least one has a recent ping`() {
    stubPersonSearch(
      "123",
      "athenaResponses/people.search.multiple.caseload.json",
      "athenaResponses/people.search.multiple.recent-position.json",
    )

    val response = webTestClient.get()
      .uri("/people?nomisId=A1234BC")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody<PersonResponse>()
      .returnResult()
      .responseBody!!

    assertThat(response.persons.map { it.personId }).containsExactly("123457")
    assertThat(response.persons.map { it.positionData?.latestPositionGpsDate }).containsExactly(
      Instant.parse("2026-10-28T12:00:00Z"),
    )
    verifyAthenaStartQueryExecutionWithQuery(
      "position_gps_date >= TIMESTAMP",
      listOf("123456", "123457"),
    )
    verifyAthenaStartQueryExecutionWithQuery("SELECT person_id, MAX(position_gps_date)", emptyList())
  }

  @Test
  fun `Search people retrieves and caches historical positions when no candidate has a recent ping`() {
    val crn = "X654326"
    personSearchCacheRepository.deleteById(crn)
    stubProbationSearch(crn)
    stubMatchingCprPerson(crn)
    stubPersonSearch(
      "123",
      gpsResponseFile = "athenaResponses/people.search.latest-position.empty.json",
      historicalGpsResponseFile = "athenaResponses/people.search.latest-position.json",
    )

    val response = searchByCrn(crn)

    val latestGpsDate = Instant.parse("2026-10-27T12:00:00Z")
    assertThat(response.persons.single().personId).isEqualTo("123456")
    assertThat(response.persons.single().positionData?.latestPositionGpsDate).isEqualTo(latestGpsDate)
    assertThat(latestGpsPingRepository.findGpsDate(crn)).isEqualTo(latestGpsDate)
    assertThat(searchByCrn(crn)).isEqualTo(response)
    verifyAthenaStartQueryExecutionWithQuery("position_gps_date >= TIMESTAMP", listOf("123456"))
    verifyAthenaStartQueryExecutionWithQuery("position_gps_date < TIMESTAMP", listOf("123456"))
  }

  @Test
  fun `Search people rejects a low scoring candidate without caching their latest GPS ping`() {
    val crn = "X234568"
    val username = "LOW_SCORE_TEST_USER"
    stubProbationSearch(crn)
    hmppsAuth.stubFor(
      get(urlPathEqualTo("/person/probation/$crn")).willReturn(
        okJson(
          """
          {
            "firstName": "Amy",
            "lastName": "White",
            "dateOfBirth": "1995-06-20",
            "addresses": [{"postcode": "BT99 9ZZ", "status": {"code": "M"}}],
            "identifiers": {"crns": ["$crn"], "prisonNumbers": ["A1234BC"]}
          }
          """.trimIndent(),
        ),
      ),
    )
    stubPersonSearch("123")

    webTestClient.get()
      .uri("/people?deliusId=$crn&enrichIds=true")
      .headers(setAuthorisation(username = username))
      .exchange()
      .expectStatus().isEqualTo(404)
      .expectBody()
      .jsonPath("$.userMessage").value<String> {
        assertThat(it).contains("LOW_MATCH_SCORE")
      }

    verifyAthenaStartQueryExecutionWithQuery("CASE WHEN c.is_monitored = TRUE THEN 0 ELSE 1 END", listOf("A1234BC", crn))
    verifyAthenaStartQueryExecutionWithQuery("SELECT person_id, MAX(position_gps_date)", listOf("123456"))
    val event = timelineEventsRepository.findAll()
      .single { it.crn == crn && it.userName == username && it.eventType == EventType.SEARCH_PERSON_BY_ID }
    assertThat(event.results).isEqualTo(0)
    assertThat(event.detail).isEmpty()
    assertThat(latestGpsPingRepository.findGpsDate(crn)).isNull()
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
    stubMatchingCprPerson("X123456")
    stubPersonSearch("123")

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
    verifyAthenaStartQueryExecutionWithQuery("CASE WHEN c.is_monitored = TRUE THEN 0 ELSE 1 END", listOf("X123456"))
  }

  @Test
  fun `Direct search refreshes an expired mapping and serves the next request from the cache`() {
    stubProbationSearch("X654321")
    stubMatchingCprPerson("X654321")
    stubPersonSearch("456")
    personSearchCacheRepository.deleteById("X654321")
    personSearchCacheRepository.upsert("X654321", "old-id", Instant.now().minus(Duration.ofDays(2)), "[]")

    val response = searchByCrn("X654321")
    assertThat(response.persons.single().personId).isEqualTo("123456")
    assertThat(searchByCrn("X654321")).isEqualTo(response)
    verifyAthenaStartQueryExecutionWithQuery("CASE WHEN c.is_monitored = TRUE THEN 0 ELSE 1 END", listOf("X654321"))
    verifyAthenaStartQueryExecutionWithQuery("SELECT person_id, MAX(position_gps_date)", listOf("123456"))
  }

  private fun givenServiceStatus(vararg statuses: ServiceStatus) {
    serviceStatusCache.put(SimpleKey.EMPTY, ServiceStatusResponse(statuses = statuses.toList()))
  }

  @Test
  fun `Clearing one CRN forces a fresh lookup and blocks an older cache write`() {
    val crn = "X654322"
    personSearchCacheRepository.deleteById(crn)
    val previousLookup = Instant.now().minusSeconds(1)
    personSearchCacheRepository.upsert(crn, "old-id", previousLookup, "[]")
    stubProbationSearch(crn)
    stubMatchingCprPerson(crn)
    stubPersonSearch("789")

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
    verifyAthenaStartQueryExecutionWithQuery("CASE WHEN c.is_monitored = TRUE THEN 0 ELSE 1 END", listOf(crn))
  }

  @Test
  fun `A confirmed miss still suppresses prefetch after the daily cutoff and a direct search can replace it`() {
    val crn = "X654324"
    personSearchCacheRepository.deleteById(crn)
    stubProbationSearch(crn)
    stubMatchingCprPerson(crn)
    stubQueryExecution("901", 1, "SUCCEEDED", "athenaResponses/people.search.empty.json")

    webTestClient.get()
      .uri("/people?deliusId=$crn")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isNotFound
      .expectBody()
      .jsonPath("$.code").isEqualTo("PERSON_NOT_FOUND")

    val miss = personSearchCacheRepository.findById(crn).orElseThrow()
    assertThat(miss.personId).isNull()
    val nextCutoff = miss.cachedAt.plusSeconds(1)
    assertThat(personSearchCacheRepository.hasConfirmedNoMatchOrFreshMatch(crn, nextCutoff)).isTrue()
    assertThat(personSearchCacheRepository.findCandidates(crn, Instant.EPOCH)).isNull()

    stubPersonSearch("902")
    assertThat(searchByCrn(crn).persons.single().personId).isEqualTo("123456")
    assertThat(personSearchCacheRepository.findById(crn).orElseThrow().personId).isEqualTo("123456")
  }

  @Test
  fun `Filter failures suppress prefetch beyond the daily cutoff and allow direct retries`() {
    val crn = "X654325"
    val candidates = listOf(Person(personId = "1"))
    personSearchCacheRepository.deleteById(crn)
    try {
      listOf(
        PersonWrongEnforceableConditionException("curfew"),
        PersonOutsideOrderPeriodException(),
        PersonNoPositionsException(true),
      ).forEach { failure ->
        assertThatThrownBy {
          personSearchCache.search(
            crn,
            filter = {
              assertThat(it).isSameAs(candidates)
              throw failure
            },
            lookup = { candidates },
          )
        }.isSameAs(failure)

        val entry = personSearchCacheRepository.findById(crn).orElseThrow()
        assertThat(entry.personId).isNull()
        assertThat(entry.candidates).isEqualTo("[]")
        assertThat(personSearchCacheRepository.hasConfirmedNoMatchOrFreshMatch(crn, entry.cachedAt.plusSeconds(1))).isTrue()
        assertThat(personSearchCacheRepository.findCandidates(crn, Instant.EPOCH)).isNull()
      }
    } finally {
      personSearchCacheRepository.deleteById(crn)
    }
  }

  private fun stubMatchingCprPerson(crn: String) {
    hmppsAuth.stubFor(
      get(urlPathEqualTo("/person/probation/$crn")).willReturn(
        okJson(
          """
          {
            "firstName": "John",
            "lastName": "Smith",
            "dateOfBirth": "1980-01-15",
            "addresses": [{"postcode": "SW1A 1AA", "status": {"code": "M"}}],
            "identifiers": {"crns": ["$crn"]}
          }
          """.trimIndent(),
        ),
      ),
    )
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
