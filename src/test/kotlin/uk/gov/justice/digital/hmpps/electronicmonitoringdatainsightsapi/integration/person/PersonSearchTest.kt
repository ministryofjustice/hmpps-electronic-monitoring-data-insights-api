package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.person

import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.cache.CacheManager
import org.springframework.cache.interceptor.SimpleKey
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.reactive.server.expectBody
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.wiremock.HmppsAuthApiExtension.Companion.hmppsAuth
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.repository.LatestGpsPingRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.api.ExistsInEMDI
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.api.PersonResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatus
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatusResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.service.ServiceStatusCacheConfig
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.EventType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.repository.TimelineEventsRepository
import java.time.LocalDate

@TestPropertySource(properties = ["cpr.enabled=true", "person-match-alert.score-reject-threshold=30", "person-search-cache.enabled=true"])
class PersonSearchTest : IntegrationTestBase() {

  @Autowired
  private lateinit var timelineEventsRepository: TimelineEventsRepository

  @Autowired
  private lateinit var latestGpsPingRepository: LatestGpsPingRepository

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

    verifyAthenaStartQueryExecutionCount(1)
    webTestClient.get()
      .uri("/people/123456/locations/latest?crn=X234567")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody()
      .jsonPath("$.latestPositionGpsDate").isEqualTo("2026-10-27T12:00:00Z")
    verifyAthenaStartQueryExecutionCount(1)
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
    stubQueryExecution(
      "123",
      1,
      "SUCCEEDED",
      "athenaResponses/people.search.success.json",
    )

    webTestClient.get()
      .uri("/people?deliusId=$crn&enrichIds=true")
      .headers(setAuthorisation(username = username))
      .exchange()
      .expectStatus().isEqualTo(404)
      .expectBody()
      .jsonPath("$.userMessage").value<String> {
        assertThat(it).contains("CRN $crn", "LOW_MATCH_SCORE")
      }

    verifyAthenaStartQueryExecutionCount(1)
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
  fun `Exists endpoint returns the correct URL`() {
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
  }

  private fun givenServiceStatus(vararg statuses: ServiceStatus) {
    serviceStatusCache.put(SimpleKey.EMPTY, ServiceStatusResponse(statuses = statuses.toList()))
  }
}
