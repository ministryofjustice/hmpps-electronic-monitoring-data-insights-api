package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception

class PersonMatchException(val crn: String) :
  RuntimeException(
    """
    We could not confidently match this person to an Electronic Monitoring record
    We could not establish a reliable match between the person with CRN $crn and the available Electronic Monitoring data.
    Please contact EMDI support and provide the CRN and the following reference code so we can investigate.
    Reference code: LOW_MATCH_SCORE
    """.trimIndent(),
  )
