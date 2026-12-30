package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.client.probationintegration

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import mu.KotlinLogging
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.bodyToMono
import reactor.core.publisher.Mono
import java.time.Duration

private val log = KotlinLogging.logger {}

@Component
class ProbationIntegrationApiClient(
  @param:Qualifier("probationIntegrationApiWebClient")
  private val probationIntegrationApiWebClient: WebClient,
  @param:Value("\${probation-integration.user-teams-cache.ttl:10m}")
  private val userTeamsTtl: Duration = Duration.ofMinutes(10),
  @param:Value("\${probation-integration.user-teams-cache.stale-ttl:24h}")
  userTeamsStaleTtl: Duration = Duration.ofHours(24),
) {

  private data class CachedTeams(val value: TeamsResponse, val fetchedAtNanos: Long)

  // Entries outlive the fresh TTL so they can be served as a fallback when the upstream call fails.
  private val userTeamsCache: Cache<String, CachedTeams> = Caffeine.newBuilder()
    .expireAfterWrite(userTeamsStaleTtl)
    .maximumSize(10_000)
    .build()

  fun getUserTeams(username: String): TeamsResponse {
    val cached = userTeamsCache.getIfPresent(username)
    if (cached != null && System.nanoTime() - cached.fetchedAtNanos < userTeamsTtl.toNanos()) {
      return cached.value
    }
    return try {
      fetchUserTeams(username).also {
        userTeamsCache.put(username, CachedTeams(it, System.nanoTime()))
      }
    } catch (exception: ProbationIntegrationApiException) {
      if (cached == null) throw exception
      log.warn(exception) { "Failed to refresh teams for user $username, using last known value" }
      cached.value
    }
  }

  private fun fetchUserTeams(username: String): TeamsResponse = probationIntegrationApiWebClient
    .get()
    .uri("/user/{username}/teams", username)
    .retrieve()
    .bodyToMono<TeamsResponse>()
    .onErrorResume {
      Mono.error(ProbationIntegrationApiException("Error getting teams for user $username", it))
    }
    .block()!!
}
