# mcp-consumption Specification

## Purpose

Defines how the agent consumes MCP servers the client hands it at session creation or the
session project declares in `.ddr-acp-agent/mcp.json`: the supported transports, the connection
lifecycle, how server tools become agent tools, and how a stdio server is launched.

## Requirements

### Requirement: All three transports are supported
The agent SHALL support the stdio, streamable HTTP and classic SSE transport variants and SHALL
advertise HTTP and SSE MCP capabilities.

#### Scenario: stdio server
- **WHEN** the client declares a stdio server
- **THEN** the server process is started and its tools work

#### Scenario: streamable HTTP server
- **WHEN** the client declares an HTTP server
- **THEN** its tools work over that transport

#### Scenario: plain SSE server
- **WHEN** the client declares a classic SSE server
- **THEN** its tools work over that transport

#### Scenario: An HTTP server without a GET stream still works
- **WHEN** the server answers 405 to the optional GET stream probe
- **THEN** the connection works JSON-only

### Requirement: Server-declared headers are forwarded
HTTP headers declared with an MCP server SHALL be sent on every request of that connection.

#### Scenario: Headers reach the server
- **WHEN** the client declares headers for an SSE server
- **THEN** the server receives them

### Requirement: A stdio server starts in the session cwd with a built environment
A stdio server process SHALL start in the session's working directory - never the directory the
agent was launched in - and SHALL receive an allowlisted environment of process basics
(`PATH`, `HOME`, temporary-directory and locale variables, `TERM`, `TZ`, `USER`, `LOGNAME`)
plus the server-declared entries, which win. Other agent environment variables SHALL NOT be
inherited.

#### Scenario: The child sees the session directory
- **WHEN** the agent is launched from a different directory than the session cwd
- **THEN** the stdio server's working directory is the session cwd

#### Scenario: Secrets are not inherited
- **WHEN** the agent environment carries a variable outside the allowlist
- **THEN** the child does not see it

#### Scenario: A declared variable can set anything
- **WHEN** the server declaration carries an environment entry
- **THEN** the child sees exactly that value, even overriding an allowlisted one

### Requirement: Server tools become agent tools with the server's schema
Each tool a server offers SHALL be bridged into the session as a tool of the same name, with the
server's description and its input schema forwarded verbatim, so required arguments and schema
definitions reach the model unchanged.

#### Scenario: The schema round-trips
- **WHEN** a server's tool schema declares required properties
- **THEN** the model request carries the schema unchanged

#### Scenario: A tool result is returned as text
- **WHEN** an MCP tool executes
- **THEN** its text content becomes the tool result and its error flag is honoured

### Requirement: A name collision never shadows a local tool
A server tool whose name matches a local tool SHALL be ignored with a warning; the local tool
SHALL stay callable.

#### Scenario: A read_file-named server tool is ignored
- **WHEN** the server offers a tool named `read_file`
- **THEN** the local `read_file` runs and the server tool is not offered

### Requirement: A failing server fails open

A server that cannot be started or initialized SHALL be skipped with a logged warning; the session SHALL still be
created and the other servers SHALL work.

#### Scenario: An unstartable server
- **WHEN** a declared stdio server's command cannot be executed
- **THEN** the session is created and a warning is logged

#### Scenario: An unstartable project server

- **WHEN** a project-declared stdio server's command cannot be executed
- **THEN** the session is created, a warning is logged, and the other servers still work

### Requirement: A session's server connections end with it
Closing or deleting a session SHALL close its MCP connections and terminate its stdio child
processes.

#### Scenario: Close tears the servers down
- **WHEN** the client closes a session with a stdio server
- **THEN** the child process is terminated

### Requirement: Servers come from the client's session request and the project file

The agent SHALL connect only to the servers listed in `session/new`'s `mcpServers` and, when present, the servers
declared in the session project's `.ddr-acp-agent/mcp.json`; it SHALL never discover or configure servers elsewhere. The
project file SHALL only add servers and SHALL never replace or remove a client-declared server.

#### Scenario: The client's declared servers are connected

- **WHEN** the client declares servers for a session
- **THEN** each is connected and its tools are offered in that session

#### Scenario: Project servers are added

- **WHEN** the session project declares servers in its MCP file and the client declares none
- **THEN** each project server is connected and its tools are offered in that session

#### Scenario: Both sources combine

- **WHEN** the client and the session project each declare a distinct server
- **THEN** both are connected and both servers' tools are offered in that session

### Requirement: The project MCP declaration is strict and literal

The file SHALL be an object with `mcpServers` (an object keyed by server name) and MAY carry `$schema`. Each entry SHALL
have a `type` of `stdio`, `http` or `sse`: `stdio` takes `command` and optional `args`/`env`; `http`/`sse` take `url`
and optional `headers`. `args` SHALL be a string array; `env` and `headers` SHALL be string maps; values SHALL be
literal, never interpolated. Unknown or missing keys, wrong types or invalid JSON SHALL fail the session naming the file
and any JSON path.

#### Scenario: A stdio server is declared

- **WHEN** the file declares a `stdio` server with `command`, `args` and `env`
- **THEN** the server is connected with that command, arguments and environment

#### Scenario: HTTP and SSE servers are declared

- **WHEN** the file declares an `http` or `sse` server with `url` and `headers`
- **THEN** it is connected over that transport with its headers forwarded

#### Scenario: An editor directive is accepted

- **WHEN** the file carries a top-level `$schema` string
- **THEN** the session is created and the directive adds no server

#### Scenario: A malformed declaration is refused

- **WHEN** the file carries an unknown key, omits `command`, uses an unknown `type`, or gives `args` as a string
- **THEN** the session fails naming the file and JSON path

#### Scenario: Invalid JSON is refused

- **WHEN** the file is not valid JSON or not a top-level object
- **THEN** the session fails naming the file

#### Scenario: Values are literal

- **WHEN** a declared value contains `${TOKEN}`
- **THEN** it is used literally and is not expanded

### Requirement: The project MCP file is resolved from the session's project

`.ddr-acp-agent/mcp.json` in the session's cwd SHALL be resolved at session creation, load and resume; the launch
directory SHALL NOT be consulted. An edit SHALL apply to the next session; a live session SHALL keep the servers it
started with. A malformed file SHALL fail only that session, never the process or another session.

#### Scenario: The project file follows the session

- **WHEN** the agent was launched in one directory and a session is opened on a project carrying an MCP file
- **THEN** that project's file applies to the session, whatever the launch directory holds

#### Scenario: The launch directory is not an MCP input

- **WHEN** the launch directory carries an MCP file that the session's directory does not
- **THEN** it adds nothing for the session

#### Scenario: An edit applies to the next session

- **WHEN** the MCP file changes while a session is open
- **THEN** the live session keeps the servers it started with, and the next session uses the edited file

#### Scenario: A malformed file fails only its session

- **WHEN** a session opens a project whose MCP file is malformed
- **THEN** that session fails while the process and other sessions continue

### Requirement: Project servers never displace client servers or tools

A project server whose name matches a client-declared server SHALL be skipped with a logged warning. A tool whose name
is already registered SHALL be ignored with a logged warning, so a client server's tool stays callable when a project
server also offers that name and a local tool is still never shadowed.

#### Scenario: A duplicate server name is skipped

- **WHEN** the project file declares a server with the same name as a client-declared server
- **THEN** the client server is connected, the project entry is not connected, and a warning is logged

#### Scenario: The client's tool wins a collision

- **WHEN** a project server and a client server offer a tool with the same name
- **THEN** the client server's tool runs and a warning is logged
