package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.entity.PersonSearchCacheEntity
import java.time.Instant
import java.util.UUID

@Repository
interface PersonSearchCacheRepository : JpaRepository<PersonSearchCacheEntity, String> {
  @Transactional
  @Modifying
  @Query(
    value = """
      INSERT INTO person_search_lease (crn, owner, expires_at)
      VALUES (:crn, :owner, clock_timestamp() + INTERVAL '30 seconds')
      ON CONFLICT (crn) DO UPDATE
      SET owner = EXCLUDED.owner, expires_at = clock_timestamp() + INTERVAL '30 seconds'
      WHERE person_search_lease.expires_at <= clock_timestamp()
    """,
    nativeQuery = true,
  )
  fun tryAcquireLease(@Param("crn") crn: String, @Param("owner") owner: UUID): Int

  @Transactional
  @Modifying
  @Query(
    value = """
      UPDATE person_search_lease
      SET expires_at = clock_timestamp() + INTERVAL '30 seconds'
      WHERE crn = :crn AND owner = :owner AND expires_at > clock_timestamp()
    """,
    nativeQuery = true,
  )
  fun renewLease(@Param("crn") crn: String, @Param("owner") owner: UUID): Int

  @Transactional
  @Modifying
  @Query(value = "DELETE FROM person_search_lease WHERE crn = :crn AND owner = :owner", nativeQuery = true)
  fun releaseLease(@Param("crn") crn: String, @Param("owner") owner: UUID)

  @Transactional
  @Modifying
  @Query(value = "DELETE FROM person_search_lease WHERE expires_at <= clock_timestamp()", nativeQuery = true)
  fun deleteExpiredLeases()

  @Query("SELECT c.candidates FROM PersonSearchCacheEntity c WHERE c.crn = :crn AND c.cachedAt >= :cutoff AND c.personId IS NOT NULL")
  fun findCandidates(@Param("crn") crn: String, @Param("cutoff") cutoff: Instant): String?

  // A confirmed no-match stores an empty candidate list and no person ID.
  // Manual invalidation clears the candidate list entirely.
  @Query(
    """
      SELECT COUNT(c) > 0 FROM PersonSearchCacheEntity c
      WHERE c.crn = :crn AND c.candidates IS NOT NULL
        AND (c.personId IS NULL OR (c.personId IS NOT NULL AND c.cachedAt >= :cutoff))
    """,
  )
  fun hasConfirmedNoMatchOrFreshMatch(@Param("crn") crn: String, @Param("cutoff") cutoff: Instant): Boolean

  @Transactional
  @Modifying
  @Query(
    value = """
      INSERT INTO person_search_cache (crn, person_id, cached_at, candidates)
      VALUES (:crn, :personId, :cachedAt, CAST(:candidates AS jsonb))
      ON CONFLICT (crn) DO UPDATE
      SET person_id = EXCLUDED.person_id, cached_at = EXCLUDED.cached_at, candidates = EXCLUDED.candidates
      WHERE person_search_cache.cached_at < EXCLUDED.cached_at
    """,
    nativeQuery = true,
  )
  fun upsert(
    @Param("crn") crn: String,
    @Param("personId") personId: String?,
    @Param("cachedAt") cachedAt: Instant,
    @Param("candidates") candidates: String,
  ): Int

  // Keep the invalidation timestamp so an older in-flight lookup cannot restore the match.
  @Transactional
  @Modifying
  @Query(
    value = """
      INSERT INTO person_search_cache (crn, cached_at)
      VALUES (:crn, :invalidatedAt)
      ON CONFLICT (crn) DO UPDATE
      SET person_id = NULL, cached_at = GREATEST(person_search_cache.cached_at, EXCLUDED.cached_at), candidates = NULL
    """,
    nativeQuery = true,
  )
  fun invalidate(@Param("crn") crn: String, @Param("invalidatedAt") invalidatedAt: Instant)

  @Transactional
  @Modifying
  @Query("DELETE FROM PersonSearchCacheEntity c WHERE c.cachedAt < :cutoff AND (c.personId IS NOT NULL OR c.candidates IS NULL)")
  fun deleteExpired(@Param("cutoff") cutoff: Instant)
}
