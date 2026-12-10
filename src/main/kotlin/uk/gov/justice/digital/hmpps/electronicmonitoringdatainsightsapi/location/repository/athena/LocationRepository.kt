package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.repository.athena

import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.Location
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.PagedLocations
import java.time.Instant

interface LocationRepository {
  fun findByPersonIdAndGpsDateBetweenOrderByGpsDateAsc(personId: String, from: Instant, to: Instant): PagedLocations
  fun findByPersonIdAndPositionId(personId: String, positionId: String): List<Location>
  fun findLatestGpsDate(personId: String): Instant?
  fun findRecordsSince(lastWatermark: String): List<Location>
}
