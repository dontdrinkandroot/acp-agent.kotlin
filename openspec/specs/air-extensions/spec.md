# air-extensions Specification

## Purpose

Defines how the agent speaks the JetBrains Air ACP extensions: how an Air client is recognised at
initialization and which capabilities the agent lists to it in response, that Air-only metadata
is sent to such a client only, and the presentation metadata for session modes, permission
requests, MCP tool calls and the end of a load replay.

## Requirements

### Requirement: An Air client is recognised by its initialize declaration
A client SHALL count as a JetBrains Air client when its `initialize` request carries
`clientCapabilities._meta.jetbrains.air` as an object whose `version` is an integer of at least
1. The declaration's `capabilities` string array SHALL name the opt-in extensions; a missing or
non-array value declares none, and an unknown name SHALL be ignored. An Air-only key SHALL go to
such a client only; any other client SHALL get the wire it would get without the declaration.

#### Scenario: An Air client is recognised
- **WHEN** the client sends `initialize` with `clientCapabilities._meta.jetbrains.air` carrying `version: 1`
- **THEN** the Air-only metadata of this capability is sent to its sessions

#### Scenario: A client without the declaration is unaffected
- **WHEN** a client initializes without `_meta.jetbrains.air`
- **THEN** no `jetbrains.air` key appears on any message and the wire stays as without this capability

#### Scenario: A malformed version is not Air
- **WHEN** `_meta.jetbrains.air` carries no integer `version` of at least 1
- **THEN** the client is treated as not Air

#### Scenario: An unknown capability name is ignored
- **WHEN** the declaration names a capability the agent does not implement
- **THEN** the declaration is still accepted and nothing else changes

### Requirement: Session modes carry the Air kind hint
For an Air client, every available session mode and every value of the `mode` config option SHALL
carry `_meta.jetbrains.air.kind`: `plan` for plan mode and `standard` for build and bash mode.
A client without the declaration SHALL see the modes and the option without the key.

#### Scenario: Plan mode is marked as plan
- **WHEN** an Air client reads the session's modes
- **THEN** the plan mode carries `kind: "plan"`

#### Scenario: Build and bash are standard
- **WHEN** an Air client reads the session's modes
- **THEN** the build and bash modes carry `kind: "standard"`

#### Scenario: The config option values carry the same kinds
- **WHEN** an Air client reads the `mode` config option
- **THEN** each value carries the same `kind` as its mode

#### Scenario: A client without the declaration gets no kind
- **WHEN** a client that is not Air reads the session's modes
- **THEN** no mode and no option value carries a `kind` key

### Requirement: Permission requests carry the Air presentation record
For an Air client, `session/request_permission` SHALL carry `_meta.jetbrains.air` with
`version: 1` and a `permission` record `{version: 1, title, description?}`; the `title` SHALL be
the tool call's title, and a path prompt outside the session directory and the configured
directories SHALL also carry a `description` naming that reason. The record is presentation text
only: the tool call, the options, their kinds and the outcome stay authoritative.

#### Scenario: A prompt carries the heading
- **WHEN** an Air client receives a permission request
- **THEN** the request carries the permission record whose `title` equals the tool call's title

#### Scenario: A path prompt carries the reason
- **WHEN** an out-of-project path tool asks an Air client for permission
- **THEN** the record's `description` names the reason that the path lies outside the session directory and the configured directories

#### Scenario: A command prompt has no reason
- **WHEN** `bash` asks an Air client for permission
- **THEN** the record carries the heading and no `description`

#### Scenario: The presentation never changes the decision
- **WHEN** the client selects an option of a request that carries the record
- **THEN** the decision follows the option's kind, not the record

#### Scenario: A client without the declaration gets no record
- **WHEN** a client that is not Air receives a permission request
- **THEN** the request carries no `jetbrains.air` key

### Requirement: MCP tool calls are marked for Air
For an Air client, an MCP tool call's `tool_call` announcement SHALL carry
`_meta.is_mcp_tool_call: true` and `_meta.jetbrains.air.mcp` with the configured `server` name
and the server's `tool` name. A permission request for that call SHALL carry
`_meta.is_mcp_tool_approval: true`. A local tool SHALL carry none of these keys.

#### Scenario: Server and tool are named
- **WHEN** the model calls a tool of an MCP server
- **THEN** the announcement carries `is_mcp_tool_call: true` and the `mcp` record with the server name and the tool name

#### Scenario: An MCP approval is marked
- **WHEN** a permission request is sent for an MCP tool to an Air client
- **THEN** the request carries `is_mcp_tool_approval: true`

#### Scenario: A local tool stays unmarked
- **WHEN** the model calls `read_file`
- **THEN** the announcement carries neither `is_mcp_tool_call` nor the `mcp` record

#### Scenario: A client without the declaration gets no MCP mark
- **WHEN** a client that is not Air sees an MCP tool call
- **THEN** no MCP meta key appears

### Requirement: The load replay ends with an Air marker
When the client declared `loadReplayEnd`, `session/load` SHALL send one `session_info_update`
carrying `_meta.jetbrains.air` with `version: 1` and `loadReplayEnd: true`, and no `title` and no
`updatedAt`, after every replayed update and before the load response - also for an empty
history. The agent SHALL NOT advertise the capability; the marker SHALL NOT be sent for resume,
on a failed replay, or without the declaration.

#### Scenario: The marker closes the replay
- **WHEN** an Air client that declared `loadReplayEnd` loads a persisted session
- **THEN** the marker arrives after every replayed update and before the load response

#### Scenario: An empty history ends too
- **WHEN** the loaded record holds no conversation
- **THEN** the marker is sent

#### Scenario: Resume sends no marker
- **WHEN** the same session is resumed
- **THEN** no marker is sent

#### Scenario: A failed replay sends no marker
- **WHEN** the replay fails
- **THEN** no marker is sent

#### Scenario: No declaration, no marker
- **WHEN** the client did not declare `loadReplayEnd`
- **THEN** no marker is sent

### Requirement: The writer guard is advertised to Air clients
For an Air client, the `initialize` response SHALL carry `_meta.jetbrains.air` with `version: 1` and a `capabilities` array that lists `sessionWriterGuard`. A client without the declaration SHALL receive no `jetbrains.air` key in the response.

#### Scenario: The guard is advertised
- **WHEN** an Air client initializes
- **THEN** the response's `_meta.jetbrains.air.capabilities` contains `sessionWriterGuard`

#### Scenario: A non-Air client gets no key
- **WHEN** a client without the declaration initializes
- **THEN** the response carries no `jetbrains.air` key
