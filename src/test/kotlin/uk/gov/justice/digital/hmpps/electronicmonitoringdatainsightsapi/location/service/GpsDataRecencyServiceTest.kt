package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.service

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.whenever
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.GpsDataRecency
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.GpsDataRecencyCode
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatus
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatusCode
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatusResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.service.ServiceStatusService
import java.time.Duration
import java.time.Instant

@ExtendWith(MockitoExtension::class)
class GpsDataRecencyServiceTest {

  @Mock
  private lateinit var serviceStatusService: ServiceStatusService

  private lateinit var service: GpsDataRecencyService

  @BeforeEach
  fun setUp() {
    service = GpsDataRecencyService(
      serviceStatusService,
      THRESHOLD_MINUTES,
    )

    givenServiceStatus()
  }

  @ParameterizedTest(name = "{0} minutes ago -> {1}")
  @CsvSource(
    "10, PERSON_DATA_CURRENT",
    "60, PERSON_DATA_CURRENT",
    "61, PERSON_DATA_DELAYED",
  )
  fun `evaluates person data recency based on threshold`(
    minutesAgo: Long,
    expectedCode: GpsDataRecencyCode,
  ) {
    val latestPing = minutesAgo(minutesAgo)

    assertThat(service.evaluate(latestPing, NOW))
      .isEqualTo(GpsDataRecency(expectedCode, latestPing))
  }

  @Test
  fun `returns GLOBAL_DATA_DELAYED when overall feed exceeds threshold`() {
    val overallLatest = minutesAgo(90)

    givenOverallLatestPing(overallLatest)

    assertThat(service.evaluate(minutesAgo(120), NOW))
      .isEqualTo(globalDelayed(overallLatest))
  }

  @Test
  fun `global delay takes precedence over current person data`() {
    val overallLatest = minutesAgo(90)

    givenOverallLatestPing(overallLatest)

    assertThat(service.evaluate(minutesAgo(5), NOW))
      .isEqualTo(globalDelayed(overallLatest))
  }

  @Test
  fun `returns GLOBAL_DATA_DELAYED when person has no pings`() {
    val overallLatest = minutesAgo(90)

    givenOverallLatestPing(overallLatest)

    assertThat(service.evaluate(null, NOW))
      .isEqualTo(globalDelayed(overallLatest))
  }

  @ParameterizedTest(name = "{0} seconds past threshold -> {1}")
  @CsvSource(
    "0, PERSON_DATA_CURRENT",
    "1, GLOBAL_DATA_DELAYED",
  )
  fun `evaluates global data delay threshold`(
    secondsPastThreshold: Long,
    expectedCode: GpsDataRecencyCode,
  ) {
    val overallLatest =
      minutesAgo(THRESHOLD_MINUTES).minusSeconds(secondsPastThreshold)

    givenOverallLatestPing(overallLatest)

    val result = service.evaluate(minutesAgo(5), NOW)

    assertThat(result.messageCode).isEqualTo(expectedCode)

    if (expectedCode == GpsDataRecencyCode.GLOBAL_DATA_DELAYED) {
      assertThat(result).isEqualTo(globalDelayed(overallLatest))
    } else {
      assertThat(result).isEqualTo(personCurrent(minutesAgo(5)))
    }
  }

  @Test
  fun `ignores DATA_OUT_OF_SYNC status with no latest position`() {
    givenServiceStatus(
      ServiceStatus(
        code = ServiceStatusCode.DATA_OUT_OF_SYNC,
        description = ServiceStatusCode.DATA_OUT_OF_SYNC.description,
        latestPosition = null,
      ),
    )

    val latestPing = minutesAgo(5)

    assertThat(service.evaluate(latestPing, NOW))
      .isEqualTo(personCurrent(latestPing))
  }

  private fun givenOverallLatestPing(timestamp: Instant) {
    givenServiceStatus(
      ServiceStatus(
        code = ServiceStatusCode.DATA_OUT_OF_SYNC,
        description = ServiceStatusCode.DATA_OUT_OF_SYNC.description,
        latestPosition = timestamp,
      ),
    )
  }

  private fun givenServiceStatus(vararg statuses: ServiceStatus) {
    whenever(serviceStatusService.getStatus())
      .thenReturn(
        ServiceStatusResponse(
          statuses = statuses.toList(),
        ),
      )
  }

  private fun personCurrent(timestamp: Instant) = GpsDataRecency(
    GpsDataRecencyCode.PERSON_DATA_CURRENT,
    timestamp,
  )

  private fun globalDelayed(timestamp: Instant) = GpsDataRecency(
    GpsDataRecencyCode.GLOBAL_DATA_DELAYED,
    timestamp,
  )

  private fun minutesAgo(minutes: Long): Instant = NOW.minus(Duration.ofMinutes(minutes))

  companion object {
    private const val THRESHOLD_MINUTES = 60L
    private val NOW = Instant.parse("2026-11-30T12:00:00Z")
  }
}
