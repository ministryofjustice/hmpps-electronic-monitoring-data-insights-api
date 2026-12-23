package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.repository

import org.springframework.data.jpa.repository.JpaRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.entity.SystemMessageEntity
import java.time.Instant
import java.util.UUID

interface SystemMessageRepository : JpaRepository<SystemMessageEntity, UUID> {
  fun findFirstByValidFromLessThanEqualAndValidToGreaterThanEqualOrderByValidFromDesc(
    validFrom: Instant,
    validTo: Instant,
  ): SystemMessageEntity?

  fun findByValidToGreaterThan(instant: Instant): List<SystemMessageEntity>
}
