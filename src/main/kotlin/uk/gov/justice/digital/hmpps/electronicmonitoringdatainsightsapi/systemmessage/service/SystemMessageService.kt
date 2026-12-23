package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.service

import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.api.SystemMessageRequest
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.api.SystemMessageResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.entity.SystemMessageEntity
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.repository.SystemMessageRepository
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

@Service
class SystemMessageService(
  private val repository: SystemMessageRepository,
  private val clock: Clock = Clock.systemUTC(),
) {
  @Transactional(readOnly = true)
  fun getActiveMessage(): SystemMessageResponse? {
    val now = Instant.now(clock)
    return repository.findFirstByValidFromLessThanEqualAndValidToGreaterThanEqualOrderByValidFromDesc(now, now)
      ?.let(SystemMessageResponse::from)
  }

  @Transactional
  fun clearMessages() {
    val now = Instant.now(clock)
    val yesterday = now.minus(1, ChronoUnit.DAYS)
    repository.findByValidToGreaterThan(yesterday).forEach {
      it.validTo = yesterday
      it.updatedAt = now
    }
  }

  @Transactional
  fun saveMessage(request: SystemMessageRequest): SystemMessageResponse {
    val text = request.message.trim()
    require(text.isNotEmpty()) { "Message must not be empty" }
    require(request.validTo.isAfter(request.validFrom)) { "validTo must be after validFrom" }

    val now = Instant.now(clock)
    val existing = request.id?.let {
      repository.findById(it).orElseThrow {
        ResponseStatusException(HttpStatus.NOT_FOUND, "System message not found: $it")
      }
    }
    val entity = existing
      ?.apply {
        message = text
        validFrom = request.validFrom
        validTo = request.validTo
        updatedAt = now
      }
      ?: SystemMessageEntity(
        message = text,
        validFrom = request.validFrom,
        validTo = request.validTo,
        createdAt = now,
        updatedAt = now,
      )
    return SystemMessageResponse.from(repository.save(entity))
  }
}
