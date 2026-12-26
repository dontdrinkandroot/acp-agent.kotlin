# agent-process Specification

## Purpose

Defines the agent as a process: how it starts, which protocol capabilities and versions it
answers with, what it writes where, how it identifies its build, what `/info` reports, and how
it shuts down.

## Requirements

### Requirement: The process speaks ACP on stdout and logs on stderr
Every byte the agent writes to stdout SHALL be a protocol message. All logging SHALL go to
stderr, and no startup banner SHALL be printed there either.

#### Scenario: stdout stays protocol-clean
- **WHEN** the agent runs a full session lifetime
- **THEN** every line the client reads on stdout parses as a JSON-RPC 2.0 message

### Requirement: A broken configuration ends startup with a readable error

`config.json` or the selected profile file that cannot be parsed or validated SHALL end startup
with exit code 2 and one `acp-agent: <message>` line naming the file and the failing JSON path,
without a stack trace. A project overlay that cannot be parsed SHALL NOT end startup: it fails the
session opened on that project, naming the file.

#### Scenario: An invalid value fails startup

- **WHEN** the configuration holds an out-of-range or wrongly typed value
- **THEN** the agent exits 2 with a message naming the key

#### Scenario: A broken project file leaves the agent running

- **WHEN** the project overlay of the opened project cannot be parsed
- **THEN** startup succeeds, `session/new` for that project fails naming the file, and a session
  opened on another project is unaffected

### Requirement: initialize advertises the agent's capabilities
`initialize` SHALL advertise session load, list, resume, delete and close, prompt support for
images and embedded context (not audio), and HTTP and SSE MCP transports, plus the agent's
implementation name and version.

#### Scenario: The capability set
- **WHEN** the client initializes
- **THEN** the response carries exactly those capabilities

### Requirement: Version negotiation answers with the supported version
The agent SHALL echo a requested protocol version it supports and SHALL answer an unsupported
requested version with its own latest supported version on that connection.

#### Scenario: v1 is echoed
- **WHEN** the client requests protocol version 1
- **THEN** the response carries version 1

#### Scenario: An unsupported version gets the latest supported
- **WHEN** the client requests a newer protocol version
- **THEN** the response carries the agent's latest supported version

### Requirement: The agent reports its build
The agent SHALL report its build as the git commit hash plus a `-dirty` marker when the
checkout had uncommitted changes, or `unknown` outside a git checkout. The value SHALL appear in
the system prompt, in `/info` and in the protocol `initialize` response where the version is
carried.

#### Scenario: The build hash round-trips
- **WHEN** the agent runs from a git checkout
- **THEN** the reported build matches the checkout's commit

### Requirement: /info is advertised and answered locally

Right after every session setup the agent SHALL advertise the slash commands it answers locally
as the complete command list: `info` and `compact`. A `session/prompt` whose single text block
is `/info` or starts with `/info` followed by whitespace SHALL be answered with one Markdown
message chunk and an `end_turn` response, without touching session state: no history entry, no
record, no model call, no tokens. The reply SHALL report the inner sandbox's state among the
switches.

#### Scenario: The command is advertised

- **WHEN** a session is created, loaded or resumed
- **THEN** an `available_commands_update` carrying `info` and `compact` is sent

#### Scenario: The reply costs no tokens

- **WHEN** `/info` is sent
- **THEN** one message chunk reports version, build, session facts, model, reasoning, provider,
  switches, trusted paths and the inner sandbox's state, and no model request is made

#### Scenario: The sandbox state is resolved on first use

- **WHEN** `/info` is answered before any command ran
- **THEN** the reply names a definite state (active with version, disabled, or unavailable with
  cause), resolving it starts at most two bounded helper invocations (the version query and one
  real start), and no model request is made

#### Scenario: The key is never printed

- **WHEN** the reply names the API key
- **THEN** it names the key file, never the key's value

#### Scenario: Extra text is reported as discarded

- **WHEN** `/info` is followed by more text
- **THEN** the reply leads with a note naming the discarded text

#### Scenario: A lookalike is an ordinary prompt

- **WHEN** the prompt is `/infofoo`, mentions `/info` in prose, or carries a second content block
- **THEN** it is sent to the model as a normal prompt

#### Scenario: /info leaves no trace

- **WHEN** a session is used only for `/info`
- **THEN** no session record exists while the turn runs or after the reply, and the session stays untitled

### Requirement: Shutdown flushes the live sessions
When the transport closes - typically because the client closed stdin - the agent SHALL first
cancel pending incoming requests, then persist every live session, then close the protocol, so
a turn interrupted by the disconnect is not lost.

#### Scenario: A turn cut off by stdin close is persisted
- **WHEN** the client closes stdin while a turn runs
- **THEN** the session record holds the user message and a pair-complete history

#### Scenario: Only live sessions are flushed
- **WHEN** the shutdown flush runs
- **THEN** sessions that were deleted or closed are not written again

### Requirement: Ignored permission directories are reported by /info

`/info` SHALL list every configured readable or writable directory entry that was warned about
and ignored, with its path, its reason (does not exist, or not a directory) and the source
configuration file it came from. When no entry was ignored, the section SHALL be omitted.

#### Scenario: An ignored entry is listed

- **WHEN** a configured directory was missing or not a directory
- **THEN** `/info` carries a section naming the path, the reason and the source file, while the effective lists omit it

#### Scenario: No ignored entries, no section

- **WHEN** every configured directory entry is usable
- **THEN** `/info` carries no ignored-directories section

### Requirement: The profile and the session store are reported by /info

`/info` SHALL report the active profile name and the directory the session records are stored
in.

#### Scenario: The reply names the profile and the store directory

- **WHEN** `/info` is sent
- **THEN** the reply carries the active profile (`default` without `--profile`) and the session
  store directory of that profile

### Requirement: The direct launcher executes an installed release

The repository SHALL provide `bin/acp-agent` as the only launch wrapper. It SHALL resolve, lease
and exec the current installed release without building, forward the agent's arguments unchanged,
and fail by name when no usable release is installed.

#### Scenario: A launch execs the installed release

- **WHEN** `bin/acp-agent` is started with `--profile work` and an installed release exists
- **THEN** that release receives the same arguments, holds the launcher's lease, and no build runs

#### Scenario: A launch without an installed release fails by name

- **WHEN** `bin/acp-agent` is started while no usable release is installed
- **THEN** it exits non-zero naming `./bin/build-agent` as the remedy and no build runs

#### Scenario: An unknown argument reaches the agent

- **WHEN** the wrapper is started with an argument the agent does not accept
- **THEN** the agent exits 2 and names the argument

### Requirement: An installed release outlives the install that replaces it

Installing SHALL create a new release and repoint the current one atomically, SHALL NOT modify or
remove a release a running launcher is using, and SHALL remove a release only when it is neither
current nor leased by a live launcher. Reinstall frequency therefore cannot affect a running
session.

#### Scenario: Reinstalling during a running session

- **WHEN** a release is installed while an agent launched from the previous release still runs
- **THEN** that agent keeps reading the files it started with and its next class load succeeds

#### Scenario: A leased release survives pruning

- **WHEN** a release is no longer current but a live launcher leases it
- **THEN** installing another release leaves it in place

#### Scenario: A superseded release of a dead launcher is pruned

- **WHEN** a release is neither current nor leased by any live process
- **THEN** the next install removes it

### Requirement: Startup arguments are strict and limited to profile and sandbox control

The agent SHALL accept `--profile <name>` and `--no-sandbox` as arguments. `--profile` SHALL be
accepted at most once and `--no-sandbox` repeatedly. Any other argument SHALL end startup with exit
code 2 and a one-line message naming it. `--no-inner-sandbox` and `--consume-api-key` SHALL be
treated as unknown arguments, not aliases.

#### Scenario: An unknown argument exits 2

- **WHEN** the agent is started with an argument it does not know
- **THEN** it exits with code 2 and a message naming the argument

#### Scenario: The selected profile is the file read

- **WHEN** the agent is started with `--profile work`
- **THEN** it reads `work.json` as its configuration

#### Scenario: The command sandbox can be turned off at startup

- **WHEN** the agent is started with `--no-sandbox`
- **THEN** startup succeeds and its commands run without the command sandbox

#### Scenario: The old sandbox flag is rejected

- **WHEN** the agent is started with `--no-inner-sandbox`
- **THEN** it exits with code 2 naming that argument and no command runs

#### Scenario: Key consumption is not accepted

- **WHEN** the agent is started with `--consume-api-key`
- **THEN** it exits with code 2 naming that argument and every existing key file remains untouched

#### Scenario: The startup switch may be repeated

- **WHEN** `--no-sandbox` is given more than once
- **THEN** startup succeeds
