package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model

import com.fasterxml.jackson.annotation.JsonPropertyOrder
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import kotlin.time.ExperimentalTime

@JsonPropertyOrder(
  "personId",
  "missingDeliusIdsInEM",
  "outsideOrderPeriod",
  "enforceableCondition",
  "positionData",
)
data class Person
@OptIn(ExperimentalTime::class)
constructor(
  val personId: String?,
  val consumerId: String? = null,
  val personName: String? = null,
  val nomisId: String? = null,
  val pncId: String? = null,
  val deliusId: String? = null,
  val horId: String? = null,
  val ceprId: String? = null,
  val prisonId: String? = null,
  val dob: LocalDate? = null,
  val postCode: String? = null,
  val city: String? = null,
  val street: String? = null,
  val orderId: String? = null,
  val positionData: PositionData? = null,
  val responsibleOrganisation: String? = null,
  val enforceableCondition: String? = null,
  val orderStartDate: Instant? = null,
  val orderEndDate: Instant? = null,
  var outsideOrderPeriod: Boolean = false,
  val groupedDate: Instant? = null,
  val isMonitored: Boolean = false,
) {
  val missingDeliusIdsInEM: Boolean
    get() = nomisId == null && pncId == null && deliusId == null
}

internal fun String?.normalisePostcode(): String? = this
  ?.trim()
  ?.lowercase(Locale.UK)
  ?.replace(Regex("\\s+"), "")
  ?.takeIf(String::isNotEmpty)
