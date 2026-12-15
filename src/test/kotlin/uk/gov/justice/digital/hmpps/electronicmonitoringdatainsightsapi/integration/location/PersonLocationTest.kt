package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.location

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.cache.CacheManager
import org.springframework.cache.interceptor.SimpleKey
import org.springframework.test.web.reactive.server.expectBody
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.api.LocationResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.GpsDataRecency
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.GpsDataRecencyCode
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.repository.LatestGpsPingRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatus
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatusCode
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatusResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.service.ServiceStatusCacheConfig
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

class PersonLocationTest : IntegrationTestBase() {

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
  fun `Get person locations returns mapped history and the latest ping outside the window`() {
    givenServiceStatus()
    stubProbationSearch("X123456")
    stubQueryExecution(
      "123",
      1,
      "SUCCEEDED",
      "athenaResponses/device-activation.positions.success.json",
    )

    val response = webTestClient.get()
      .uri("/people/123456/locations?from=2025-09-08T00:00:00Z&to=2025-09-08T23:59:59Z&crn=X123456")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody<LocationResponse>()
      .returnResult()
      .responseBody!!

    assertThat(response.locations).hasSize(4)
    assertThat(response.latestPositionGpsDate).isEqualTo(Instant.parse("2025-09-09T17:30:09Z"))
    assertThat(response.dataRecency).isEqualTo(
      GpsDataRecency(GpsDataRecencyCode.PERSON_DATA_DELAYED, response.latestPositionGpsDate),
    )

    assertThat(response.locations[0].positionId).isEqualTo(1)
    assertThat(response.locations[0].deviceId).isEqualTo(1001)
    assertThat(response.locations[0].gpsDate).isEqualTo(Instant.parse("2025-09-08T17:30:07Z"))

    verifyAthenaStartQueryExecutionCount(1)
    webTestClient.get()
      .uri("/people/987654/locations/latest?crn=X123456")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody<LocationResponse>()
      .isEqualTo(
        LocationResponse(
          locations = emptyList(),
          latestPositionGpsDate = response.latestPositionGpsDate,
          dataRecency = GpsDataRecency(
            GpsDataRecencyCode.PERSON_DATA_DELAYED,
            response.latestPositionGpsDate,
          ),
        ),
      )

    verifyAthenaStartQueryExecutionCount(1)
  }

  @Test
  fun `Latest location requires a CRN and returns 404 for a cache miss`() {
    webTestClient.get()
      .uri("/people/123456/locations/latest")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isBadRequest

    webTestClient.get()
      .uri("/people/123456/locations/latest?crn=X654321")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isNotFound

    verifyAthenaStartQueryExecutionCount(0)
  }

  @Test
  fun `GPS cache replaces the timestamp even for an older ping from the same person`() {
    val crn = "X888888"
    val firstPing = Instant.parse("2026-10-01T12:00:00Z")
    val newerPing = firstPing.plusSeconds(60)

    latestGpsPingRepository.upsert(crn, "123456", firstPing)
    assertThat(latestGpsPingRepository.findGpsDate(crn)).isEqualTo(firstPing)

    latestGpsPingRepository.upsert(crn, "123456", newerPing)
    assertThat(latestGpsPingRepository.findGpsDate(crn)).isEqualTo(newerPing)

    latestGpsPingRepository.upsert(crn, "123456", firstPing)
    assertThat(latestGpsPingRepository.findGpsDate(crn)).isEqualTo(firstPing)
  }

  @Test
  fun `GPS cache replaces a previous person with an older ping when the match changes`() {
    givenServiceStatus()
    val crn = "X888889"
    val correctedPersonId = "654321"
    val correctedPing = Instant.parse("2026-10-01T12:00:00Z")

    latestGpsPingRepository.upsert(crn, "123456", correctedPing.plusSeconds(60))
    latestGpsPingRepository.upsert(crn, correctedPersonId, correctedPing)

    val cachedPing = latestGpsPingRepository.findById(crn).orElseThrow()
    assertThat(cachedPing.personId).isEqualTo(correctedPersonId)
    assertThat(cachedPing.gpsDate).isEqualTo(correctedPing)

    webTestClient.get()
      .uri("/people/$correctedPersonId/locations/latest?crn=$crn")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody<LocationResponse>()
      .isEqualTo(
        LocationResponse(
          locations = emptyList(),
          latestPositionGpsDate = correctedPing,
          dataRecency = GpsDataRecency(GpsDataRecencyCode.PERSON_DATA_DELAYED, correctedPing),
        ),
      )
    verifyAthenaStartQueryExecutionCount(0)
  }

  @Test
  fun `Get person locations returns empty array when no locations found`() {
    givenServiceStatus()
    stubProbationSearch("X123456")
    stubQueryExecution(
      "123",
      1,
      "SUCCEEDED",
      "athenaResponses/device-activation.positions.empty.json",
    )

    webTestClient.get()
      .uri("/people/123456/locations?from=2024-01-01T00:00:00Z&to=2024-01-31T23:59:59Z&crn=X123456")
      .headers(setAuthorisation())
      .exchange()
      .expectStatus().isOk
      .expectBody()
      .jsonPath("$.locations").isArray
      .jsonPath("$.locations.length()").isEqualTo(0)
      .jsonPath("$.latestPositionGpsDate").hasJsonPath()
      .jsonPath("$.latestPositionGpsDate").isEmpty
      .jsonPath("$.nextToken").doesNotExist()
      // No pings at all: treated as delayed with no timestamp (placeholder until the ticket confirms)
      .jsonPath("$.dataRecency.messageCode").isEqualTo("PERSON_DATA_DELAYED")
      .jsonPath("$.dataRecency.timestamp").isEmpty
  }

  // GPS data recency scenarios. These use /latest with a ping seeded in Postgres, because the
  // Athena fixtures have fixed 2025 dates and so can never be within 60 minutes of now.

  @Test
  fun `Scenario 1 - returns PERSON_DATA_CURRENT when the overall feed and the person's latest ping are within 60 minutes`() {
    givenServiceStatus()
    val personLatest = minutesAgo(5)
    givenLatestPing("X900001", personLatest)

    val response = getLatestLocation("X900001")

    assertThat(response.dataRecency).isEqualTo(GpsDataRecency(GpsDataRecencyCode.PERSON_DATA_CURRENT, personLatest))
    verifyAthenaStartQueryExecutionCount(0)
  }

  @Test
  fun `Scenario 2 - returns PERSON_DATA_DELAYED when the overall feed is within 60 minutes but the person's latest ping is older`() {
    givenServiceStatus()
    val personLatest = minutesAgo(90)
    givenLatestPing("X900002", personLatest)

    val response = getLatestLocation("X900002")

    assertThat(response.dataRecency).isEqualTo(GpsDataRecency(GpsDataRecencyCode.PERSON_DATA_DELAYED, personLatest))
  }

  @Test
  fun `Scenario 3 - returns GLOBAL_DATA_DELAYED with the overall latest ping when the overall feed is more than 60 minutes behind`() {
    val overallLatest = minutesAgo(90)
    givenServiceStatus(dataOutOfSync(overallLatest))
    givenLatestPing("X900003", minutesAgo(120))

    val response = getLatestLocation("X900003")

    assertThat(response.dataRecency).isEqualTo(GpsDataRecency(GpsDataRecencyCode.GLOBAL_DATA_DELAYED, overallLatest))
  }

  @Test
  fun `Scenario 4 - overall delay takes precedence when the person's latest ping is within 60 minutes`() {
    val overallLatest = minutesAgo(90)
    givenServiceStatus(dataOutOfSync(overallLatest))
    givenLatestPing("X900004", minutesAgo(5))

    val response = getLatestLocation("X900004")

    assertThat(response.dataRecency).isEqualTo(GpsDataRecency(GpsDataRecencyCode.GLOBAL_DATA_DELAYED, overallLatest))
  }

  @Test
  fun `Returns the person's status when the service status banner is on but the overall feed is within 60 minutes`() {
    // DATA_OUT_OF_SYNC is raised at 15 minutes; recency only treats the feed as delayed after 60
    givenServiceStatus(dataOutOfSync(minutesAgo(30)))
    val personLatest = minutesAgo(5)
    givenLatestPing("X900005", personLatest)

    val response = getLatestLocation("X900005")

    assertThat(response.dataRecency).isEqualTo(GpsDataRecency(GpsDataRecencyCode.PERSON_DATA_CURRENT, personLatest))
  }

  @Test
  fun `Queries service status on a cache miss and serves later requests from the cache`() {
    stubQueryExecution("456", 1, "SUCCEEDED", "athenaResponses/service-status.not-delayed.json")
    val personLatest = minutesAgo(5)
    givenLatestPing("X900006", personLatest)

    val first = getLatestLocation("X900006")
    val second = getLatestLocation("X900006")

    assertThat(first.dataRecency).isEqualTo(GpsDataRecency(GpsDataRecencyCode.PERSON_DATA_CURRENT, personLatest))
    assertThat(second.dataRecency).isEqualTo(first.dataRecency)
    verifyAthenaStartQueryExecutionWithQuery("HAVING max(position_gps_date)", emptyList())
    verifyAthenaStartQueryExecutionCount(1)
  }

  @Test
  fun `Returns GLOBAL_DATA_DELAYED from the Athena status query on a cache miss`() {
    stubQueryExecution("456", 1, "SUCCEEDED", "athenaResponses/service-status.delayed.json")
    givenLatestPing("X900007", minutesAgo(5))

    val response = getLatestLocation("X900007")

    assertThat(response.dataRecency).isEqualTo(
      GpsDataRecency(GpsDataRecencyCode.GLOBAL_DATA_DELAYED, Instant.parse("2025-09-09T18:00:00Z")),
    )
    verifyAthenaStartQueryExecutionCount(1)
  }

  private fun givenServiceStatus(vararg statuses: ServiceStatus) {
    serviceStatusCache.put(SimpleKey.EMPTY, ServiceStatusResponse(statuses = statuses.toList()))
  }

  private fun dataOutOfSync(overallLatest: Instant) = ServiceStatus(
    code = ServiceStatusCode.DATA_OUT_OF_SYNC,
    description = ServiceStatusCode.DATA_OUT_OF_SYNC.description,
    latestPosition = overallLatest,
  )

  private fun givenLatestPing(crn: String, gpsDate: Instant) {
    latestGpsPingRepository.upsert(crn, "123456", gpsDate)
  }

  private fun minutesAgo(minutes: Long): Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS).minus(Duration.ofMinutes(minutes))

  private fun getLatestLocation(crn: String): LocationResponse = webTestClient.get()
    .uri("/people/123456/locations/latest?crn=$crn")
    .headers(setAuthorisation())
    .exchange()
    .expectStatus().isOk
    .expectBody<LocationResponse>()
    .returnResult()
    .responseBody!!
}
