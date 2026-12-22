package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.reactive.server.WebTestClient
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.EDIT_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.MI_DATA_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.wiremock.AwsApiExtension
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.wiremock.AwsApiExtension.Companion.awsMockServer
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.wiremock.HmppsAuthApiExtension
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.integration.wiremock.HmppsAuthApiExtension.Companion.hmppsAuth
import uk.gov.justice.hmpps.test.kotlin.auth.JwtAuthorisationHelper

@ExtendWith(HmppsAuthApiExtension::class, AwsApiExtension::class)
@SpringBootTest(webEnvironment = RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureWebTestClient(timeout = "PT15M")
@Import(PostgresTestConfig::class)
abstract class IntegrationTestBase {

  @Autowired
  protected lateinit var webTestClient: WebTestClient

  @Autowired
  protected lateinit var jwtAuthHelper: JwtAuthorisationHelper

  @BeforeEach
  fun setupBase() {
    awsMockServer.stubStsAssumeRole()
  }

  @AfterEach
  fun teardown() {
    awsMockServer.resetAll()
  }

  internal fun setAuthorisation(
    username: String? = "AUTH_ADM",
    roles: List<String> = listOf(EDIT_ROLE),
    scopes: List<String> = listOf("read"),
  ): (HttpHeaders) -> Unit = jwtAuthHelper.setAuthorisationHeader(username = username, scope = scopes, roles = roles)

  internal fun setMiAuthorisation(
    username: String? = "AUTH_ADM",
  ): (HttpHeaders) -> Unit = setAuthorisation(username = username, roles = listOf(MI_DATA_ROLE))

  protected fun stubPingWithResponse(status: Int) {
    hmppsAuth.stubHealthPing(status)
  }

  protected fun stubProbationSearch(crn: String, responseBody: String = "[]") {
    hmppsAuth.stubGrantToken()
    hmppsAuth.stubFor(
      post(urlPathEqualTo("/search"))
        .withRequestBody(equalToJson("""{"crn":"$crn"}"""))
        .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody(responseBody)),
    )
  }

  protected fun stubQueryExecution(
    queryExecutionId: String,
    retryCount: Int,
    finalQueryExecutionStatus: String,
    queryResponseFile: String,
  ) {
    awsMockServer.stubAthenaStartQueryExecution(queryExecutionId)
    awsMockServer.stubAthenaGetQueryExecution(retryCount, finalQueryExecutionStatus)
    awsMockServer.stubAthenaGetQueryResults(queryResponseFile)
  }

  protected fun stubPersonSearch(
    queryExecutionId: String,
    caseloadResponseFile: String = "athenaResponses/people.search.caseload.json",
    gpsResponseFile: String = "athenaResponses/people.search.latest-position.json",
    historicalGpsResponseFile: String? = null,
  ) {
    stubQueryExecution(queryExecutionId, 1, "SUCCEEDED", caseloadResponseFile)
    stubPersonGpsQuery("$queryExecutionId-gps", "position_gps_date >= TIMESTAMP", gpsResponseFile)
    historicalGpsResponseFile?.let {
      stubPersonGpsQuery("$queryExecutionId-historical-gps", "position_gps_date < TIMESTAMP", it)
    }
  }

  private fun stubPersonGpsQuery(gpsExecutionId: String, datePredicate: String, gpsResponseFile: String) {
    awsMockServer.stubFor(
      post(urlPathEqualTo("/"))
        .withHeader("X-Amz-Target", equalTo("AmazonAthena.StartQueryExecution"))
        .withRequestBody(matchingJsonPath("QueryString", containing("SELECT person_id, MAX(position_gps_date)")))
        .withRequestBody(matchingJsonPath("QueryString", containing(datePredicate)))
        .atPriority(1)
        .willReturn(
          aResponse()
            .withHeader("Content-Type", "application/json")
            .withBody("""{"QueryExecutionId":"$gpsExecutionId"}"""),
        ),
    )
    awsMockServer.stubFor(
      post(urlPathEqualTo("/"))
        .withHeader("X-Amz-Target", equalTo("AmazonAthena.GetQueryResults"))
        .withRequestBody(matchingJsonPath("QueryExecutionId", equalTo(gpsExecutionId)))
        .atPriority(1)
        .willReturn(
          aResponse()
            .withHeader("Content-Type", "application/json")
            .withBodyFile(gpsResponseFile),
        ),
    )
  }

  protected fun stubFailedQueryExecution(
    queryExecutionId: String,
  ) {
    awsMockServer.stubAthenaStartQueryExecution(queryExecutionId)
    awsMockServer.stubAthenaGetQueryExecution(1, "FAILED")
  }

  protected fun verifyAthenaStartQueryExecutionCount(
    count: Int,
  ) {
    awsMockServer.verify(
      count,
      postRequestedFor(urlPathEqualTo("/"))
        .withHeader("X-Amz-Target", equalTo("AmazonAthena.StartQueryExecution")),
    )
  }

  protected fun verifyAthenaGetQueryExecutionCount(
    count: Int,
  ) {
    awsMockServer.verify(
      count,
      postRequestedFor(urlPathEqualTo("/"))
        .withHeader("X-Amz-Target", equalTo("AmazonAthena.GetQueryExecution")),
    )
  }

  protected fun verifyAthenaGetQueryResultsCount(
    count: Int,
  ) {
    awsMockServer.verify(
      count,
      postRequestedFor(urlPathEqualTo("/"))
        .withHeader("X-Amz-Target", equalTo("AmazonAthena.GetQueryResults")),
    )
  }

  protected fun verifyAthenaStartQueryExecutionWithQuery(
    query: String,
    executionParameters: List<String>,
  ) {
    val requestPattern = postRequestedFor(urlPathEqualTo("/"))
      .withHeader("X-Amz-Target", equalTo("AmazonAthena.StartQueryExecution"))
      .withRequestBody(
        matchingJsonPath("QueryString", containing(query)),
      )

    for (executionParameter in executionParameters) {
      requestPattern.withRequestBody(
        matchingJsonPath("$.ExecutionParameters[?(@ == \"$executionParameter\")]"),
      )
    }

    awsMockServer.verify(
      1,
      requestPattern,
    )
  }

  protected fun String.loadJson(): String = IntegrationTestBase::class.java.getResource("resource/$this.json")!!.readText()
}
