package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.athena.model.Datum
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.athena.AthenaProperties
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.athena.AthenaQueryRunner
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.athena.AwsProperties
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.DataIntegrityException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.model.PaginatedResult
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.EmPersonDetails
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PeopleQueryCriteria
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.Person
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PersonalDetailsSearchCriteria
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.String
import kotlin.collections.emptyList

class AthenaPersonRepositoryTest {

  private val runner = mockk<AthenaQueryRunner>()

  private val properties = AwsProperties(
    region = Region.EU_WEST_2,
    athena = AthenaProperties(
      role = null,
      mdssDatabase = "allied_mdss_test",
      fmsDatabase = "serco_fms_test",
      defaultDatabase = "allied_mdss_test",
      outputLocation = "s3://bucket/output",
      workgroup = "wg",
      pollIntervalMs = 500,
      timeoutMs = 60000,
    ),
  )

  private val repository = AthenaPersonRepository(runner, properties)

  @Test
  fun `findByPersonById should capture and verify the generated SQL`() {
    // Arrange
    val personId = "12345"
    val sqlSlot = slot<String>()

    every {
      runner.run<Person>(
        sql = capture(sqlSlot),
        database = eq(properties.athena.mdssDatabase),
        skipHeaderRow = eq(true),
        mapper = any(),
        params = eq(listOf(personId)),
      )
    } returns emptyList()

    // Act
    repository.findByPersonById(personId)

    // Assert (SQL now parameterised)
    assertThat(sqlSlot.captured).contains("WHERE c.mdss_person_id = CAST(? AS BIGINT)")
    assertThat(sqlSlot.captured).contains("LIMIT 1")
  }

  @Test
  fun `findEmPersonDetails should query by mdss person id and map comparison fields`() {
    val sqlSlot = slot<String>()
    val row = listOf(datum("John"), datum("Smith"), datum("1990-08-21"), datum("SW1H 9AJ"))
    every {
      runner.run<EmPersonDetails>(
        sql = capture(sqlSlot),
        database = eq(properties.athena.mdssDatabase),
        skipHeaderRow = eq(true),
        mapper = any(),
        params = eq(listOf("41593")),
      )
    } answers {
      val mapper = invocation.args[3] as (List<Datum>) -> EmPersonDetails
      listOf(mapper(row))
    }

    val result = repository.findEmPersonDetails("41593")

    assertThat(sqlSlot.captured).contains("WHERE c.mdss_person_id = CAST(? AS BIGINT)")
    assertThat(result).isEqualTo(
      EmPersonDetails("John", "Smith", LocalDate.of(1990, 8, 21), "SW1H 9AJ"),
    )
  }

  @Test
  fun `mapRow should map Athena columns to Person object correctly`() {
    // Arrange
    val mockRow = listOf(
      datum("41593"), // 0: person_id
      datum("b4b313f41b6c3e1072e76283b24bcbf6"), // 1: consumer_id
      datum("Sigmund Freud"), // 2: person name
      datum("O4649LX"), // 3: nomis_id
      datum("UF19/934776L"), // 4: pnc_id
      datum("X26170"), // 5: delius_id
      datum("C6263919"), // 5: hor_id
      datum("0987654321"), // 6: cepr_id
      datum("X69847"), // 7: prison_id
      datum("2020-01-01"), // 8: dob
      datum("LON 1243"), // 9: postcode
      datum("City"), // 10: city
      datum("Street"), // 11: street
      datum("ORDER123"), // 12: order_id
    )

    every { runner.run<Person>(any(), any(), any(), any(), any()) } answers {
      val mapper = it.invocation.args[3] as (List<Datum>) -> Person
      listOf(mapper(mockRow))
    }

    // Act
    val person = repository.findByPersonById("41593")

    // Assert
    requireNotNull(person)
    assertThat(person.personId).isEqualTo("41593")
    assertThat(person.nomisId).isEqualTo("O4649LX")
    assertThat(person.pncId).isEqualTo("UF19/934776L")
    assertThat(person.deliusId).isEqualTo("X26170")
    assertThat(person.horId).isEqualTo("C6263919")
    assertThat(person.ceprId).isEqualTo("0987654321")
    assertThat(person.prisonId).isEqualTo("X69847")
    assertThat(person.orderId).isEqualTo("ORDER123")
  }

  @Test
  fun `mapRow should throw DataIntegrityException if mandatory personId is missing`() {
    // Arrange
    val invalidRow = mutableListOf<Datum>().apply {
      add(datum(null)) // COL_PERSON_ID
      repeat(12) { add(datum("some value")) }
    }

    // Act
    every { runner.run<Any>(any(), any(), any(), any(), any()) } answers {
      val mapper = it.invocation.args[3] as (List<Datum>) -> Any
      listOf(mapper(invalidRow))
    }

    // Assert
    assertThrows<DataIntegrityException> {
      repository.findByPersonById("some-personId")
    }
  }

  @Test
  fun `search should OR populated person identifiers ignoring case`() {
    val sqlSlot = slot<String>()
    val paramsSlot = slot<List<String>>()

    every {
      runner.fetchPaged<Person>(
        sql = capture(sqlSlot),
        database = eq(properties.athena.defaultDatabase),
        cursor = isNull(),
        params = capture(paramsSlot),
        pageSize = eq(properties.athena.rowLimit),
        mapper = any(),
      )
    } returns PaginatedResult(emptyList(), null)

    repository.searchPeople(
      PeopleQueryCriteria(
        nomisId = "a1234Bc",
        pncId = "2016/0305863c",
        deliusId = "x123456",
      ),
      nextToken = null,
    )

    assertThat(sqlSlot.captured)
      .contains(
        "AND (UPPER(c.nomis_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.delius_id) = UPPER(CAST(? AS VARCHAR)))",
      )

    assertThat(paramsSlot.captured).startsWith(
      "a1234Bc",
      "2016/0305863c",
      "20160305863c",
      "16/0305863c",
      "160305863c",
      "2016/305863c",
      "16/305863c",
      "x123456",
    )
  }

  @Test
  fun `search should filter by order IDs ignoring case using an IN query`() {
    val sqlSlot = slot<String>()
    val paramsSlot = slot<List<String>>()

    every {
      runner.fetchPaged<Person>(
        sql = capture(sqlSlot),
        database = eq(properties.athena.defaultDatabase),
        cursor = isNull(),
        params = capture(paramsSlot),
        pageSize = eq(properties.athena.rowLimit),
        mapper = any(),
      )
    } returns PaginatedResult(emptyList(), null)

    repository.searchPeople(
      PeopleQueryCriteria(
        deliusId = "X123456",
        orderIds = listOf("mon12345", " Mon67890 ", ""),
      ),
      nextToken = null,
    )

    assertThat(sqlSlot.captured)
      .contains(
        "AND (UPPER(c.delius_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.order_id) IN (UPPER(CAST(? AS VARCHAR)), UPPER(CAST(? AS VARCHAR))))",
      )

    assertThat(paramsSlot.captured).startsWith(
      "X123456",
      "mon12345",
      "Mon67890",
    )
  }

  @Test
  fun `search should include four variations for two digit PNC years`() {
    val sqlSlot = slot<String>()
    val paramsSlot = slot<List<String>>()

    every {
      runner.fetchPaged<Person>(
        sql = capture(sqlSlot),
        database = eq(properties.athena.defaultDatabase),
        cursor = isNull(),
        params = capture(paramsSlot),
        pageSize = eq(properties.athena.rowLimit),
        mapper = any(),
      )
    } returns PaginatedResult(emptyList(), null)

    repository.searchPeople(
      PeopleQueryCriteria(
        pncId = "95/0202300L",
      ),
      nextToken = null,
    )

    assertThat(sqlSlot.captured)
      .contains(
        "AND (UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)) OR UPPER(c.pnc_id) = UPPER(CAST(? AS VARCHAR)))",
      )

    assertThat(paramsSlot.captured).startsWith(
      "95/0202300L",
      "950202300L",
      "1995/0202300L",
      "19950202300L",
      "95/202300L",
      "1995/202300L",
    )
  }

  @Test
  fun `search should include leading zero trimmed PNC variations for four digit years`() {
    val paramsSlot = slot<List<String>>()

    every {
      runner.fetchPaged<Person>(
        sql = any(),
        database = eq(properties.athena.defaultDatabase),
        cursor = isNull(),
        params = capture(paramsSlot),
        pageSize = eq(properties.athena.rowLimit),
        mapper = any(),
      )
    } returns PaginatedResult(emptyList(), null)

    repository.searchPeople(
      PeopleQueryCriteria(
        pncId = "2018/0063295X",
      ),
      nextToken = null,
    )

    assertThat(paramsSlot.captured).startsWith(
      "2018/0063295X",
      "20180063295X",
      "18/0063295X",
      "180063295X",
      "2018/63295X",
      "18/63295X",
    )
  }

  @Test
  fun `findTopMatchingPeople should batch GPS data for distinct people and retain all caseload records`() {
    val caseloadSql = slot<String>()
    val gpsSql = slot<String>()
    val params = slot<List<String>>()
    val row = personalDetailsRow(null) + listOf(datum("2026-12-18 00:00:00.000000"), datum("true"))
    val duplicate = row.toMutableList().apply { this[13] = datum("ORDER2") }
    val newerPerson = row.toMutableList().apply {
      this[0] = datum("41594")
      this[20] = datum("false")
    }
    val olderPerson = row.toMutableList().apply { this[0] = datum("41595") }
    every {
      runner.run<Person>(and(capture(caseloadSql), match { it.contains(".caseload") }), eq(properties.athena.mdssDatabase), eq(true), any(), capture(params))
    } answers {
      val mapper = arg<(List<Datum>) -> Person>(3)
      listOf(row, duplicate, newerPerson, olderPerson).map(mapper)
    }
    every {
      runner.run<Pair<String, Instant?>>(
        and(capture(gpsSql), match { it.contains(".position") }),
        eq(properties.athena.mdssDatabase),
        eq(true),
        any(),
        eq(listOf("41593", "41594", "41595")),
      )
    } answers {
      val mapper = arg<(List<Datum>) -> Pair<String, Instant?>>(3)
      listOf(
        mapper(listOf(datum("41593"), datum("2026-12-18 12:34:56.123456"))),
        mapper(listOf(datum("41594"), datum("2026-12-19 12:34:56.123456"))),
        mapper(listOf(datum("41595"), datum("2026-12-17 12:34:56.123456"))),
      )
    }

    val people = repository.findTopMatchingPeople(
      PeopleQueryCriteria(nomisId = "A1234BC", pncId = "2025/0566500Q", deliusId = "X123456", orderIds = listOf("MON10206877")),
    )

    assertThat(caseloadSql.captured)
      .contains("FROM allied_mdss_test.caseload c")
      .contains("WHERE c.grouped_date = (SELECT max(grouped_date) FROM matching_records)")
      .contains("CASE WHEN c.is_monitored = TRUE THEN 0 ELSE 1 END")
      .contains("c.is_monitored DESC NULLS LAST")
      .doesNotContain("LIMIT 1", "allied_mdss_test.position")
    assertThat(params.captured).containsExactly(
      "A1234BC", "2025/0566500Q", "20250566500Q", "25/0566500Q",
      "250566500Q", "2025/566500Q", "25/566500Q", "X123456", "MON10206877",
    )
    assertThat(gpsSql.captured)
      .contains("SELECT person_id, MAX(position_gps_date) AS latest_position_gps_date")
      .contains("FROM allied_mdss_test.position")
      .contains("WHERE person_id IN (CAST(? AS BIGINT), CAST(? AS BIGINT), CAST(? AS BIGINT))")
      .contains("AND position_gps_date >= TIMESTAMP")
      .contains("GROUP BY person_id")
    assertThat(people.map { it.personId }).containsExactly("41594", "41593", "41593", "41595")
    assertThat(people.map { it.positionData?.latestPositionGpsDate }).containsExactly(
      Instant.parse("2026-12-19T12:34:56.123456Z"),
      Instant.parse("2026-12-18T12:34:56.123456Z"),
      Instant.parse("2026-12-18T12:34:56.123456Z"),
      Instant.parse("2026-12-17T12:34:56.123456Z"),
    )
    assertThat(people[1].orderId).isEqualTo("ORDER1")
    assertThat(people[2].orderId).isEqualTo("ORDER2")
    assertThat(people.last().positionData?.hasPositionData).isTrue()
    verify(exactly = 1) {
      runner.run<Pair<String, Instant?>>(match { it.contains(".position") }, any(), any(), any(), any())
    }
  }

  @Test
  fun `findTopMatchingPeople should skip historical GPS search when any candidate has a recent ping`() {
    val recentSql = slot<String>()
    val criteria = PeopleQueryCriteria(nomisId = "A1234BC")
    val people = listOf("41593", "41594", "41594", "41595", "41596").map { Person(personId = it) }
    val configuredRepository = AthenaPersonRepository(runner, properties.copy(athena = properties.athena.copy(personSearchGpsLookbackDays = 3)))
    val earliestCutoff = LocalDate.now(ZoneOffset.UTC).minusDays(3)
    every {
      runner.run<Person>(match { it.contains(".caseload") }, any(), any(), any(), any())
    } returns people
    every {
      runner.run<Pair<String, Instant?>>(
        and(capture(recentSql), match { it.contains("position_gps_date >= TIMESTAMP") }),
        any(),
        any(),
        any(),
        eq(listOf("41593", "41594", "41595", "41596")),
      )
    } returns listOf("41593" to Instant.parse("2026-12-21T12:00:00Z"), "41595" to null)
    val result = configuredRepository.findTopMatchingPeople(criteria)

    val latestCutoff = LocalDate.now(ZoneOffset.UTC).minusDays(3)
    val cutoff = Regex("TIMESTAMP '([^']+)'").find(recentSql.captured)!!.groupValues[1]
    assertThat(cutoff).isIn("$earliestCutoff 00:00:00", "$latestCutoff 00:00:00")
    assertThat(result.map { it.personId }).containsExactly("41593", "41594", "41594", "41595", "41596")
    assertThat(result.map { it.positionData?.latestPositionGpsDate }).containsExactly(
      Instant.parse("2026-12-21T12:00:00Z"),
      null,
      null,
      null,
      null,
    )
    assertThat(result.last().positionData?.hasPositionData).isFalse()
    verify(exactly = 1) {
      runner.run<Pair<String, Instant?>>(match { it.contains(".position") }, any(), any(), any(), any())
    }
  }

  @Test
  fun `findTopMatchingPeople should query historical GPS dates for all distinct candidates when none has a recent ping`() {
    val recentSql = slot<String>()
    val historicalSql = slot<String>()
    val criteria = PeopleQueryCriteria(nomisId = "A1234BC")
    val people = listOf("41593", "41594", "41594", "41595", "41596").map { Person(personId = it) }
    val configuredRepository = AthenaPersonRepository(runner, properties.copy(athena = properties.athena.copy(personSearchGpsLookbackDays = 3)))
    val earliestCutoff = LocalDate.now(ZoneOffset.UTC).minusDays(3)
    every {
      runner.run<Person>(match { it.contains(".caseload") }, any(), any(), any(), any())
    } returns people
    every {
      runner.run<Pair<String, Instant?>>(
        and(capture(recentSql), match { it.contains("position_gps_date >= TIMESTAMP") }),
        any(),
        any(),
        any(),
        eq(listOf("41593", "41594", "41595", "41596")),
      )
    } returns listOf("41595" to null)
    every {
      runner.run<Pair<String, Instant?>>(
        and(capture(historicalSql), match { it.contains("position_gps_date < TIMESTAMP") }),
        any(),
        any(),
        any(),
        eq(listOf("41593", "41594", "41595", "41596")),
      )
    } returns listOf(
      "41594" to Instant.parse("2026-11-01T12:00:00Z"),
      "41595" to Instant.parse("2026-10-01T12:00:00Z"),
    )

    val result = configuredRepository.findTopMatchingPeople(criteria)

    val latestCutoff = LocalDate.now(ZoneOffset.UTC).minusDays(3)
    val cutoff = Regex("TIMESTAMP '([^']+)'").find(recentSql.captured)!!.groupValues[1]
    assertThat(cutoff).isIn("$earliestCutoff 00:00:00", "$latestCutoff 00:00:00")
    assertThat(historicalSql.captured).contains("position_gps_date < TIMESTAMP '$cutoff'")
    assertThat(result.map { it.personId }).containsExactly("41594", "41594", "41595", "41593", "41596")
    assertThat(result.map { it.positionData?.latestPositionGpsDate }).containsExactly(
      Instant.parse("2026-11-01T12:00:00Z"),
      Instant.parse("2026-11-01T12:00:00Z"),
      Instant.parse("2026-10-01T12:00:00Z"),
      null,
      null,
    )
    assertThat(result.last().positionData?.hasPositionData).isFalse()
    verify(exactly = 2) {
      runner.run<Pair<String, Instant?>>(match { it.contains(".position") }, any(), any(), any(), any())
    }
  }

  @Test
  fun `findTopMatchingPeople should not query positions when there is no match`() {
    every { runner.run<Person>(any(), any(), any(), any(), any()) } returns emptyList()

    assertThat(repository.findTopMatchingPeople(PeopleQueryCriteria(nomisId = "A1234BC"))).isEmpty()
    verify(exactly = 0) {
      runner.run<Pair<String, Instant?>>(match { it.contains("FROM allied_mdss_test.position") }, any(), any(), any(), any())
    }
  }

  @Test
  fun `findTopMatchingPeople should return no position data when the GPS date is null`() {
    every { runner.run<Person>(match { it.contains(".caseload") }, any(), any(), any(), any()) } returns listOf(Person(personId = "41593"))
    every {
      runner.run<Pair<String, Instant?>>(match { it.contains(".position") }, any(), any(), any(), eq(listOf("41593")))
    } answers {
      val mapper = arg<(List<Datum>) -> Pair<String, Instant?>>(3)
      listOf(mapper(listOf(datum("41593"), datum(null))))
    }

    val person = repository.findTopMatchingPeople(PeopleQueryCriteria(nomisId = "A1234BC")).single()

    assertThat(person.positionData?.hasPositionData).isFalse()
    assertThat(person.positionData?.latestPositionGpsDate).isNull()
    verify(exactly = 2) {
      runner.run<Pair<String, Instant?>>(match { it.contains(".position") }, any(), any(), any(), eq(listOf("41593")))
    }
  }

  @Test
  fun `findByPersonalDetails should use case insensitive partial name and exact birth date and postcode filters`() {
    val sqlSlot = slot<String>()
    val paramsSlot = slot<List<String>>()
    val request = PersonalDetailsSearchCriteria(
      forename = " sig ",
      surname = " fre ",
      dateOfBirth = LocalDate.of(1856, 5, 6),
      postcode = " nw3 5sx ",
    )

    every {
      runner.run<Person>(
        sql = capture(sqlSlot),
        database = eq(properties.athena.mdssDatabase),
        skipHeaderRow = eq(true),
        mapper = any(),
        params = capture(paramsSlot),
      )
    } returns emptyList()

    repository.findByPersonalDetails(request)

    assertThat(sqlSlot.captured)
      .contains("FROM allied_mdss_test.caseload c")
      .contains("LOWER(c.first_name) LIKE LOWER(CAST(? AS VARCHAR))")
      .contains("LOWER(c.last_name) LIKE LOWER(CAST(? AS VARCHAR))")
      .contains("c.date_of_birth = CAST(? AS DATE)")
      .contains("LOWER(c.postcode) = LOWER(CAST(? AS VARCHAR))")
      .contains("SELECT max(p.position_gps_date)")
      .contains("WHERE p.person_id = c.mdss_person_id")
      .contains("c.responsible_organisation AS responsible_organisation")
      .contains("c.enforceable_condition AS enforceable_condition")
      .contains("c.order_start_date AS order_start_date")
      .contains("c.order_end_date AS order_end_date")
      .contains("ORDER BY c.grouped_date DESC")
    assertThat(paramsSlot.captured).containsExactly(
      "%sig%",
      "%fre%",
      "'1856-05-06'",
      "nw3 5sx",
    )
  }

  @Test
  fun `findByPersonalDetails should omit postcode filter when postcode is unavailable`() {
    val sqlSlot = slot<String>()
    val paramsSlot = slot<List<String>>()
    val criteria = PersonalDetailsSearchCriteria(
      forename = "John",
      surname = "Smith",
      dateOfBirth = LocalDate.of(1990, 8, 21),
      postcode = null,
    )
    every {
      runner.run<Person>(
        sql = capture(sqlSlot),
        database = eq(properties.athena.mdssDatabase),
        skipHeaderRow = eq(true),
        mapper = any(),
        params = capture(paramsSlot),
      )
    } returns emptyList()

    repository.findByPersonalDetails(criteria)

    assertThat(sqlSlot.captured)
      .contains("LOWER(c.first_name) LIKE LOWER(CAST(? AS VARCHAR))")
      .contains("LOWER(c.last_name) LIKE LOWER(CAST(? AS VARCHAR))")
      .contains("c.date_of_birth = CAST(? AS DATE)")
      .doesNotContain("LOWER(c.postcode)")
    assertThat(paramsSlot.captured).containsExactly(
      "%John%",
      "%Smith%",
      "'1990-08-21'",
    )
  }

  @Test
  fun `findByPersonalDetails should omit date of birth filter when date of birth is unavailable`() {
    val sqlSlot = slot<String>()
    val paramsSlot = slot<List<String>>()
    val criteria = PersonalDetailsSearchCriteria(
      forename = "John",
      surname = "Smith",
      dateOfBirth = null,
      postcode = "SW1H 9AJ",
    )
    every {
      runner.run<Person>(
        sql = capture(sqlSlot),
        database = eq(properties.athena.mdssDatabase),
        skipHeaderRow = eq(true),
        mapper = any(),
        params = capture(paramsSlot),
      )
    } returns emptyList()

    repository.findByPersonalDetails(criteria)

    assertThat(sqlSlot.captured)
      .contains("LOWER(c.first_name) LIKE LOWER(CAST(? AS VARCHAR))")
      .contains("LOWER(c.last_name) LIKE LOWER(CAST(? AS VARCHAR))")
      .doesNotContain("c.date_of_birth = CAST(? AS DATE)")
      .contains("LOWER(c.postcode) = LOWER(CAST(? AS VARCHAR))")
    assertThat(paramsSlot.captured).containsExactly(
      "%John%",
      "%Smith%",
      "SW1H 9AJ",
    )
  }

  @Test
  fun `findByPersonalDetails should identify and map the latest position data`() {
    val row = personalDetailsRow("2026-07-30 12:34:56.123456")
    every { runner.run<Person>(any(), any(), any(), any(), any()) } answers {
      val mapper = it.invocation.args[3] as (List<Datum>) -> Person
      listOf(mapper(row))
    }

    val result = repository.findByPersonalDetails(personalDetailsRequest()).single()

    assertThat(result.positionData?.hasPositionData).isTrue()
    assertThat(result.positionData?.latestPositionGpsDate)
      .isEqualTo(Instant.parse("2026-07-30T12:34:56.123456Z"))
    assertThat(result.responsibleOrganisation).isEqualTo("Probation London Licences")
    assertThat(result.enforceableCondition).isEqualTo("Location Monitoring (Fitted Device)")
    assertThat(result.orderStartDate).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"))
    assertThat(result.orderEndDate).isEqualTo(Instant.parse("2026-12-31T23:59:59Z"))
  }

  @Test
  fun `findByPersonalDetails should explicitly identify when position data does not exist`() {
    val row = personalDetailsRow(null)
    every { runner.run<Person>(any(), any(), any(), any(), any()) } answers {
      val mapper = it.invocation.args[3] as (List<Datum>) -> Person
      listOf(mapper(row))
    }

    val result = repository.findByPersonalDetails(personalDetailsRequest()).single()

    assertThat(result.positionData?.hasPositionData).isFalse()
    assertThat(result.positionData?.latestPositionGpsDate).isNull()
  }

  private fun personalDetailsRequest() = PersonalDetailsSearchCriteria(
    forename = "Sig",
    surname = "Fre",
    dateOfBirth = LocalDate.of(1856, 5, 6),
    postcode = "NW3 5SX",
  )

  private fun personalDetailsRow(latestPositionGpsDate: String?) = listOf(
    datum("41593"),
    datum("wearer-1"),
    datum("Sigmund Freud"),
    datum("A1234BC"),
    datum("PNC123"),
    datum("E643189"),
    datum(null),
    datum(null),
    datum(null),
    datum("1856-05-06"),
    datum("NW3 5SX"),
    datum("London"),
    datum("20 Maresfield Gardens"),
    datum("ORDER1"),
    datum(latestPositionGpsDate),
    datum("Probation London Licences"),
    datum("Location Monitoring (Fitted Device)"),
    datum("2026-01-01 00:00:00.000000"),
    datum("2026-12-31 23:59:59.000000"),
  )

  private fun datum(value: String?): Datum = Datum.builder().varCharValue(value).build()
}
