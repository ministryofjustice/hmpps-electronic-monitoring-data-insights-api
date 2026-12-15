package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.repository

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.timelineevents.entity.TimelineEventEntity
import java.time.Instant
import java.util.UUID

@Repository
interface TimelineEventsRepository : JpaRepository<TimelineEventEntity, UUID> {

  @Query(
    """
      SELECT DISTINCT TRIM(area.region) AS region
      FROM timeline_events
      CROSS JOIN LATERAL unnest(string_to_array(crn_probation_areas, ',')) AS area(region)
      WHERE occurred_at >= :from
        AND occurred_at < :to
        AND user_name NOT IN ('AUTH_ADM', 'SYS')
        AND event_type IN ('SEARCH_PERSON_BY_ID', 'VIEW_PERSON_LOCATIONS')
        AND TRIM(area.region) <> ''
      ORDER BY region
    """,
    nativeQuery = true,
  )
  fun getStatisticsRegions(from: Instant, to: Instant): List<String>

  @Query(
    """
      SELECT COALESCE(TRIM(area.region), 'TOTAL') AS region,
             COUNT(DISTINCT user_name) AS adoption
      FROM timeline_events
      CROSS JOIN LATERAL unnest(string_to_array(crn_probation_areas, ',')) AS area(region)
      WHERE occurred_at >= :from
        AND occurred_at < :to
        AND TRIM(area.region) IN (:regions)
        AND user_name NOT IN ('AUTH_ADM', 'SYS')
        AND event_type IN ('SEARCH_PERSON_BY_ID', 'VIEW_PERSON_LOCATIONS')
      GROUP BY ROLLUP(TRIM(area.region))
      ORDER BY CASE WHEN TRIM(area.region) IS NULL THEN 1 ELSE 0 END,
               adoption DESC
    """,
    nativeQuery = true,
  )
  fun getAdoption(from: Instant, to: Instant, regions: List<String>): List<RegionalAdoption>

  @Query(
    """
      WITH filtered_events AS (
        SELECT *
        FROM timeline_events
        WHERE occurred_at >= :from
          AND occurred_at < :to
          AND user_name NOT IN ('AUTH_ADM', 'SYS')
          AND event_type IN ('SEARCH_PERSON_BY_ID', 'VIEW_PERSON_LOCATIONS')
          AND (CAST(:region AS text) IS NULL OR EXISTS (
            SELECT 1 FROM unnest(string_to_array(crn_probation_areas, ',')) AS area(region)
            WHERE TRIM(area.region) = :region
          ))
      ),
      page_views AS (
        SELECT occurred_at,
               crn_probation_areas,
               user_name,
               crn,
               LEAD(occurred_at) OVER (
                 PARTITION BY user_name
                 ORDER BY occurred_at, id
               ) AS next_occurred_at,
               LEAD(crn) OVER (
                 PARTITION BY user_name
                 ORDER BY occurred_at, id
               ) AS next_crn
        FROM timeline_events
        WHERE user_name NOT IN ('AUTH_ADM', 'SYS')
        AND event_type IN ('SEARCH_PERSON_BY_ID', 'VIEW_PERSON_LOCATIONS')
      ),
      dwell_times AS (
        SELECT occurred_at,
               crn_probation_areas,
               user_name,
               crn,
               next_crn,
               next_occurred_at,
               EXTRACT(EPOCH FROM (next_occurred_at - occurred_at)) AS duration_seconds
        FROM page_views
        WHERE next_occurred_at IS NOT NULL
      )
      SELECT COUNT(DISTINCT user_name) AS users,
             COUNT(*) AS searches,
             COUNT(DISTINCT crn) AS pops,
             AVG(duration_ms) AS "averageLoadDurationMs",
             AVG(CASE
                   WHEN event_type = 'SEARCH_PERSON_BY_ID' THEN duration_ms
                 END) AS "averagePersonLoadDurationMs",
             AVG(CASE
                   WHEN event_type = 'VIEW_PERSON_LOCATIONS' THEN duration_ms
                 END) AS "averageLocationLoadDurationMs",
             MAX(duration_ms) AS "maximumDurationMs",
             (
               SELECT ROUND(AVG(duration_seconds))
               FROM dwell_times
               WHERE duration_seconds > 0
                 AND duration_seconds <= 1200
                 AND occurred_at >= :from
                 AND occurred_at < :to
                 AND (CAST(:region AS text) IS NULL OR EXISTS (
                   SELECT 1 FROM unnest(string_to_array(crn_probation_areas, ',')) AS area(region)
                   WHERE TRIM(area.region) = :region
                 ))
             ) AS "averageTimeSpentSeconds"
      FROM filtered_events
    """,
    nativeQuery = true,
  )
  fun getStatistics(from: Instant, to: Instant, region: String? = null): TimelineEventStatistics
}

interface TimelineEventStatistics {
  val users: Long
  val searches: Long
  val pops: Long
  val averageLoadDurationMs: Double?
  val averagePersonLoadDurationMs: Double?
  val averageLocationLoadDurationMs: Double?
  val maximumDurationMs: Long?
  val averageTimeSpentSeconds: Double?
}

interface RegionalAdoption {
  val region: String
  val adoption: Long
}
