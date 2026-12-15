package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.service

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.GpsDataRecency
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.GpsDataRecencyCode
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.model.ServiceStatusCode
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.servicestatus.service.ServiceStatusService
import java.time.Duration
import java.time.Instant

@Service
class GpsDataRecencyService(
  private val serviceStatusService: ServiceStatusService,
  @Value("\${location.gps-recency.threshold-minutes:60}")
  private val thresholdMinutes: Long,

) {
  fun evaluate(personLatest: Instant?, now: Instant = Instant.now()): GpsDataRecency {
    val delay = now.minus(Duration.ofMinutes(thresholdMinutes))

    val overallLatest = serviceStatusService.getStatus().statuses
      .firstOrNull { it.code == ServiceStatusCode.DATA_OUT_OF_SYNC }
      ?.latestPosition
    if (overallLatest != null && overallLatest.isBefore(delay)) {
      return GpsDataRecency(GpsDataRecencyCode.GLOBAL_DATA_DELAYED, overallLatest)
    }

    val dataRecencyCode = if (personLatest == null || personLatest.isBefore(delay)) {
      GpsDataRecencyCode.PERSON_DATA_DELAYED
    } else {
      GpsDataRecencyCode.PERSON_DATA_CURRENT
    }
    return GpsDataRecency(dataRecencyCode, personLatest)
  }
}
