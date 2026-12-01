package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.person

import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.wiremock.HmppsAuthApiExtension.Companion.hmppsAuth
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository.PersonSearchCacheRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.EventType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.repository.TimelineEventsRepository
import java.time.Duration
import java.time.Instant

@TestPropertySource(properties = ["person-search-cache.enabled=true", "access-control.enabled=true", "cpr.enabled=true"])
class AuthenticatedPersonSearchPrefetchTest : IntegrationTestBase() {

  @Autowired
  private lateinit var cacheRepository: PersonSearchCacheRepository

  @Autowired
  private lateinit var timelineEventsRepository: TimelineEventsRepository

  @Test
  fun `prefetch authorizes the caller and records them on the cache population event`() {
    val crn = "X654323"
    val username = "PREFETCH_USER"
    val accessPath = "/user/$username/access/$crn"
    val cprPath = "/person/probation/$crn"
    cacheRepository.deleteById(crn)
    stubProbationSearch(crn)
    hmppsAuth.stubFor(get(urlEqualTo(accessPath)).willReturn(okJson("""{"crn":"$crn","userExcluded":false,"userRestricted":false}""")))
    hmppsAuth.stubFor(get(urlEqualTo(cprPath)).willReturn(okJson("""{"identifiers":{"crns":["$crn"],"prisonNumbers":["A1234BC"]}}""")))
    stubQueryExecution("987", 1, "SUCCEEDED", "athenaResponses/people.search.success.json")

    val startedAt = Instant.now()
    webTestClient.get()
      .uri("/people/exists/$crn")
      .headers(setAuthorisation(username = username))
      .exchange()
      .expectStatus().isOk

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      assertThat(cacheRepository.findById(crn))
        .hasValueSatisfying { entry -> assertThat(entry.personId).isEqualTo("123456") }
      assertThat(timelineEventsRepository.findAll())
        .anySatisfy { event ->
          assertThat(event.crn).isEqualTo(crn)
          assertThat(event.eventType).isEqualTo(EventType.POPULATE_SEARCH_PERSON_CACHE)
          assertThat(event.occurredAt).isAfterOrEqualTo(startedAt)
          assertThat(event.userName).isEqualTo(username)
          assertThat(event.durationMs).isNotNull().isNotNegative()
        }
    }

    hmppsAuth.verify(1, getRequestedFor(urlEqualTo(accessPath)))
    hmppsAuth.verify(1, getRequestedFor(urlEqualTo(cprPath)))
    verifyAthenaStartQueryExecutionWithQuery("WITH matching_records AS", listOf(crn, "A1234BC"))
  }
}
