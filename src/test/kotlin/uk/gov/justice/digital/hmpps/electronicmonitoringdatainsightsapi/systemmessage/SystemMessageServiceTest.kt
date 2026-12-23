package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.api.SystemMessageRequest
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.entity.SystemMessageEntity
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.repository.SystemMessageRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.service.SystemMessageService
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class SystemMessageServiceTest {
  private val now = Instant.parse("2026-12-03T00:00:00Z")
  private val repository: SystemMessageRepository = mock()
  private val service = SystemMessageService(repository, Clock.fixed(now, ZoneOffset.UTC))
  private val from = Instant.parse("2026-12-01T00:00:00Z")
  private val to = Instant.parse("2026-12-07T23:59:59Z")

  @Test
  fun `returns null when no active message`() {
    whenever(repository.findFirstByValidFromLessThanEqualAndValidToGreaterThanEqualOrderByValidFromDesc(now, now)).thenReturn(null)

    assertThat(service.getActiveMessage()).isNull()
  }

  @Test
  fun `returns active message`() {
    whenever(repository.findFirstByValidFromLessThanEqualAndValidToGreaterThanEqualOrderByValidFromDesc(now, now))
      .thenReturn(SystemMessageEntity(message = "Hello", validFrom = from, validTo = to, createdAt = from, updatedAt = from))

    assertThat(service.getActiveMessage()?.message).isEqualTo("Hello")
  }

  @Test
  fun `creates a trimmed message when none exists`() {
    whenever(repository.save(any<SystemMessageEntity>())).thenAnswer { it.arguments[0] }

    val result = service.saveMessage(SystemMessageRequest(null, " Outage ", from, to))

    assertThat(result.message).isEqualTo("Outage")
    assertThat(result.validTo).isEqualTo(to)
  }

  @Test
  fun `clear sets validTo to yesterday on unexpired messages`() {
    val entity = SystemMessageEntity(message = "m", validFrom = from, validTo = to, createdAt = from, updatedAt = from)
    val yesterday = Instant.parse("2026-12-02T00:00:00Z")
    whenever(repository.findByValidToGreaterThan(yesterday)).thenReturn(listOf(entity))

    service.clearMessages()

    assertThat(entity.validTo).isEqualTo(yesterday)
  }

  @Test
  fun `updates existing message when id supplied`() {
    val entity = SystemMessageEntity(message = "old", validFrom = from, validTo = to, createdAt = from, updatedAt = from)
    whenever(repository.findById(entity.id)).thenReturn(java.util.Optional.of(entity))
    whenever(repository.save(any<SystemMessageEntity>())).thenAnswer { it.arguments[0] }

    val result = service.saveMessage(SystemMessageRequest(entity.id, "new", from, to))

    assertThat(result.id).isEqualTo(entity.id)
    assertThat(entity.message).isEqualTo("new")
    assertThat(entity.updatedAt).isEqualTo(now)
  }

  @Test
  fun `throws not found when id unknown`() {
    val id = java.util.UUID.randomUUID()
    whenever(repository.findById(id)).thenReturn(java.util.Optional.empty())

    assertThatThrownBy { service.saveMessage(SystemMessageRequest(id, "x", from, to)) }
      .isInstanceOf(org.springframework.web.server.ResponseStatusException::class.java)
  }

  @Test
  fun `rejects blank message`() {
    assertThatThrownBy { service.saveMessage(SystemMessageRequest(null, "  ", from, to)) }
      .isInstanceOf(IllegalArgumentException::class.java)
    verify(repository, never()).save(any<SystemMessageEntity>())
  }

  @Test
  fun `rejects validTo not after validFrom`() {
    assertThatThrownBy { service.saveMessage(SystemMessageRequest(null, "x", to, from)) }
      .isInstanceOf(IllegalArgumentException::class.java)
    assertThatThrownBy { service.saveMessage(SystemMessageRequest(null, "x", from, from)) }
      .isInstanceOf(IllegalArgumentException::class.java)
  }
}
