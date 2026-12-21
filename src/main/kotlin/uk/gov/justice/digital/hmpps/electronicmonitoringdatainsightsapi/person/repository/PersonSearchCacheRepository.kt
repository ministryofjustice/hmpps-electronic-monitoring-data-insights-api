package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.entity.PersonSearchCacheEntity
import java.time.Instant

private const val PERSON_SEARCH_LOCK_KEY = 1273  // because this is the jira ticket number \\_O_//

@Repository
interface PersonSearchCacheRepository : JpaRepository<PersonSearchCacheEntity, String> {
  @Query(
    value = "SELECT pg_try_advisory_xact_lock($PERSON_SEARCH_LOCK_KEY, hashtext(:crn))",
    nativeQuery = true,
  )
  fun tryLockSearch(@Param("crn") crn: String): Boolean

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
