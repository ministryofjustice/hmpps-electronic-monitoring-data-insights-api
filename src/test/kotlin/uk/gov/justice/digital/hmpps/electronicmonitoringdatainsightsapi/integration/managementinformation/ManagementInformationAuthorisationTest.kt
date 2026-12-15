package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.managementinformation

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.EDIT_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.VIEW_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.IntegrationTestBase

class ManagementInformationAuthorisationTest : IntegrationTestBase() {

  @Test
  fun `allows a token with the MI role`() {
    MI_ENDPOINTS.forEach { uri ->
      webTestClient.get().uri(uri)
        .headers(setMiAuthorisation())
        .exchange()
        .expectStatus().isOk
    }
  }

  @ParameterizedTest
  @ValueSource(strings = [VIEW_ROLE, EDIT_ROLE, "ROLE_UNRELATED"])
  fun `rejects tokens without the MI role`(role: String) {
    MI_ENDPOINTS.forEach { uri ->
      webTestClient.get().uri(uri)
        .headers(setAuthorisation(roles = listOf(role)))
        .exchange()
        .expectStatus().isForbidden
    }
  }

  @Test
  fun `rejects unauthenticated requests`() {
    MI_ENDPOINTS.forEach { uri ->
      webTestClient.get().uri(uri)
        .exchange()
        .expectStatus().isUnauthorized
    }
  }

  private companion object {
    val MI_ENDPOINTS = listOf(
      "/management-information/reference-data/pdu-list",
      "/management-information/reference-data/region-list",
      "/management-information/pdus",
      "/management-information/people-on-probation",
    )
  }
}
