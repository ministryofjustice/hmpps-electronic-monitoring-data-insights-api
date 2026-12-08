package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.api

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.constraints.NotNull
import mu.KotlinLogging
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.HAS_VIEW_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.service.CurrentUserService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.Location
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.repository.LatestGpsPingRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.service.GpsDataRecencyService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.service.LocationService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.EventType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.service.TimelineEventsService
import java.time.Instant
import kotlin.time.ExperimentalTime

private val log = KotlinLogging.logger {}

@RestController
@RequestMapping("/people/{personId}/locations")
@Tag(name = "Locations", description = "Endpoint to retrieve GPS coordinates for a person by personId")
class LocationController(
  private val locationService: LocationService,
  private val timelineEventsService: TimelineEventsService,
  private val currentUserService: CurrentUserService,
  private val devLocationProvider: ObjectProvider<DevLocationProvider>,
  private val latestGpsPingRepository: LatestGpsPingRepository,
  private val gpsDataRecencyService: GpsDataRecencyService,
  @Value("\${dev.stub.enabled:false}")
  private val devStubEnabled: Boolean,
) {

  companion object {
    private const val DEV_PERSON_ID = "777777"
  }

  @OptIn(ExperimentalTime::class)
  @Operation(
    summary = "Get location history",
    description = "Returns all GPS coordinates for a personId within the specified timespan and the latest order period, ordered by GPS date. Also returns the latest GPS timestamp across all dates, or null if unavailable.",
  )
  @GetMapping
  @PreAuthorize(HAS_VIEW_ROLE)
  @Validated
  fun getLocations(
    @PathVariable personId: String,
    @RequestParam @NotNull from: Instant,
    @RequestParam @NotNull to: Instant,
    @RequestParam @NotNull crn: String,
  ): ResponseEntity<LocationResponse> {
    val provider = devLocationProvider.ifAvailable

    if (
      devStubEnabled &&
      personId == DEV_PERSON_ID &&
      provider != null
    ) {
      log.info("Using hardcoded dev locations")

      val locations = provider.getLocations().locations
      val filteredLocations = locations.filter { location ->
        location.gpsDate?.let { gps ->
          !gps.isBefore(from) && !gps.isAfter(to)
        } ?: false
      }

      val latest = locations.mapNotNull { it.gpsDate }.maxOrNull()
      return ResponseEntity.ok(
        LocationResponse(
          locations = filteredLocations,
          latestPositionGpsDate = latest,
          dataRecency = gpsDataRecencyService.evaluate(latest),
        ),
      )
    }

    log.debug("Getting locations for personId: {}, crn {}, from: {}, to: {}", personId, crn, from, to)
    val startedAt = System.nanoTime()

    val pagedLocations = locationService.getLocationsForPerson(personId, from, to)

    val gpsDate = pagedLocations.latestPositionGpsDate
    if (crn.isNotBlank() && gpsDate != null) {
      latestGpsPingRepository.upsert(crn.trim(), personId, gpsDate)
    }

    timelineEventsService.record(
      startedAt = startedAt,
      userName = currentUserService.username(),
      crn = crn,
      eventType = EventType.VIEW_PERSON_LOCATIONS,
      pagedLocations.locations.size,
      detail = mapOf(
        "from" to from.toString(),
        "to" to to.toString(),
        "personId" to personId,
      ),
    )
    log.debug("Found {} locations for personId: {}, crn {}", pagedLocations.locations.size, personId, crn)
    return ResponseEntity.ok(
      LocationResponse(
        locations = pagedLocations.locations,
        latestPositionGpsDate = gpsDate,
        dataRecency = gpsDataRecencyService.evaluate(gpsDate),
      ),
    )
  }

  @Operation(
    summary = "Get the latest GPS timestamp",
    description = "Returns the latest cached GPS timestamp and GPS data recency status for the supplied CRN, with an empty locations list. Returns 404 when no timestamp is cached.",
  )
  @GetMapping("/latest")
  @PreAuthorize(HAS_VIEW_ROLE)
  fun getLatestLocation(
    @PathVariable personId: Long,
    @RequestParam crn: String,
  ): ResponseEntity<LocationResponse> {
    require(crn.isNotBlank()) { "A CRN is required" }
    val gpsDate = latestGpsPingRepository.findGpsDate(crn.trim()) ?: return ResponseEntity.notFound().build()
    return ResponseEntity.ok(
      LocationResponse(
        locations = emptyList(),
        latestPositionGpsDate = gpsDate,
        dataRecency = gpsDataRecencyService.evaluate(gpsDate),
      ),
    )
  }

  @Operation(
    summary = "Get paginated location history",
    description = "Returns a paginated list of position data for a personId within a specific timespan.",
  )
  @GetMapping("/paginated")
  @PreAuthorize(HAS_VIEW_ROLE)
  @Validated
  fun getPaginatedLocations(
    @PathVariable personId: String,
    @RequestParam @NotNull from: Instant,
    @RequestParam @NotNull to: Instant,
    @RequestParam @NotNull crn: String,
    @RequestParam(defaultValue = "0") page: Int,
    @RequestParam(defaultValue = "10") pageSize: Int,
  ): ResponseEntity<PaginatedLocationResponse> {
    // TODO this is sample data, remove when real data is available
    val locations = SamplePaginatedLocations.getLocations(from)
    val offset = page * pageSize
    return ResponseEntity.ok(
      PaginatedLocationResponse(
        locations = locations.drop(offset).take(pageSize),
        page = page,
        size = pageSize,
        totalElements = locations.size,
        totalPages = (locations.size + pageSize - 1) / pageSize,
      ),
    )
  }

  @Operation(
    summary = "Get single location",
    description = "Returns a specific position for a personId and a positionId.",
  )
  @PreAuthorize(HAS_VIEW_ROLE)
  @GetMapping("/{positionId}") // Specific GetMapping is better
  fun getLocation(@PathVariable personId: String, @PathVariable positionId: String): ResponseEntity<List<Location>> {
    val location = locationService.getLocationForPerson(personId, positionId)
    return if (location.isNotEmpty()) {
      ResponseEntity.ok(location)
    } else {
      ResponseEntity.notFound().build()
    }
  }
}
