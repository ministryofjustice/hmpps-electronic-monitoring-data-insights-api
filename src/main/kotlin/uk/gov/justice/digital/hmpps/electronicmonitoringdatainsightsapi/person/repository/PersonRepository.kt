package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.repository

import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.EmPersonDetails
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PagedPeople
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PeopleQueryCriteria
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.Person
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.person.model.PersonalDetailsSearchCriteria

interface PersonRepository {
  fun searchPeople(personsQueryCriteria: PeopleQueryCriteria, nextToken: String?): PagedPeople
  fun findTopMatchingPeople(personsQueryCriteria: PeopleQueryCriteria): List<Person>
  fun findByPersonById(personId: String): Person?
  fun findByPersonalDetails(criteria: PersonalDetailsSearchCriteria): List<Person>
  fun findEmPersonDetails(personId: String): EmPersonDetails?
}
