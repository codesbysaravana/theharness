@regression
Feature: Agent runs

  Background:
    Given a user signed in with a valid JWT

  @HARN-201 @junit:OpenaiHandlerTest#chatReturnsRunIdAndResponse
  Scenario: Start a chat run and get the answer back
    When the user sends POST /chat with prompt "list the files"
    Then the response contains a run id and the model's answer
    And the run appears in GET /runs

  @HARN-202 @junit:OpenaiHandlerTest#listRunsParsesLimitAndCancelRouteCancelsOwnedRun
  Scenario: Cancel a running run
    When the user cancels the running run
    Then GET /runs/abc123 shows the run as CANCELLED

  @HARN-203 @junit:WorkspaceFileToolsTest#writeReadAndEditWorkDirectlyOnHostVolumeWithoutContainers
  Scenario: Model edits a file in the run workspace (new feature)
    When the model calls write_file to create notes.md
    And the model reads the file back
    And the model edits the file to fix a typo
    Then the file in the workspace has the new text

  @HARN-204 @junit:AuthFilterTest#revokedSessionStopsWorkingOnTheVeryNextRequest
  Scenario: A revoked session stops working immediately
    Given the user's session was revoked in the auth service
    When the user opens the run list
    Then the request is refused with 401
