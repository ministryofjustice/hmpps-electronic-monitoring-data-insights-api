package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository

import mu.KotlinLogging
import org.springframework.stereotype.Repository
import software.amazon.awssdk.services.athena.model.Datum
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.athena.AthenaQueryRunner
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.athena.AwsProperties
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.DataIntegrityException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.util.DateTimeConstants
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.EmPersonDetails
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PagedPeople
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PeopleQueryCriteria
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.Person
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PersonalDetailsSearchCriteria
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PositionData
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.String

private val log = KotlinLogging.logger {}

@Repository
class AthenaPersonRepository(
  private val runner: AthenaQueryRunner,
  private val properties: AwsProperties,
) : PersonRepository {

  override fun searchPeople(personsQueryCriteria: PeopleQueryCriteria, nextToken: String?): PagedPeople {
    val built = buildPersonSearchSql(personsQueryCriteria)
    val distinctOrderIds = mutableSetOf<String>()

    val result = runner.fetchPaged(
      sql = built.sql,
      database = properties.athena.defaultDatabase,
      cursor = nextToken,
      pageSize = properties.athena.rowLimit,
      mapper = { cols ->
        cols.getOrNull(COL_ORDER_ID)
          ?.varCharValue()
          ?.trim()
          ?.takeIf(String::isNotEmpty)
          ?.let(distinctOrderIds::add)

        mapRow(cols)
      },
      params = built.params,
    )

    log.info("Athena person search returned {} people with {} distinct orderIds", result.items.size, distinctOrderIds.size)
    return PagedPeople(persons = result.items, nextToken = result.nextToken)
  }

  override fun findTopMatchingPeople(personsQueryCriteria: PeopleQueryCriteria): List<Person> {
    val built = buildTopMatchingPeopleSql(personsQueryCriteria)
    val people = runner.run(
      sql = built.sql,
      database = properties.athena.mdssDatabase,
      skipHeaderRow = true,
      mapper = ::mapRow,
      params = built.params,
    )
    if (people.isEmpty()) return emptyList()

    val personIds = people.map { requireNotNull(it.personId) }.distinct()
    val cutoff = LocalDate.now(ZoneOffset.UTC).minusDays(properties.athena.personSearchGpsLookbackDays.toLong())
    val recentPositions = findLatestGpsDates(personIds, cutoff, recent = true)
    val missingPersonIds = personIds.filter { recentPositions[it] == null }
    val latestPositions = if (missingPersonIds.isEmpty()) {
      recentPositions
    } else {
      recentPositions + findLatestGpsDates(missingPersonIds, cutoff, recent = false)
    }

    // Keep every caseload record until the service has applied the eligibility filters.
    return people.map { person ->
      val latestPositionGpsDate = latestPositions[requireNotNull(person.personId)]
      person.copy(
        positionData = PositionData(
          hasPositionData = latestPositionGpsDate != null,
          latestPositionGpsDate = latestPositionGpsDate,
        ),
      )
    }.sortedByDescending { it.positionData?.latestPositionGpsDate }
  }

  private fun findLatestGpsDates(personIds: List<String>, cutoff: LocalDate, recent: Boolean): Map<String, Instant?> {
    val placeholders = personIds.joinToString(", ") { "CAST(? AS BIGINT)" }
    val dateOperator = if (recent) ">=" else "<"
    return runner.run(
      sql = """
        SELECT person_id, MAX(position_gps_date) AS latest_position_gps_date
        FROM ${properties.athena.mdssDatabase}.position
        WHERE person_id IN ($placeholders)
          AND position_gps_date $dateOperator TIMESTAMP '$cutoff 00:00:00'
        GROUP BY person_id
      """.trimIndent(),
      database = properties.athena.mdssDatabase,
      skipHeaderRow = true,
      mapper = { cols ->
        val personId = requireNotNull(cols.firstOrNull()?.varCharValue())
        val latestPositionGpsDate = cols.getOrNull(1)?.varCharValue()?.trim()?.takeIf(String::isNotEmpty)
          ?.let { LocalDateTime.parse(it, DateTimeConstants.ATHENA_TIMESTAMP).toInstant(ZoneOffset.UTC) }
        personId to latestPositionGpsDate
      },
      params = personIds,
    ).toMap()
  }

  private fun buildTopMatchingPeopleSql(personsQueryCriteria: PeopleQueryCriteria): SqlAndParams {
    val builder = WhereBuilder()
    builder.addAnyEq(
      *identifierCriteria(personsQueryCriteria).toTypedArray(),
      inColumn = "c.order_id",
      inValues = personsQueryCriteria.orderIds,
    )

    val sql = """
    WITH matching_records AS (
      SELECT c.*
      FROM ${properties.athena.mdssDatabase}.caseload c
      ${builder.where}
      AND c.mdss_person_id IS NOT NULL
    )
    SELECT
      c.mdss_person_id AS person_id,
      c.unique_device_wearer_id AS consumer_id,
      CONCAT_WS(' ', c.first_name, c.last_name) AS person_name,
      c.nomis_id AS u_id_nomis,
      c.pnc_id AS u_id_pnc,
      c.delius_id AS u_delius_id,
      CAST(NULL AS VARCHAR) AS u_home_office_reference,
      CAST(NULL AS VARCHAR) AS cepr,
      CAST(NULL AS VARCHAR) AS u_prison_number,
      c.date_of_birth AS u_dob,
      c.postcode AS postcode,
      c.city_or_town AS city,
      c.house_number_and_street_name AS street,
      c.order_id AS order_id,
      CAST(NULL AS TIMESTAMP) AS latest_position_gps_date,
      c.responsible_organisation AS responsible_organisation,
      c.enforceable_condition AS enforceable_condition,
      c.order_start_date AS order_start_date,
      c.order_end_date AS order_end_date,
      c.grouped_date AS grouped_date,
      c.is_monitored AS is_monitored
    FROM matching_records c
    WHERE c.grouped_date = (SELECT max(grouped_date) FROM matching_records)
    ORDER BY
      CASE WHEN c.is_monitored = TRUE THEN 0 ELSE 1 END,
      c.is_monitored DESC NULLS LAST
    """.trimIndent()

    return SqlAndParams(sql, builder.params)
  }

  data class SqlAndParams(val sql: String, val params: List<String>)

  private fun buildPersonSearchSql(personsQueryCriteria: PeopleQueryCriteria): SqlAndParams {
    val builder = WhereBuilder()

    builder.addAnyEq(
      *identifierCriteria(personsQueryCriteria).toTypedArray(),
      inColumn = "c.order_id",
      inValues = personsQueryCriteria.orderIds,
    )

    val sql = """
    WITH matching_records AS (
      SELECT c.*
      FROM ${properties.athena.mdssDatabase}.caseload c
      ${builder.where}
      AND c.mdss_person_id IS NOT NULL
    ),
    matching_caseload AS (
      SELECT c.*
      FROM matching_records c
      WHERE c.grouped_date = (SELECT max(grouped_date) FROM matching_records)
    ),
    matching_people AS (
      SELECT DISTINCT mdss_person_id
      FROM matching_caseload
    ),
    latest_positions AS (
      SELECT
        p.person_id,
        max(p.position_gps_date) AS latest_position_gps_date
      FROM ${properties.athena.mdssDatabase}.position p
      INNER JOIN matching_people m ON p.person_id = m.mdss_person_id
      GROUP BY p.person_id
    )
    SELECT
      c.mdss_person_id AS person_id,
      c.unique_device_wearer_id AS consumer_id,
      CONCAT_WS(' ', c.first_name, c.last_name) AS person_name,
      c.nomis_id AS u_id_nomis,
      c.pnc_id AS u_id_pnc,
      c.delius_id AS u_delius_id,
      CAST(NULL AS VARCHAR) AS u_home_office_reference,
      CAST(NULL AS VARCHAR) AS cepr,
      CAST(NULL AS VARCHAR) AS u_prison_number,
      c.date_of_birth AS u_dob,
      c.postcode AS postcode,
      c.city_or_town AS city,
      c.house_number_and_street_name AS street,
      c.order_id AS order_id,
      lp.latest_position_gps_date,
      c.responsible_organisation AS responsible_organisation,
      c.enforceable_condition AS enforceable_condition,
      c.order_start_date AS order_start_date,
      c.order_end_date AS order_end_date,
      c.grouped_date AS grouped_date,
      c.is_monitored AS is_monitored
    FROM matching_caseload c
    LEFT JOIN latest_positions lp ON lp.person_id = c.mdss_person_id
    ORDER BY
      latest_position_gps_date DESC NULLS LAST,
      CASE WHEN c.is_monitored = TRUE THEN 0 ELSE 1 END,
      c.is_monitored DESC NULLS LAST
    """.trimIndent()

    return SqlAndParams(sql, builder.params)
  }

  private fun identifierCriteria(personsQueryCriteria: PeopleQueryCriteria): List<Pair<String, String?>> = listOf(
    listOf("c.nomis_id" to personsQueryCriteria.nomisId),
    pncIdVariations(personsQueryCriteria.pncId).map { "c.pnc_id" to it },
    listOf("c.delius_id" to personsQueryCriteria.deliusId),
  ).flatten()

  private fun pncIdVariations(pncId: String?): List<String> {
    val trimmedPncId = pncId
      ?.trim()
      ?.takeIf(String::isNotEmpty)
      ?: return emptyList()

    val match = PNC_ID_WITH_SLASH_REGEX.matchEntire(trimmedPncId)
      ?: return listOf(trimmedPncId)

    val year = match.groupValues[1]
    val numberAndSuffix = match.groupValues[2]
    val trimmedNumberAndSuffix = trimLeadingZeroesFromPncNumber(numberAndSuffix)
    val alternateYear = if (year.length == 2) {
      centuryPrefix(year) + year
    } else {
      year.takeLast(2)
    }

    return listOf(
      "$year/$numberAndSuffix",
      "$year$numberAndSuffix",
      "$alternateYear/$numberAndSuffix",
      "$alternateYear$numberAndSuffix",
      "$year/$trimmedNumberAndSuffix",
      "$alternateYear/$trimmedNumberAndSuffix",
    ).distinct()
  }

  private fun trimLeadingZeroesFromPncNumber(numberAndSuffix: String): String {
    val number = numberAndSuffix.takeWhile(Char::isDigit)
    val suffix = numberAndSuffix.drop(number.length)
    return number.trimStart('0').ifEmpty { "0" } + suffix
  }

  private fun centuryPrefix(twoDigitYear: String): String = if (twoDigitYear.toInt() >= 50) "19" else "20"

  private class WhereBuilder {
    val where = StringBuilder("WHERE 1=1\n")
    val params = mutableListOf<String>()

    fun addEq(column: String, raw: String?) {
      raw?.trim()
        ?.takeIf(String::isNotEmpty)
        ?.let {
          where.append("  AND $column = CAST(? AS VARCHAR)\n")
          params += it
        }
    }

    fun addAnyEq(
      vararg criteria: Pair<String, String?>,
      inColumn: String,
      inValues: List<String>?,
    ) {
      val cleanedCriteria = criteria
        .mapNotNull { (column, raw) ->
          raw?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { column to it }
        }
      val cleanedInValues = inValues
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        .orEmpty()

      if (cleanedCriteria.isEmpty() && cleanedInValues.isEmpty()) return

      val conditions = cleanedCriteria
        .map { (column) -> "UPPER($column) = UPPER(CAST(? AS VARCHAR))" }
        .toMutableList()

      if (cleanedInValues.isNotEmpty()) {
        val placeholders = cleanedInValues.joinToString(", ") { "UPPER(CAST(? AS VARCHAR))" }
        conditions += "UPPER($inColumn) IN ($placeholders)"
      }

      where.append("  AND (${conditions.joinToString(" OR ")})\n")
      params += cleanedCriteria.map { (_, value) -> value }
      params += cleanedInValues
    }

    fun addIn(column: String, values: List<String>?) {
      val cleanedValues = values
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        .orEmpty()

      if (cleanedValues.isEmpty()) return

      val placeholders = cleanedValues.joinToString(", ") { "CAST(? AS VARCHAR)" }

      where.append("  AND $column IN ($placeholders)\n")
      params += cleanedValues
    }
  }

  override fun findByPersonById(personId: String): Person? {
    val personId = validatePersonId(personId)
    val built = buildPersonByIdSql(personId)
    return runner.run(
      sql = built.sql,
      database = properties.athena.mdssDatabase, // root table mdss
      skipHeaderRow = true,
      mapper = ::mapRow,
      params = built.params,
    ).firstOrNull()
  }

  override fun findEmPersonDetails(personId: String): EmPersonDetails? {
    val validatedPersonId = validatePersonId(personId)
    val sql = """
      SELECT
        c.first_name,
        c.last_name,
        c.date_of_birth,
        c.postcode
      FROM ${properties.athena.mdssDatabase}.caseload c
      WHERE c.mdss_person_id = CAST(? AS BIGINT)
      ORDER BY c.grouped_date DESC
      LIMIT 1
    """.trimIndent()

    return runner.run(
      sql = sql,
      database = properties.athena.mdssDatabase,
      skipHeaderRow = true,
      mapper = ::mapEmPersonDetails,
      params = listOf(validatedPersonId.trim()),
    ).firstOrNull()
  }

  private fun validatePersonId(personId: String): String = personId.takeIf { it.isNotBlank() }
    ?: throw IllegalArgumentException("The personId provided ($personId) must be a numeric personId")

  private fun buildPersonByIdSql(personId: String): SqlAndParams {
    val sql = """
    SELECT
      c.mdss_person_id AS person_id,
      c.unique_device_wearer_id AS consumer_id,
      CONCAT_WS(' ', c.first_name, c.last_name) AS person_name,
      c.nomis_id AS u_id_nomis,
      c.pnc_id AS u_id_pnc,
      c.delius_id AS u_delius_id,
      CAST(NULL AS VARCHAR) AS u_home_office_reference,
      CAST(NULL AS VARCHAR) AS cepr,
      CAST(NULL AS VARCHAR) AS u_prison_number,
      c.date_of_birth AS u_dob,
      c.postcode AS postcode,
      c.city_or_town AS city,
      c.house_number_and_street_name AS street,
      c.order_id AS order_id
    FROM ${properties.athena.mdssDatabase}.caseload c
    WHERE c.mdss_person_id = CAST(? AS BIGINT)
    LIMIT 1
    """.trimIndent()

    return SqlAndParams(sql, listOf(personId.trim()))
  }

  override fun findByPersonalDetails(criteria: PersonalDetailsSearchCriteria): List<Person> {
    val built = buildPersonalDetailsSearchSql(criteria)

    return runner.run(
      sql = built.sql,
      database = properties.athena.mdssDatabase,
      skipHeaderRow = true,
      mapper = ::mapRow,
      params = built.params,
    )
  }

  private fun buildPersonalDetailsSearchSql(criteria: PersonalDetailsSearchCriteria): SqlAndParams {
    val dateOfBirthCondition = if (criteria.dateOfBirth != null) {
      "AND c.date_of_birth = CAST(? AS DATE)"
    } else {
      ""
    }
    val postcode = criteria.postcode?.trim()?.takeIf(String::isNotEmpty)
    val postcodeCondition = if (postcode != null) {
      "AND LOWER(c.postcode) = LOWER(CAST(? AS VARCHAR))"
    } else {
      ""
    }
    val sql = """
    SELECT
      c.mdss_person_id AS person_id,
      c.unique_device_wearer_id AS consumer_id,
      CONCAT_WS(' ', c.first_name, c.last_name) AS person_name,
      c.nomis_id AS u_id_nomis,
      c.pnc_id AS u_id_pnc,
      c.delius_id AS u_delius_id,
      CAST(NULL AS VARCHAR) AS u_home_office_reference,
      CAST(NULL AS VARCHAR) AS cepr,
      CAST(NULL AS VARCHAR) AS u_prison_number,
      c.date_of_birth AS u_dob,
      c.postcode AS postcode,
      c.city_or_town AS city,
      c.house_number_and_street_name AS street,
      c.order_id AS order_id,
      (
        SELECT max(p.position_gps_date)
        FROM ${properties.athena.mdssDatabase}.position p
        WHERE p.person_id = c.mdss_person_id
      ) AS latest_position_gps_date,
      c.responsible_organisation AS responsible_organisation,
      c.enforceable_condition AS enforceable_condition,
      c.order_start_date AS order_start_date,
      c.order_end_date AS order_end_date
    FROM ${properties.athena.mdssDatabase}.caseload c
    WHERE c.grouped_date = (
      SELECT MAX(grouped_date)
      FROM ${properties.athena.mdssDatabase}.caseload
    )
      AND LOWER(c.first_name) LIKE LOWER(CAST(? AS VARCHAR))
      AND LOWER(c.last_name) LIKE LOWER(CAST(? AS VARCHAR))
      $dateOfBirthCondition
      $postcodeCondition
      AND c.mdss_person_id IS NOT NULL
    ORDER BY c.grouped_date DESC
    LIMIT ${properties.athena.rowLimit}
    """.trimIndent()

    return SqlAndParams(
      sql,
      buildList {
        add("%${criteria.forename.trim()}%")
        add("%${criteria.surname.trim()}%")
        criteria.dateOfBirth?.let { add("'$it'") }
        postcode?.let(::add)
      },
    )
  }

  private fun mapRow(cols: List<Datum>): Person {
    fun v(i: Int): String? = cols.getOrNull(i)?.varCharValue()

    fun date(i: Int): LocalDate? = v(i)?.trim()?.takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) } // expects YYYY-MM-DD

    fun timestamp(i: Int): Instant? = v(i)
      ?.trim()
      ?.takeIf(String::isNotEmpty)
      ?.let { LocalDateTime.parse(it, DateTimeConstants.ATHENA_TIMESTAMP).toInstant(ZoneOffset.UTC) }

    // Helper specifically for mandatory IDs
    fun requiredId(i: Int, fieldName: String): String = v(i)
      ?.takeIf { it.isNotBlank() }
      ?: throw DataIntegrityException("$fieldName is missing or empty at index $i")

    return Person(
      personId = requiredId(COL_PERSON_ID, "person_id"),
      consumerId = v(COL_CONSUMER_ID),
      personName = v(COL_PERSON_NAME),
      nomisId = v(COL_NOMIS_ID),
      pncId = v(COL_PNC_ID),
      deliusId = v(COL_DELIUS_ID),
      horId = v(COL_HO_ID),
      ceprId = v(COL_CEP_ID),
      prisonId = v(COL_PRISON_ID),
      dob = date(COL_DOB),
      postCode = v(COL_POSTCODE),
      city = v(COL_CITY),
      street = v(COL_STREET),
      orderId = v(COL_ORDER_ID),
      positionData = if (cols.size > COL_LATEST_POSITION_GPS_DATE) {
        val latestPositionGpsDate = timestamp(COL_LATEST_POSITION_GPS_DATE)
        PositionData(
          hasPositionData = latestPositionGpsDate != null,
          latestPositionGpsDate = latestPositionGpsDate,
        )
      } else {
        null
      },
      responsibleOrganisation = v(COL_RESPONSIBLE_ORGANISATION),
      enforceableCondition = v(COL_ENFORCEABLE_CONDITION),
      orderStartDate = timestamp(COL_ORDER_START_DATE),
      orderEndDate = timestamp(COL_ORDER_END_DATE),
      groupedDate = timestamp(COL_GROUPED_DATE),
      isMonitored = v(COL_IS_MONITORED).toBoolean(),
    )
  }

  private fun mapEmPersonDetails(cols: List<Datum>): EmPersonDetails {
    fun value(index: Int): String? = cols.getOrNull(index)
      ?.varCharValue()
      ?.trim()
      ?.takeIf(String::isNotEmpty)

    return EmPersonDetails(
      forename = value(0),
      surname = value(1),
      dateOfBirth = value(2)?.let(LocalDate::parse),
      postcode = value(3),
    )
  }

  companion object {
    private val PNC_ID_WITH_SLASH_REGEX = Regex("""^(\d{2}|\d{4})/([0-9]+[A-Za-z]?)$""")
    private const val COL_PERSON_ID = 0
    private const val COL_CONSUMER_ID = 1
    private const val COL_PERSON_NAME = 2
    private const val COL_NOMIS_ID = 3
    private const val COL_PNC_ID = 4
    private const val COL_DELIUS_ID = 5
    private const val COL_HO_ID = 6
    private const val COL_CEP_ID = 7
    private const val COL_PRISON_ID = 8
    private const val COL_DOB = 9
    private const val COL_POSTCODE = 10
    private const val COL_CITY = 11
    private const val COL_STREET = 12
    private const val COL_ORDER_ID = 13
    private const val COL_LATEST_POSITION_GPS_DATE = 14
    private const val COL_RESPONSIBLE_ORGANISATION = 15
    private const val COL_ENFORCEABLE_CONDITION = 16
    private const val COL_ORDER_START_DATE = 17
    private const val COL_ORDER_END_DATE = 18
    private const val COL_GROUPED_DATE = 19
    private const val COL_IS_MONITORED = 20
  }
}
