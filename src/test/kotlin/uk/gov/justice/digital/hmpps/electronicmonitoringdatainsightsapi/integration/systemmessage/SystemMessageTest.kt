package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.systemmessage

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.EDIT_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.VIEW_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.IntegrationTestBase
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.repository.SystemMessageRepository
import java.time.Instant
import java.time.temporal.ChronoUnit

class SystemMessageTest : IntegrationTestBase() {
  @Autowired
  lateinit var repository: SystemMessageRepository

  @BeforeEach
  fun clear() = repository.deleteAll()

  private fun put(message: String, from: Instant, to: Instant, roles: List<String> = listOf(EDIT_ROLE), id: String? = null) = webTestClient.put().uri("/system-message")
    .headers(setAuthorisation(roles = roles))
    .contentType(MediaType.APPLICATION_JSON)
    .bodyValue(listOfNotNull("id" to id, "message" to message, "validFrom" to from.toString(), "validTo" to to.toString()).filter { it.second != null }.toMap())
    .exchange()

  @Test
  fun `GET returns 204 when no message exists`() {
    webTestClient.get().uri("/system-message").headers(setAuthorisation()).exchange().expectStatus().isNoContent
  }

  @Test
  fun `PUT without id creates new messages and PUT with id updates that message`() {
    val now = Instant.now()
    val from = now.minus(1, ChronoUnit.HOURS)
    val to = now.plus(1, ChronoUnit.HOURS)
    val first = put("First", from, to).expectStatus().isOk.expectBody(Map::class.java).returnResult().responseBody!!
    put("Other", from.minusSeconds(60), to).expectStatus().isOk
    assertThat(repository.count()).isEqualTo(2L)

    put("Edited", from, to, id = first["id"] as String).expectStatus().isOk
      .expectBody().jsonPath("$.id").isEqualTo(first["id"] as String).jsonPath("$.message").isEqualTo("Edited")

    assertThat(repository.count()).isEqualTo(2L)
    webTestClient.get().uri("/system-message").headers(setAuthorisation(roles = listOf(VIEW_ROLE))).exchange()
      .expectStatus().isOk
      .expectBody().jsonPath("$.message").isEqualTo("Edited")
  }

  @Test
  fun `PUT with unknown id returns 404`() {
    val now = Instant.now()
    put("x", now, now.plusSeconds(60), id = java.util.UUID.randomUUID().toString()).expectStatus().isNotFound
  }

  @Test
  fun `GET returns 204 when message has expired`() {
    val now = Instant.now()
    put("Old", now.minus(2, ChronoUnit.DAYS), now.minus(1, ChronoUnit.DAYS)).expectStatus().isOk
    webTestClient.get().uri("/system-message").headers(setAuthorisation()).exchange().expectStatus().isNoContent
  }

  @Test
  fun `DELETE expires all messages and GET returns id before that`() {
    val now = Instant.now()
    put("Live", now.minus(1, ChronoUnit.HOURS), now.plus(1, ChronoUnit.HOURS)).expectStatus().isOk
    webTestClient.get().uri("/system-message").headers(setAuthorisation()).exchange()
      .expectBody().jsonPath("$.id").isNotEmpty

    webTestClient.delete().uri("/system-message").headers(setAuthorisation()).exchange().expectStatus().isNoContent
    webTestClient.get().uri("/system-message").headers(setAuthorisation()).exchange().expectStatus().isNoContent
  }

  @Test
  fun `DELETE requires edit role`() {
    webTestClient.delete().uri("/system-message").headers(setAuthorisation(roles = listOf(VIEW_ROLE))).exchange().expectStatus().isForbidden
  }

  @Test
  fun `PUT rejects empty message and invalid dates`() {
    val now = Instant.now()
    put("", now, now.plusSeconds(60)).expectStatus().isBadRequest
    put("x", now, now.minusSeconds(60)).expectStatus().isBadRequest
  }

  @Test
  fun `PUT requires edit role`() {
    val now = Instant.now()
    put("x", now, now.plusSeconds(60), listOf(VIEW_ROLE)).expectStatus().isForbidden
  }
}
