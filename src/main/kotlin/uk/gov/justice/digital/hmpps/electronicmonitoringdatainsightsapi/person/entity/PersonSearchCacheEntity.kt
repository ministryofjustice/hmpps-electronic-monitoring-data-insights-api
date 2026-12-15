package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.entity

import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant

@Entity
@Table(name = "person_search_cache")
class PersonSearchCacheEntity(
  @Id
  val crn: String,
  val personId: String?,
  val cachedAt: Instant,
  @JdbcTypeCode(SqlTypes.JSON)
  val candidates: String?,
)
