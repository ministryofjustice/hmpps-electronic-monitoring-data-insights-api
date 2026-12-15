package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.repository.athena

import mu.KotlinLogging
import org.springframework.stereotype.Repository
import software.amazon.awssdk.services.athena.model.Datum
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.athena.AthenaQueryRunner
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.athena.AwsProperties
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception.DataIntegrityException
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.jpa.Constants
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.util.DateTimeConstants
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.validation.toLocationId
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.validation.toPersonId
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.Location
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.location.model.PagedLocations
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

private val log = KotlinLogging.logger {}

@Repository
class AthenaLocationRepository(
  private val runner: AthenaQueryRunner,
  private val properties: AwsProperties,
) : LocationRepository {

  override fun findByPersonIdAndGpsDateBetweenOrderByGpsDateAsc(
    personId: String,
    from: Instant,
    to: Instant,
  ): PagedLocations {
    log.debug("using Athena properties: {}", properties)
    log.debug("Finding locations for personId={}, from={}, to={}", personId, from, to)

    val person = personId.toPersonId()
    val sql = buildTimeSpanSql()

    val allLocations = mutableListOf<Location>()
    var latestPositionGpsDate: Instant? = null
    var cursor: String? = null
    var callCount = 0

    val totalStart = System.nanoTime()

    do {
      val callStart = System.nanoTime()

      val result = runner.fetchPaged(
        sql = sql,
        database = properties.athena.mdssDatabase,
        cursor = cursor,
        pageSize = properties.athena.rowLimit,
        mapper = { cols ->
          SearchRow(
            location = if (cols[COL_GPS_DATE].varCharValue() == null) null else mapRow(cols),
            latestPositionGpsDate = parseTimestamp(cols[COL_LATEST_POSITION_GPS_DATE].varCharValue()),
          )
        },
        params = listOf(person.toString(), from.toString(), to.toString()),
      )

      val callDurationMs = (System.nanoTime() - callStart) / 1_000_000

      callCount++

      for (row in result.items) {
        row.location?.let(allLocations::add)
        latestPositionGpsDate = row.latestPositionGpsDate
      }
      cursor = result.nextToken

      log.debug(
        "Call #{} took {} ms, records={}, nextToken={}",
        callCount,
        callDurationMs,
        result.items.size,
        cursor,
      )
    } while (cursor != null)

    val totalDurationMs = (System.nanoTime() - totalStart) / 1_000_000
    val totalRecords = allLocations.size

    log.debug(
      "Completed pagination: totalCalls={}, totalRecords={}, totalTime={} ms",
      callCount,
      totalRecords,
      totalDurationMs,
    )

    return PagedLocations(
      locations = allLocations,
      nextToken = null,
      latestPositionGpsDate = latestPositionGpsDate,
    )
  }
  override fun findByPersonIdAndPositionId(personId: String, positionId: String): List<Location> {
    val personId = personId.toPersonId()
    val positionId = positionId.toLocationId()
    val sql = buildLocationIdSql()
    return runner.run(sql, properties.athena.mdssDatabase, skipHeaderRow = true, mapper = ::mapRow, params = listOf(personId.toString(), positionId.toString()))
  }

  override fun findLatestGpsDate(personId: String): Instant? = runner.run(
    sql = """
      SELECT MAX(position_gps_date) AS latest_position_gps_date
      FROM position
      WHERE person_id = CAST(? AS BIGINT)
    """.trimIndent(),
    database = properties.athena.mdssDatabase,
    skipHeaderRow = true,
    mapper = { cols -> parseTimestamp(cols.firstOrNull()?.varCharValue()) },
    params = listOf(personId.toPersonId().toString()),
  ).firstOrNull()

  override fun findRecordsSince(lastWatermark: String): List<Location> {
    val sql = """
      SELECT position_id, device_id, position_gps_date,
             position_speed, position_satellite, position_direction, position_precision, position_lbs, position_hdop,
             position_geometry, position_latitude, position_longitude
      FROM position
      WHERE position_gps_date > CAST(? AS TIMESTAMP)
      ORDER BY position_gps_date
    """.trimIndent()

    return runner.run(sql, properties.athena.mdssDatabase, skipHeaderRow = true, mapper = ::mapRow, params = listOf(lastWatermark))
  }

  private fun buildTimeSpanSql(): String =
    """
    WITH params AS (
      SELECT
        CAST(? AS BIGINT) AS person_id,
        from_iso8601_timestamp(?) AS start_window,
        from_iso8601_timestamp(?) AS end_window
    ),
    latest_order AS (
      SELECT c.order_start_date, c.order_end_date
      FROM caseload c
      JOIN params p ON c.mdss_person_id = p.person_id
      WHERE c.enforceable_condition IN (${Constants.ENFORCEABLE_CONDITIONS_SQL})
      ORDER BY c.grouped_date DESC
      LIMIT 1
    ),
    latest_position AS (
      SELECT max(pos.position_gps_date) AS latest_position_gps_date
      FROM position pos
      JOIN params p ON pos.person_id = p.person_id
    ),
    positions AS (
      SELECT pos.position_id, pos.device_id, pos.position_gps_date,
             pos.position_speed, pos.position_satellite, pos.position_direction, pos.position_precision, pos.position_lbs, pos.position_hdop,
             pos.position_geometry, pos.position_latitude, pos.position_longitude
      FROM position pos
      JOIN params p ON pos.person_id = p.person_id
      CROSS JOIN latest_order lo
      WHERE pos.position_gps_date BETWEEN lo.order_start_date AND lo.order_end_date
        AND pos.position_gps_date BETWEEN p.start_window AND p.end_window
    )
    SELECT pos.*, lp.latest_position_gps_date
    FROM latest_position lp
    LEFT JOIN positions pos ON TRUE
    ORDER BY pos.position_gps_date
    """.trimIndent()

  private fun buildLocationIdSql(): String =
    """
      SELECT position_id, device_id, position_gps_date,
             position_speed, position_satellite, position_direction, position_precision, position_lbs, position_hdop,
             position_geometry, position_latitude, position_longitude
      FROM position
      WHERE person_id = CAST(? AS BIGINT)
        AND position_id = CAST(? AS BIGINT)
      ORDER BY position_gps_date      
    """.trimIndent()

  private fun mapRow(cols: List<Datum>): Location {
    fun v(i: Int): String? = cols.getOrNull(i)?.varCharValue()

    // Helper to handle required numeric fields with clear context
    fun requiredInt(i: Int, fieldName: String): Int = v(i)?.toIntOrNull() ?: throw DataIntegrityException("$fieldName is missing or invalid at index $i")

    fun requiredLong(i: Int, fieldName: String): Long = v(i)?.toLongOrNull()
      ?: throw DataIntegrityException("$fieldName is missing or invalid at index $i")

    return Location(
      positionId = requiredLong(COL_POSITION_ID, "position_id"),
      deviceId = requiredInt(COL_DEVICE_ID, "device_id"),
      gpsDate = parseTimestamp(v(COL_GPS_DATE)),
      speed = v(COL_POSITION_SPEED)?.toIntOrNull(),
      satellite = v(COL_POSITION_SATELLITE)?.toIntOrNull(),
      direction = v(COL_POSITION_DIRECTION)?.toIntOrNull(),
      precision = v(COL_POSITION_PRECISION)?.toIntOrNull(),
      lbs = v(COL_POSITION_LBS)?.toIntOrNull(),
      hdop = v(COL_POSITION_HDOP)?.toIntOrNull(),
      geometry = v(COL_POSITION_GEOMETRY),
      latitude = v(COL_POSITION_LATITUDE)?.toDoubleOrNull(),
      longitude = v(COL_POSITION_LONGITUDE)?.toDoubleOrNull(),
    )
  }

  private fun parseTimestamp(value: String?): Instant? = value
    ?.takeIf { it.isNotBlank() }
    ?.let { LocalDateTime.parse(it, DateTimeConstants.ATHENA_TIMESTAMP).toInstant(ZoneOffset.UTC) }

  private data class SearchRow(val location: Location?, val latestPositionGpsDate: Instant?)

  companion object {
    private const val COL_POSITION_ID = 0
    private const val COL_DEVICE_ID = 1
    private const val COL_GPS_DATE = 2
    private const val COL_POSITION_SPEED = 3
    private const val COL_POSITION_SATELLITE = 4
    private const val COL_POSITION_DIRECTION = 5
    private const val COL_POSITION_PRECISION = 6
    private const val COL_POSITION_LBS = 7
    private const val COL_POSITION_HDOP = 8
    private const val COL_POSITION_GEOMETRY = 9
    private const val COL_POSITION_LATITUDE = 10
    private const val COL_POSITION_LONGITUDE = 11
    private const val COL_LATEST_POSITION_GPS_DATE = 12
  }
}
