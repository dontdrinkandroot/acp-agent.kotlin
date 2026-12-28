# command-output-streaming Specification

## Purpose

Defines the live terminal channel for the command tools (`bash`, `run`): how a client declares
it, how the tool call announces its terminal, how output chunks and the exit are delivered, and
how a call without a channel stays as it is.

## Requirements

### Requirement: A client declares the terminal channel
The agent SHALL send command tool calls on the terminal channel when the client's `initialize`
request sets `clientCapabilities._meta.terminal_output_delta: true` (JetBrains Air) or
`clientCapabilities._meta.terminal_output: true` (Zed convention); setting both SHALL select the
delta form. A client that sets neither SHALL receive no terminal metadata on any message.

#### Scenario: The delta key declares the channel
- **WHEN** the client sets `clientCapabilities._meta.terminal_output_delta: true`
- **THEN** command tool calls use the terminal channel

#### Scenario: The plain key declares it alone
- **WHEN** the client sets only `clientCapabilities._meta.terminal_output: true`
- **THEN** command tool calls use the terminal channel

#### Scenario: Both keys select the delta form
- **WHEN** the client sets both keys
- **THEN** chunks travel in the delta form only

#### Scenario: Neither key means no channel
- **WHEN** the client sets neither key
- **THEN** no terminal content, `terminal_info`, output chunk or `terminal_exit` is sent

### Requirement: A command call announces its terminal
For a client with a terminal channel, the `tool_call` announcement of `bash` or `run` SHALL carry
the terminal content with the tool call id as `terminalId`, and `_meta.terminal_info` with
`terminal_id` and the session `cwd`. A call refused before its announcement SHALL carry no
terminal content and no `terminal_info`.

#### Scenario: The announcement opens the terminal
- **WHEN** a command tool call starts for a client with a channel
- **THEN** its `tool_call` carries the terminal content and `terminal_info` with that id and the session cwd

#### Scenario: A call disabled in the mode opens none
- **WHEN** `bash` is called in a mode that does not offer it
- **THEN** no update carries terminal content or `terminal_info`

### Requirement: Output streams while the command runs
While a command runs on the terminal channel, its decoded output SHALL be sent as
`tool_call_update` chunks in arrival order across stdout and stderr: `_meta.terminal_output_delta
= {terminal_id, data}` in the delta form and `_meta.terminal_output = {terminal_id, data}`
otherwise. A chunk SHALL NOT be copied into `content` or `rawOutput`.

#### Scenario: Output arrives before the command ends
- **WHEN** a command prints a line and then sleeps
- **THEN** a chunk carrying the line arrives before the update that ends the call

#### Scenario: Both streams share one channel
- **WHEN** a command writes to stdout and to stderr
- **THEN** both chunks arrive on the terminal channel in arrival order

#### Scenario: The delta form names its key
- **WHEN** the delta form is selected
- **THEN** chunks carry `terminal_output_delta` and never `terminal_output`

#### Scenario: The plain form names its key
- **WHEN** only `terminal_output` was declared
- **THEN** chunks carry `terminal_output` and never `terminal_output_delta`

### Requirement: The terminal closes with its exit code
The `tool_call_update` that ends a command call on the terminal channel SHALL carry
`_meta.terminal_exit = {terminal_id, exit_code, signal: null}` and the terminal status:
`completed` for exit code 0 and `failed` otherwise. `exit_code` SHALL be the process exit code,
or `null` when the command was killed by the timeout. The streamed output SHALL NOT be repeated
in that update's `content` or `rawOutput`.

#### Scenario: A finished command carries its exit code
- **WHEN** a command exits with code 3
- **THEN** the ending update carries `failed` and `terminal_exit` with `exit_code: 3`

#### Scenario: A success is completed
- **WHEN** a command exits with code 0
- **THEN** the ending update carries `completed` and `terminal_exit` with `exit_code: 0`

#### Scenario: A timed-out command has no exit code
- **WHEN** the command is killed after the timeout
- **THEN** the ending update carries `failed`, `exit_code: null` and no output text

#### Scenario: No repeated output
- **WHEN** a command completed on the terminal channel
- **THEN** the ending update carries neither the output in `content` nor `rawOutput`

#### Scenario: A cancelled turn sends no exit
- **WHEN** the turn is cancelled while the command runs
- **THEN** the process tree is killed and no `terminal_exit` is sent

### Requirement: A call that never starts reports its refusal in content
A command call that never starts a process - disabled in the current mode, unknown, denied by the
user, refused by the tool before execution, or a process that cannot be spawned - SHALL send no
output chunk and no `terminal_exit`; its failure text SHALL stay in the `content` of the failed
`tool_call_update`.

#### Scenario: A denied command reports the denial
- **WHEN** the user denies the permission request of a command
- **THEN** no chunk and no `terminal_exit` are sent and the failed update carries the denial text

#### Scenario: A tool refusal stays text
- **WHEN** `run` refuses an unknown configuration
- **THEN** the failed update carries the refusal text and no `terminal_exit`

#### Scenario: A process that cannot start stays text
- **WHEN** spawning the command fails before the process runs
- **THEN** no chunk and no `terminal_exit` are sent and the failed update carries the error text

### Requirement: The terminal channel changes presentation only
The model-visible result SHALL stay unchanged with its bounded output tails, exit code and
timeout note, the session record SHALL NOT store the streamed chunks, and the load replay SHALL
render the recorded result text in `content` without terminal output.

#### Scenario: The model result is unchanged
- **WHEN** a command streams its output to the terminal channel
- **THEN** the history entry and the next model request carry the same bounded result as without the channel

#### Scenario: The record stores no chunks
- **WHEN** the turn persisted after a streamed command
- **THEN** the record holds the result text and no streamed output chunk

#### Scenario: Replay has no terminal output
- **WHEN** the session is loaded again
- **THEN** the replayed tool update carries the recorded result text in content and no terminal content or chunk
