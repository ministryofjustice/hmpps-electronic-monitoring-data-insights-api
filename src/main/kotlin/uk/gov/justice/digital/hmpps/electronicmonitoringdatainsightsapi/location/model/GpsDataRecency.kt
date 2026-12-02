package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model

import java.time.Instant

enum class GpsDataRecencyCode {
  PERSON_DATA_CURRENT,
  PERSON_DATA_DELAYED,
  GLOBAL_DATA_DELAYED,
}

data class GpsDataRecency(
  val messageCode: GpsDataRecencyCode,
  val timestamp: Instant?,
)
