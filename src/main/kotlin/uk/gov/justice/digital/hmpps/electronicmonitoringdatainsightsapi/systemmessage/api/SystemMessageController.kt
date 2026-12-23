package uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.api

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.HAS_EDIT_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.common.HAS_VIEW_ROLE
import uk.gov.justice.digital.hmpps.electronicmonitoringdatainsightsapi.systemmessage.service.SystemMessageService

@RestController
@RequestMapping("/system-message")
@Tag(name = "System Message", description = "Endpoints to manage and retrieve system-wide messages")
class SystemMessageController(private val systemMessageService: SystemMessageService) {

  @GetMapping
  @PreAuthorize(HAS_VIEW_ROLE)
  @Operation(
    summary = "Get the active system message",
    description = "Returns the message whose validity period includes the current time, or 204 if none is active.",
    responses = [
      ApiResponse(responseCode = "200", description = "Active system message"),
      ApiResponse(responseCode = "204", description = "No active system message"),
    ],
  )
  fun getActiveMessage(): ResponseEntity<SystemMessageResponse> = systemMessageService.getActiveMessage()
    ?.let { ResponseEntity.ok(it) }
    ?: ResponseEntity.noContent().build()

  @DeleteMapping
  @PreAuthorize(HAS_EDIT_ROLE)
  @Operation(
    summary = "Clear all system messages",
    description = "Expires every message by setting its validTo to 24 hours ago.",
    responses = [ApiResponse(responseCode = "204", description = "Messages cleared")],
  )
  fun clearMessages(): ResponseEntity<Void> {
    systemMessageService.clearMessages()
    return ResponseEntity.noContent().build()
  }

  @PutMapping
  @PreAuthorize(HAS_EDIT_ROLE)
  @Operation(
    summary = "Create or update a system message",
    description = "Supply an id to update that message; omit it to create a new one. Message must not be empty and validTo must be after validFrom.",
    responses = [
      ApiResponse(responseCode = "200", description = "Saved system message"),
      ApiResponse(responseCode = "400", description = "Invalid request"),
      ApiResponse(responseCode = "404", description = "No message with the supplied id"),
    ],
  )
  fun saveMessage(@RequestBody request: SystemMessageRequest): SystemMessageResponse = systemMessageService.saveMessage(request)
}
