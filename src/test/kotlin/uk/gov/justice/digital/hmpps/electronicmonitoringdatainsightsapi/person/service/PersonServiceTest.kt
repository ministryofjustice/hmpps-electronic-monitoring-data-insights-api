package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.service

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.alert.PersonMatchAlertService
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.cpr.CprAddress
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.cpr.CprAddressStatus
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.cpr.CprAlias
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.cpr.CprApiClient
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.cpr.CprIdentifiers
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.cpr.CprPerson
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.api.PersonSearchRequest
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.api.PersonSearchType
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.entity.PersonMatchScoreEntity
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.EmPersonDetails
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PagedPeople
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PeopleQueryCriteria
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.Person
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PositionData
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository.PersonMatchScoreRepository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository.PersonRepository
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class PersonServiceTest {

  private val personRepository = mockk<PersonRepository>()
  private val cprApiClient = mockk<CprApiClient>()
  private val personMatchScoreRepository = mockk<PersonMatchScoreRepository>()
  private val personMatchAlertService = mockk<PersonMatchAlertService>(relaxed = true)
  private val personService = PersonService(
    personRepository,
    cprApiClient,
    personMatchScoreRepository,
    PersonMatchingProperties(),
    personMatchAlertService,
    mockk(),
  )

  @BeforeEach
  fun setUpMatchScoreRepository() {
    every { personMatchScoreRepository.findFirstByCrnAndPersonIdOrderByCreatedAtDesc(any(), any()) } returns null
  }

  @Test
  fun `searchPeople should retain all eligible candidates in GPS date order`() {
    val criteria = PeopleQueryCriteria(nomisId = "A1234BC")
    val now = Instant.now()
    val person = Person(
      personId = "41593",
      enforceableCondition = "location_monitoring",
      orderStartDate = now.minusSeconds(3600),
      orderEndDate = now.plusSeconds(3600),
      positionData = PositionData(true, now),
    )
    val olderPerson = person.copy(personId = "41594", positionData = PositionData(true, now.minusSeconds(60)))
    val wrongCondition = person.copy(enforceableCondition = "curfew")
    val noPositions = person.copy(personId = "41595", positionData = PositionData(false, null))
    every { personRepository.findTopMatchingPeople(criteria) } returns listOf(wrongCondition, person, olderPerson, noPositions)

    assertThat(personService.searchPeople(criteria)).isEqualTo(PagedPeople(listOf(person, olderPerson), null))
    verify(exactly = 0) { personRepository.searchPeople(any(), any()) }
  }

  @Test
  fun `searchPeopleByPersonalDetails should still fetch all identifier matches`() {
    val cprPerson = nonExactCprPerson()
    val criteria = PeopleQueryCriteria(deliusId = "X123456", person = cprPerson)
    val first = Person(personId = "1")
    val second = Person(personId = "2")
    every { cprApiClient.getPersonByCrn("X123456") } returns cprPerson
    every { personRepository.searchPeople(criteria, null) } returns PagedPeople(listOf(first), "next-page")
    every { personRepository.searchPeople(criteria, "next-page") } returns PagedPeople(listOf(second), null)

    val result = personService.searchPeopleByPersonalDetails(PersonSearchRequest(crn = "X123456"))

    assertThat(result.searchType).isEqualTo(PersonSearchType.IDENTIFIER)
    assertThat(result.athenaPeople).containsExactly(first, second)
    verify(exactly = 0) { personRepository.findTopMatchingPeople(any()) }
  }

  @Test
  fun `personMatchScore should persist a score of 100 when all details match`() {
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }
    val cprPerson = CprPerson(
      firstName = " John ",
      lastName = "Smith",
      dateOfBirth = "1990-08-21",
      addresses = listOf(
        CprAddress(postcode = "SW1H 9AJ", status = CprAddressStatus(code = "m")),
      ),
      identifiers = CprIdentifiers(crns = listOf("X123456")),
    )
    val emPerson = Person(
      personId = "41593",
      personName = "john smith",
      dob = LocalDate.of(1990, 8, 21),
      postCode = "SW1H9AJ",
    )

    val result = personService.personMatchScore(cprPerson, emPerson)

    assertThat(result.crn).isEqualTo("X123456")
    assertThat(result.personId).isEqualTo("41593")
    assertThat(result.exactNameMatch).isTrue()
    assertThat(result.exactPostcodeMatch).isTrue()
    assertThat(result.postcodeMatchedPreviousAddress).isFalse()
    assertThat(result.exactDobMatch).isTrue()
    assertThat(result.overallMatchScore).isEqualTo(100.0)
    verify(exactly = 1) { personMatchScoreRepository.save(result) }
    verify(exactly = 1) { personMatchAlertService.alertIfBelowThreshold(result) }
  }

  @Test
  fun `personMatchScore should ignore punctuation when matching names`() {
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }
    val cprPerson = CprPerson(
      firstName = "John",
      lastName = "O'BRIEN",
      identifiers = CprIdentifiers(crns = listOf("X123456")),
    )
    val emPerson = Person(
      personId = "41593",
      personName = "John OBRIEN",
    )

    val result = personService.personMatchScore(cprPerson, emPerson)

    assertThat(result.exactNameMatch).isTrue()
    assertThat(result.nameScore).isEqualTo(100.0)
  }

  @Test
  fun `personMatchScore should treat hyphens and spaces equally when matching names`() {
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }
    val cprPerson = CprPerson(
      firstName = "John",
      lastName = "Hyde-da-Silva",
      identifiers = CprIdentifiers(crns = listOf("X123456")),
    )
    val emPerson = Person(
      personId = "41593",
      personName = "John HYDE-Da SILVA",
    )

    val result = personService.personMatchScore(cprPerson, emPerson)

    assertThat(result.exactNameMatch).isTrue()
    assertThat(result.nameScore).isEqualTo(100.0)
  }

  @Test
  fun `personMatchScore should ignore numbers when matching names`() {
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }
    val cprPerson = CprPerson(
      firstName = "John2",
      lastName = "Smith3",
      identifiers = CprIdentifiers(crns = listOf("X123456")),
    )
    val emPerson = Person(
      personId = "41593",
      personName = "John Smith",
    )

    val result = personService.personMatchScore(cprPerson, emPerson)

    assertThat(result.exactNameMatch).isTrue()
    assertThat(result.nameScore).isEqualTo(100.0)
  }

  @Test
  fun `personMatchScore should fuzzy match differences and tolerate missing main address`() {
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }
    val cprPerson = CprPerson(
      firstName = "Jon",
      lastName = "Smith",
      dateOfBirth = "1990-08-22",
      addresses = listOf(CprAddress(postcode = "SW1H 9AJ", status = CprAddressStatus(code = "P"))),
      identifiers = CprIdentifiers(crns = listOf("X123456")),
    )
    val emPerson = Person(
      personId = "41593",
      personName = "John Smith",
      dob = LocalDate.of(1990, 8, 21),
      postCode = "SW1H 9AJ",
    )

    val result = personService.personMatchScore(cprPerson, emPerson)

    assertThat(result.exactNameMatch).isFalse()
    assertThat(result.exactPostcodeMatch).isFalse()
    assertThat(result.exactDobMatch).isFalse()
    assertThat(result.nameScore).isGreaterThan(0.0)
    assertThat(result.postcodeScore).isZero()
    assertThat(result.dobScore).isGreaterThan(99.0)
    assertThat(result.overallMatchScore).isBetween(60.0, 70.0)
  }

  @Test
  fun `personMatchScore should identify an EM postcode matching a previous CPR address`() {
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }
    val cprPerson = CprPerson(
      firstName = "John",
      lastName = "Smith",
      dateOfBirth = "1990-08-21",
      addresses = listOf(
        CprAddress(postcode = "SW1H 9AJ", status = CprAddressStatus(code = "M")),
        CprAddress(postcode = "LS1 1AA", status = CprAddressStatus(code = "P")),
      ),
      identifiers = CprIdentifiers(crns = listOf("X123456")),
    )
    val emPerson = Person(
      personId = "41593",
      personName = "John Smith",
      dob = LocalDate.of(1990, 8, 21),
      postCode = "ls11aa",
    )

    val result = personService.personMatchScore(cprPerson, emPerson)

    assertThat(result.exactPostcodeMatch).isFalse()
    assertThat(result.postcodeMatchedPreviousAddress).isTrue()
    verify(exactly = 1) { personMatchAlertService.alertIfBelowThreshold(result) }
  }

  @Test
  fun `personMatchScore should match an EM surname against part of a compound CPR surname`() {
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }
    val cprPerson = CprPerson(
      firstName = "John",
      lastName = "Smith-Jones",
      identifiers = CprIdentifiers(crns = listOf("X123456")),
    )
    val emPerson = Person(
      personId = "41593",
      personName = "John Jones",
    )

    val result = personService.personMatchScore(cprPerson, emPerson)

    assertThat(result.exactNameMatch).isFalse()
    assertThat(result.nameScore).isEqualTo(100.0)
  }

  @Test
  fun `personMatchScore should score the best alias separately from the primary name`() {
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }
    val cprPerson = nonExactCprPerson().copy(
      firstName = "Mary",
      lastName = "Jones",
      dateOfBirth = null,
      addresses = emptyList(),
      aliases = listOf(CprAlias("John", "Smith"), CprAlias("Jane", "Doe")),
    )

    val result = personService.personMatchScore(cprPerson, emPerson())

    assertThat(result.nameScore).isEqualTo(0.0)
    assertThat(result.overallMatchScore).isEqualTo(0.0)
    assertThat(result.aliasNameScore).isEqualTo(100.0)
    assertThat(result.overallMatchScoreWithAlias).isEqualTo(40.0)
    verify(exactly = 1) { personMatchAlertService.alertIfBelowThreshold(result) }
  }

  @Test
  fun `personMatchScore should not alert when the latest score is unchanged`() {
    every { personMatchScoreRepository.findFirstByCrnAndPersonIdOrderByCreatedAtDesc("X123456", "41593") } returns previousMatch(96.0)
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }

    val result = personService.personMatchScore(nonExactCprPerson(), emPerson())

    assertThat(result.overallMatchScore).isEqualTo(96.0)
    verify(exactly = 1) { personMatchScoreRepository.save(result) }
    verify(exactly = 0) { personMatchAlertService.alertIfBelowThreshold(any()) }
  }

  @Test
  fun `personMatchScore should alert when the latest score has changed`() {
    every { personMatchScoreRepository.findFirstByCrnAndPersonIdOrderByCreatedAtDesc("X123456", "41593") } returns previousMatch(95.0)
    every { personMatchScoreRepository.save(any()) } answers { firstArg() }

    val result = personService.personMatchScore(nonExactCprPerson(), emPerson())

    assertThat(result.overallMatchScore).isEqualTo(96.0)
    verify(exactly = 1) { personMatchAlertService.alertIfBelowThreshold(result) }
  }

  private fun nonExactCprPerson() = CprPerson(
    firstName = "Jon",
    lastName = "Smith",
    dateOfBirth = "1990-08-21",
    addresses = listOf(CprAddress(postcode = "SW1H 9AJ", status = CprAddressStatus(code = "M"))),
    identifiers = CprIdentifiers(crns = listOf("X123456")),
  )

  private fun emPerson() = Person(
    personId = "41593",
    personName = "John Smith",
    dob = LocalDate.of(1990, 8, 21),
    postCode = "SW1H9AJ",
  )

  private fun previousMatch(overallMatchScore: Double) = PersonMatchScoreEntity(
    id = UUID.randomUUID(),
    crn = "X123456",
    personId = "41593",
    exactNameMatch = false,
    exactPostcodeMatch = true,
    exactDobMatch = true,
    nameScore = 90.0,
    postcodeScore = 100.0,
    dobScore = 100.0,
    overallMatchScore = overallMatchScore,
    createdAt = Instant.parse("2026-08-16T10:00:00Z"),
  )

  @Test
  fun `getPersonById should call repository and return the result`() {
    // Arrange
    val personId = "ABC123"
    val mockPerson = Person(personId = "123456")

    every { personRepository.findByPersonById(personId) } returns mockPerson

    // Act
    val result = personService.getPersonById(personId)

    // Assert
    assertThat(result).isEqualTo(mockPerson)
    assertThat(result?.personId).isEqualTo("123456")

    verify(exactly = 1) { personRepository.findByPersonById(personId) }
  }

  @Test
  fun `compareEmPerson should compare CPR and Athena details`() {
    every { cprApiClient.getPersonByCrn("X123456") } returns CprPerson(
      firstName = " John ",
      lastName = "Smith",
      dateOfBirth = "1990-08-21",
      addresses = listOf(CprAddress(postcode = "SW1H 9AJ", status = CprAddressStatus(code = "M"))),
      identifiers = CprIdentifiers(crns = listOf("X123456")),
    )
    every { personRepository.findEmPersonDetails("41593") } returns EmPersonDetails(
      forename = "JOHN",
      surname = "Smyth",
      dateOfBirth = LocalDate.of(1990, 8, 21),
      postcode = "sw1h9aj",
    )

    val result = personService.compareEmPerson("X123456", "41593")

    assertThat(result.forename.matches).isTrue()
    assertThat(result.surname.matches).isFalse()
    assertThat(result.dateOfBirth.matches).isTrue()
    assertThat(result.postcode.matches).isTrue()
    assertThat(result.postcode.matchesPreviousAddress).isFalse()
    assertThat(result.surname.cpr).isEqualTo("Smith")
    assertThat(result.surname.athena).isEqualTo("Smyth")
  }

  @Test
  fun `compareEmPerson should identify a postcode matching another CPR address`() {
    every { cprApiClient.getPersonByCrn("X123456") } returns CprPerson(
      addresses = listOf(
        CprAddress(postcode = "SW1H 9AJ", status = CprAddressStatus(code = "M")),
        CprAddress(postcode = "LS1 1AA", status = CprAddressStatus(code = "P")),
      ),
      identifiers = CprIdentifiers(crns = listOf("X123456")),
    )
    every { personRepository.findEmPersonDetails("41593") } returns EmPersonDetails(
      forename = null,
      surname = null,
      dateOfBirth = null,
      postcode = "ls11aa",
    )

    val result = personService.compareEmPerson("X123456", "41593")

    assertThat(result.postcode.matches).isFalse()
    assertThat(result.postcode.matchesPreviousAddress).isTrue()
  }
}
