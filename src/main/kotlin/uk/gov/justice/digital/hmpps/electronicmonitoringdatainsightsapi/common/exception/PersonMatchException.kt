package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.exception

class PersonMatchException(val crn: String) :
  RuntimeException(
    """
    This case cannot currently be viewed in EMDI
    The identifying information recorded in Delius does not closely enough match the identifying information held in the 
    electronic monitoring data.
    To make sure we do not show electronic monitoring information for the wrong person, this case has been hidden 
    from view.
    Please contact EMDI support and provide the CRN of the case you are trying to view and the Data Matching error code. 
    They can investigate this for you.
    Reference code: LOW_MATCH_SCORE
    """.trimIndent(),
  )
