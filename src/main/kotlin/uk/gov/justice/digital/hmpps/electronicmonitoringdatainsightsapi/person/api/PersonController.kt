package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.api

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.Valid
import mu.KotlinLogging
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.accesscontrol.AccessControlApiClient
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.accesscontrol.AccessResponse
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.cpr.CprApiClient
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.probationsearch.ProbationSearchApiClient
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.HAS_EDIT_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.HAS_VIEW_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonMatchException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonNoPositionsException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonNotFoundException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonOutsideOrderPeriodException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonWrongEnforceableConditionException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.PersonWrongRegionException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.service.CurrentUserService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.config.ServiceProperties
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.repository.LatestGpsPingRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PeopleQueryCriteria
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.Person
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.normalisePostcode
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.service.PersonSearchCache
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.service.PersonService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.EventType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.service.TimelineEventsService
import java.net.URI
import kotlin.time.ExperimentalTime

private val log = KotlinLogging.logger {}

@RestController
@RequestMapping("/people", produces = ["application/json"])
@Tag(name = "People", description = "Endpoints for person details")
class PersonController(
  private val personService: PersonService,
  private val probationSearchApiClient: ProbationSearchApiClient,
  private val serviceProperties: ServiceProperties,
  private val currentUserService: CurrentUserService,
  private val devPersonProvider: ObjectProvider<DevPersonProvider>,
  private val cprApiClient: CprApiClient,
  private val accessControlApiClient: AccessControlApiClient,
  private val timelineEventsService: TimelineEventsService,
  private val latestGpsPingRepository: LatestGpsPingRepository,
  private val personSearchCache: PersonSearchCache,
  @Value("\${dev.stub.enabled:false}")
  private val devStubEnabled: Boolean,
  @Value("\${cpr.enabled:false}")
  private val cprEnabled: Boolean,
  @Value("\${access-control.enabled:false}")
  private val accessControlEnabled: Boolean = false,
  @Value("\${service.offline:false}")
  private val serviceOffline: Boolean = false,
  @param:Value("\${person-match-alert.score-reject-threshold:30}")
  private val scoreRejectThreshold: Double,
) {

  companion object {
    private val DEV_CRNS = setOf("X777777", "X969367", "X991426", "X990645", "Y004041")
    private val CRN_PATTERN = Regex("^[A-Z]\\d{6}$")
  }

  @PreAuthorize(HAS_VIEW_ROLE)
  @Operation(tags = ["People"], summary = "Search for people")
  @RequestMapping(method = [RequestMethod.GET], produces = [MediaType.APPLICATION_JSON_VALUE])
  fun searchPeople(
    @Parameter(description = "The search criteria for the query", required = true)
    @Valid
    peopleQueryCriteria: PeopleQueryCriteria,
    @RequestParam(required = false) nextToken: String?,
  ): ResponseEntity<PersonResponse> {
    val provider = devPersonProvider.ifAvailable

    if (
      devStubEnabled &&
      peopleQueryCriteria.deliusId in DEV_CRNS &&
      provider != null
    ) {
      log.info("Using hardcoded dev person")

      val people = provider.getPeople()
      return ResponseEntity.ok(
        PersonResponse(
          persons = people.persons.distinctBy(Person::personId),
          nextToken = null,
        ),
      )
    }

    val username = currentUserService.username()
    val crn = peopleQueryCriteria.deliusId
      ?.trim()
      ?.takeIf(String::isNotEmpty)

    if (accessControlEnabled && username != "SYSTEM") {
      if (crn == null) {
        throw AccessDeniedException(
          "A CRN is required when access control is enabled",
        )
      }
      checkUserAccess(username, crn)
    }

    val startedAt = System.nanoTime()
    val enrichedPeopleQueryCriteria = enrichPeopleQueryCriteria(peopleQueryCriteria)
    val pagedPeople = try {
      personService.searchPeople(enrichedPeopleQueryCriteria)
    } catch (exception: RuntimeException) {
      when (exception) {
        is PersonNotFoundException,
        is PersonWrongEnforceableConditionException,
        is PersonWrongRegionException,
        is PersonNoPositionsException,
        is PersonOutsideOrderPeriodException,
        -> recordPersonSearch(startedAt, username, crn, emptyList())
        else -> throw exception
      }
      throw exception
    }

    // At this point all the candidate results are in the pagedPeople object. The list may still contain people
    // who have been matched in error. This could be because the MONID or one of the common ids have been used
    // on more than one person in the EM data.
    // reorder the results so that people with matching postcodes or DOB from CPR
    // are brought to the top of the list

    val cprPerson = enrichedPeopleQueryCriteria.person
    val orderedPeople = cprPerson?.let {
      val dob = it.dateOfBirth
      val postcodes = it.addresses.mapNotNull { address -> address.postcode.normalisePostcode() }.toSet()

      pagedPeople.persons.sortedByDescending { person ->
        (dob != null && dob == person.dob?.toString()) || person.postCode.normalisePostcode() in postcodes
      }
    } ?: pagedPeople.persons

    val people = orderedPeople.distinctBy(Person::personId)
    val firstPerson = people.firstOrNull()
    if (cprPerson != null && firstPerson != null) {
      val score = personService.personMatchScore(cprPerson, firstPerson)
      if (score.overallMatchScore <= scoreRejectThreshold) {
        log.info("Rejecting person match for CPR person ${score.personId} with score ${score.overallMatchScore}")
        recordPersonSearch(startedAt, username, crn, emptyList())
        throw PersonMatchException(score.crn)
      }
    }

    val gpsDate = firstPerson?.positionData?.latestPositionGpsDate
    if (crn != null && firstPerson != null && gpsDate != null) {
      latestGpsPingRepository.upsert(crn, firstPerson.personId, gpsDate)
    }
    recordPersonSearch(startedAt, username, crn, people)
    return ResponseEntity.ok(
      PersonResponse(
        persons = people,
        nextToken = pagedPeople.nextToken,
      ),
    )
  }

  private fun recordPersonSearch(startedAt: Long, username: String, crn: String?, people: List<Person>) {
    timelineEventsService.record(
      startedAt = startedAt,
      userName = username,
      crn = crn,
      eventType = EventType.SEARCH_PERSON_BY_ID,
      results = people.size,
      detail = buildMap {
        people.takeUnless { it.isEmpty() }
          ?.let { people -> put("personIds", people.map(Person::personId)) }
      },
    )
  }

  private fun checkUserAccess(username: String, crn: String) {
    log.info("Checking user {} has access to CRN {}", username, crn)

    val access = accessControlApiClient.getUserAccess(username, crn)

    if (access.userExcluded || access.userRestricted) {
      val message = access.denialMessage(username)
      log.info(message)
      val startedAt = System.nanoTime()
      timelineEventsService.record(
        startedAt = startedAt,
        userName = username,
        crn = crn,
        eventType = EventType.SEARCH_PERSON_BY_ID_LAO_RESTRICTION,
        results = null,
        detail = mapOf(Pair("message", message)),
      )

      throw AccessDeniedException(message)
    }

    log.info("User {} has access to CRN {}", username, crn)
  }

  private fun AccessResponse.denialMessage(username: String): String = when {
    userExcluded -> exclusionMessage
    userRestricted -> restrictionMessage
    else -> null
  } ?: "User $username does not have access to CRN $crn"

  @OptIn(ExperimentalTime::class)
  @PreAuthorize(HAS_VIEW_ROLE)
  @Operation(summary = "Get a person", description = "Returns a specific person for a personId.")
  @RequestMapping(method = [RequestMethod.GET], path = ["/{personId}"], produces = [MediaType.APPLICATION_JSON_VALUE])
  fun getPerson(@PathVariable personId: String): ResponseEntity<Person> {
    val person = personService.getPersonById(personId)

    return if (person != null) {
      ResponseEntity.ok(person)
    } else {
      ResponseEntity.notFound().build()
    }
  }

  @PreAuthorize(HAS_VIEW_ROLE)
  @Operation(
    tags = ["People"],
    summary = "Compare CPR and Athena person details",
    description = "Compares forename, surname, date of birth and postcode from CPR and Athena.",
  )
  @RequestMapping(
    method = [RequestMethod.GET],
    path = ["/em-compare"],
    produces = [MediaType.APPLICATION_JSON_VALUE],
  )
  fun compareEmPerson(
    @RequestParam crn: String,
    @RequestParam personId: String,
  ): ResponseEntity<EmCompareResponse> = ResponseEntity.ok(personService.compareEmPerson(crn, personId))

  @PreAuthorize(HAS_VIEW_ROLE)
  @Operation(
    tags = ["People"],
    summary = "Get raw caseload data",
    description = "Returns raw caseload rows for a Delius ID.",
  )
  @RequestMapping(
    method = [RequestMethod.GET],
    path = ["/raw-caseload/{deliusId}"],
    produces = [MediaType.APPLICATION_JSON_VALUE],
  )
  fun getRawCaseload(@PathVariable deliusId: String) = ResponseEntity.ok(
    personService.getRawCaseloadByDeliusId(deliusId),
  )

  @PreAuthorize(HAS_VIEW_ROLE)
  @Operation(
    tags = ["People"],
    summary = "Search for people by personal details - ** Dev use only **",
    description = "Searches caseload by partial forename and surname, date of birth, and postcode. This is for Dev use only **" +
      "Use CRN or person name/dob to return results from EM. The CRN option gets the person name and dob from CPR and then they " +
      "are used to search against EM data. Partial names will also match. Postcode is optional. " +
      "Use Accept: text/html for a formatted report, or application/json (the default) for JSON.",
  )
  @RequestMapping(
    method = [RequestMethod.POST],
    path = ["/search"],
    consumes = [MediaType.APPLICATION_JSON_VALUE],
    produces = [MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_HTML_VALUE],
  )
  fun searchPeopleByPersonalDetails(
    @Valid @RequestBody request: PersonSearchRequest,
    @RequestHeader(value = "Accept", required = false) accept: String? = null,
  ): ResponseEntity<*> {
    val response = personService.searchPeopleByPersonalDetails(request)
    val accepted = MediaType.parseMediaTypes(accept ?: MediaType.ALL_VALUE)
    fun quality(type: MediaType): Double = accepted
      .filter { it.includes(type) }
      .sortedWith(compareBy<MediaType> { it.isWildcardType }.thenBy { it.isWildcardSubtype })
      .firstOrNull()?.qualityValue ?: 0.0

    return if (quality(MediaType.TEXT_HTML) > quality(MediaType.APPLICATION_JSON)) {
      ResponseEntity.ok()
        .contentType(MediaType("text", "html", Charsets.UTF_8))
        .varyBy("Accept")
        .body(PersonSearchHtml.render(response))
    } else {
      ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).varyBy("Accept").body(response)
    }
  }

  @PreAuthorize(HAS_VIEW_ROLE)
  @Operation(tags = ["People"], summary = "Endpoint to establish whether a person exists in EMDI")
  @RequestMapping(
    method = [RequestMethod.GET],
    path = ["/exists/{crn}"],
    produces = [MediaType.APPLICATION_JSON_VALUE],
  )
  fun existsInEMDI(
    @PathVariable @Parameter(description = "The crn of the person", required = true) crn: String,
  ): ResponseEntity<ExistsInEMDI> {
    if (serviceOffline) {
      return ResponseEntity.internalServerError().build()
    }

    val provider = devPersonProvider.ifAvailable

    val useDevStub = devStubEnabled && crn in DEV_CRNS && provider != null
    val exists = if (useDevStub) {
      log.info("Using hardcoded dev person in existsInEMDI endpoint")
      true
    } else {
      personInPilotArea(crn)
    }

    return if (exists) {
      if (!useDevStub) {
        val username = if (accessControlEnabled) currentUserService.username() else null
        personSearchCache.prefetch(crn) {
          if (username != null && username != "SYSTEM") {
            checkUserAccess(username, crn)
          }
          personService.searchPeople(findPerson(crn))
        }
      }
      ResponseEntity.ok(
        ExistsInEMDI(
          URI("${serviceProperties.uiBaseUrl}/people/$crn/locations"),
        ),
      )
    } else {
      ResponseEntity.notFound().build()
    }
  }

  @PreAuthorize(HAS_EDIT_ROLE)
  @Operation(summary = "Clear the person search cache for a CRN")
  @DeleteMapping("/search-cache/{crn}")
  fun clearPersonSearchCache(@PathVariable crn: String): ResponseEntity<Void> {
    validateCrn(crn)
    val username = currentUserService.username()
    if (accessControlEnabled && username != "SYSTEM") {
      checkUserAccess(username, crn)
    }
    personSearchCache.clear(crn)
    return ResponseEntity.noContent().build()
  }

  private fun validateCrn(crn: String) {
    require(CRN_PATTERN.matches(crn)) {
      "The CRN provided ($crn) must be one uppercase letter followed by six digits"
    }
  }

  private fun personInPilotArea(crn: String): Boolean {
    validateCrn(crn)

    val pilotAreas = serviceProperties.deliusResponsibleOrganisations
      .map(String::trim)
      .filter(String::isNotEmpty)
      .toSet()
    if (pilotAreas.isEmpty()) return true

    val probationAreas = probationSearchApiClient.getProbationAreas(crn)
    probationAreas.forEach {
      if (it in pilotAreas) {
        return true
      }
    }
    return false
  }

  private fun enrichPeopleQueryCriteria(peopleQueryCriteria: PeopleQueryCriteria): PeopleQueryCriteria {
    val deliusId = peopleQueryCriteria.deliusId
      ?.trim()
      ?.takeIf(String::isNotEmpty)

    if (!peopleQueryCriteria.enrichIds || deliusId == null) {
      return peopleQueryCriteria
    }

    val enrichedPeopleQueryCriteria = findPerson(deliusId)

    return peopleQueryCriteria.copy(
      nomisId = peopleQueryCriteria.nomisId ?: enrichedPeopleQueryCriteria.nomisId,
      pncId = peopleQueryCriteria.pncId ?: enrichedPeopleQueryCriteria.pncId,
      orderIds = peopleQueryCriteria.orderIds.ifEmpty { enrichedPeopleQueryCriteria.orderIds },
      person = enrichedPeopleQueryCriteria.person,
    )
  }

  private fun findPerson(crn: String): PeopleQueryCriteria {
    validateCrn(crn)

    if (!cprEnabled) {
      return PeopleQueryCriteria(deliusId = crn)
    }

    val person = cprApiClient.getPersonByCrn(crn)

    val identifiers = person.identifiers
    log.info(
      "CPR returned identifiers for CRN {}: prisonNumbers={}, pncs={}, otherIdentifiers={}",
      crn,
      identifiers.prisonNumbers,
      identifiers.pncs,
      identifiers.otherIdentifiers,
    )

    return PeopleQueryCriteria(
      deliusId = crn,
      pncId = identifiers.pncs.firstOrNull(),
      nomisId = identifiers.prisonNumbers.firstOrNull(),
      orderIds = identifiers.otherIdentifiers.filter { it.startsWith("MON") },
      person = person,
    )
  }
}
