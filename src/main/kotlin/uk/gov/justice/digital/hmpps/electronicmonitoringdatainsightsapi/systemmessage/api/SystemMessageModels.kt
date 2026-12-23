package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.api

import io.swagger.v3.oas.annotations.media.Schema
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.entity.SystemMessageEntity
import java.time.Instant
import java.util.UUID

@Schema(description = "Request to create or update the system message")
data class SystemMessageRequest(
  @field:Schema(description = "Id of an existing message to update. Omit to create a new message.", nullable = true)
  val id: UUID? = null,
  @field:Schema(example = "The GPS data feed is currently unavailable. Location data may be delayed.")
  val message: String,
  @field:Schema(example = "2026-12-01T00:00:00Z")
  val validFrom: Instant,
  @field:Schema(example = "2026-12-07T23:59:59Z")
  val validTo: Instant,
)

@Schema(description = "A system-wide message")
data class SystemMessageResponse(
  val id: UUID,
  val message: String,
  val validFrom: Instant,
  val validTo: Instant,
) {
  companion object {
    fun from(entity: SystemMessageEntity) = SystemMessageResponse(entity.id, entity.message, entity.validFrom, entity.validTo)
  }
}
