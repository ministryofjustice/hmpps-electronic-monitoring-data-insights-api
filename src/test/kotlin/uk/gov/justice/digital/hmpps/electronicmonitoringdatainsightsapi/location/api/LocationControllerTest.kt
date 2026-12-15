package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.api

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.ObjectProvider
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.service.CurrentUserService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.entity.LatestGpsPingEntity
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.Location
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.PagedLocations
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.repository.LatestGpsPingRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.service.GpsDataRecencyService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.service.LocationService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.EventType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.service.TimelineEventsService
import java.time.Instant
import java.util.Optional

@ExtendWith(MockitoExtension::class)
class LocationControllerTest {

  @Mock
  private lateinit var locationService: LocationService

  @Mock
  lateinit var devLocationProvider: ObjectProvider<DevLocationProvider>

  @Mock
  private lateinit var latestGpsPingRepository: LatestGpsPingRepository

  @Mock
  private lateinit var timelineEventsService: TimelineEventsService

  @Mock
  private lateinit var currentUserService: CurrentUserService

  @Mock
  private lateinit var gpsDataRecencyService: GpsDataRecencyService

  private lateinit var locationController: LocationController

  @BeforeEach
  fun setUp() {
    locationController = LocationController(
      locationService = locationService,
      timelineEventsService = timelineEventsService,
      latestGpsPingRepository = latestGpsPingRepository,
      currentUserService = currentUserService,
      devLocationProvider = devLocationProvider,
      devStubEnabled = false,
      gpsDataRecencyService = gpsDataRecencyService,
    )
  }

  @Test
  fun `getLatestLocation reads the GPS timestamp by CRN`() {
    val crn = "X123456"
    val gpsDate = Instant.parse("2026-10-01T10:00:00Z")
    whenever(latestGpsPingRepository.findById(crn)).thenReturn(Optional.of(LatestGpsPingEntity(crn, "123456", gpsDate, Instant.now())))

    val response = locationController.getLatestLocation(123456L, crn)

    assertThat(response.statusCode.value()).isEqualTo(200)
    assertThat(response.body).isEqualTo(LocationResponse(emptyList(), gpsDate))
    verifyNoInteractions(locationService)
  }

  @Test
  fun `getLatestLocation keeps a recent ping even when the cache entry is old`() {
    val crn = "X123456"
    val now = Instant.now()
    val cached = LatestGpsPingEntity(crn, "123456", now.minusSeconds(60), now.minusSeconds(960))
    whenever(latestGpsPingRepository.findById(crn)).thenReturn(Optional.of(cached))

    assertThat(locationController.getLatestLocation(123456L, crn).body?.latestPositionGpsDate).isEqualTo(cached.gpsDate)
    verifyNoInteractions(locationService)
  }

  @Test
  fun `getLatestLocation refreshes a stale cache entry using the cached person ID`() {
    val crn = "X123456"
    val now = Instant.now()
    val cached = LatestGpsPingEntity(crn, "654321", now.minusSeconds(7200), now.minusSeconds(960))
    val latestPing = now.minusSeconds(60)
    whenever(latestGpsPingRepository.findById(crn)).thenReturn(Optional.of(cached))
    whenever(locationService.getLatestGpsDate("654321")).thenReturn(latestPing)
    whenever(latestGpsPingRepository.refresh(crn, "654321", cached.cachedAt, latestPing)).thenReturn(1)

    assertThat(locationController.getLatestLocation(123456L, crn).body?.latestPositionGpsDate).isEqualTo(latestPing)
    verify(latestGpsPingRepository).refresh(crn, "654321", cached.cachedAt, latestPing)
  }

  @Test
  fun `getLocationsForPerson should return 200 and all locations`() {
    // Arrange
    val personId = "123456"
    val from = Instant.parse("2026-10-01T10:00:00Z")
    val to = Instant.parse("2026-10-01T11:00:00Z")
    val crn = "X12345"

    val mockLocations = listOf(
      Location(positionId = 101, deviceId = 98765, latitude = 51.5074, longitude = -0.1278),
      Location(positionId = 101, deviceId = 98765, latitude = 51.5075, longitude = -0.1279),
    )

    val latestPositionGpsDate = to.plusSeconds(60)
    val pagedResult = PagedLocations(
      locations = mockLocations,
      nextToken = null,
      latestPositionGpsDate = latestPositionGpsDate,
    )

    whenever(
      locationService.getLocationsForPerson(personId, from, to),
    ).thenReturn(pagedResult)

    whenever(currentUserService.username()).thenReturn("TEST_USER")

    // Act
    val result = locationController.getLocations(
      personId = personId,
      from = from,
      to = to,
      crn = crn,
    )

    // Assert
    assertThat(result.statusCode.value()).isEqualTo(200)
    assertThat(result.body?.locations).hasSize(2)
    assertThat(result.body?.latestPositionGpsDate).isEqualTo(latestPositionGpsDate)
    assertThat(result.body?.locations?.get(0)?.positionId).isEqualTo(101)

    verify(locationService).getLocationsForPerson(personId, from, to)
    verify(latestGpsPingRepository).upsert(crn, personId, latestPositionGpsDate)

    verify(currentUserService).username()

    verify(timelineEventsService).record(
      startedAt = any<Long>(),
      userName = eq("TEST_USER"),
      crn = eq(crn),
      eventType = eq(EventType.VIEW_PERSON_LOCATIONS),
      results = eq(2),
      detail = eq(
        mapOf(
          "from" to from.toString(),
          "to" to to.toString(),
          "personId" to personId,
        ),
      ),
    )
  }

  @Test
  fun `getPaginatedLocations returns two pages of sample points with gaps`() {
    val from = Instant.parse("2026-11-10T14:30:15Z")
    fun getPage(page: Int, size: Int = 10) = locationController.getPaginatedLocations(
      personId = "123456",
      from = from,
      to = from.plusSeconds(86400),
      crn = "X12345",
      page = page,
      pageSize = size,
    ).also { assertThat(it.statusCode.value()).isEqualTo(200) }.body!!

    val first = getPage(0)
    val second = getPage(1)

    assertThat(first.locations.first().gpsDate).isEqualTo(from.plusSeconds(60))
    assertThat(first.page).isZero()
    assertThat(first.size).isEqualTo(10)
    assertThat(first.totalElements).isEqualTo(20)
    assertThat(first.totalPages).isEqualTo(2)
    assertThat(first.locations.map { it.point }).containsExactlyElementsOf(1..10)
    assertThat(second.locations.map { it.point }).containsExactlyElementsOf(11..20)
    assertThat(second.locations.first().gpsDate).isEqualTo(from.plusSeconds(56 * 60))
    assertThat(second.locations.single { it.point == 17 }.gapBeforeMinutes).isEqualTo(6L)
    assertThat(second.locations.single { it.point == 19 }.gapBeforeMinutes).isEqualTo(6L)
    assertThat(getPage(2).locations).isEmpty()
    assertThat(getPage(0, 20).locations).hasSize(20)
  }

  @Test
  fun `getLocationForPerson should return 200 and single location list`() {
    // Arrange
    val personId = "123456"
    val positionId = "29192273"

    val mockLocation = listOf(
      Location(positionId = 29192273, deviceId = 98765, latitude = 51.5074, longitude = -0.1278),
    )

    whenever(
      locationService.getLocationForPerson(personId, positionId),
    ).thenReturn(mockLocation)

    // Act
    val result = locationController.getLocation(personId, positionId)

    // Assert
    assertThat(result.statusCode.value()).isEqualTo(200)
    assertThat(result.body).hasSize(1)
    assertThat(result.body?.get(0)?.positionId).isEqualTo(29192273)

    verify(locationService).getLocationForPerson(personId, positionId)
  }
}
