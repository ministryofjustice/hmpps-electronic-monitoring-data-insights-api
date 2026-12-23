package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.entity

import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "system_message")
class SystemMessageEntity(
  @Id
  val id: UUID = UUID.randomUUID(),
  var message: String,
  var validFrom: Instant,
  var validTo: Instant,
  val createdAt: Instant,
  var updatedAt: Instant,
)
