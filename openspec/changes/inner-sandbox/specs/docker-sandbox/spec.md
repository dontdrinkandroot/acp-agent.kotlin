# Spec Delta

## MODIFIED Requirements

### Requirement: The sandbox has its own entry point

The repository SHALL provide two launch wrappers: a direct one that execs the agent, and a
sandbox one that ensures the container image and execs the supervisor. The wrappers SHALL pass the
agent's arguments through unchanged; the sandbox wrapper additionally consumes its own `--rebuild`.
The supervisor SHALL start the containerized agent with `--no-inner-sandbox` and
`--consume-api-key` on top of the forwarded arguments.

#### Scenario: An unknown argument exits 2

- **WHEN** the sandbox wrapper is started with an argument the agent does not accept
- **THEN** it exits with code 2

#### Scenario: The profile reaches the agent

- **WHEN** the wrapper is started with `--profile work`
- **THEN** the containerized agent's argv carries the same flag and value

#### Scenario: The container disables the inner sandbox

- **WHEN** the container command is composed
- **THEN** the containerized agent's argv carries `--no-inner-sandbox`, and no environment variable
  selects the mode

#### Scenario: A forwarded flag does not double up fatally

- **WHEN** the user passes `--no-inner-sandbox` to the sandbox wrapper
- **THEN** the containerized agent's argv carries it twice without failing, because the supervisor
  adds its own occurrence

### Requirement: Only host facts, never agent configuration, are forwarded

The supervisor SHALL forward the host time zone, the host git identity when configured, its own
`HOME`, `TERM` and XDG pins, and SHALL mask the project and tier entries the exclusion policy
excludes with an empty read-only mount, or a read-only bind for a write-axis entry. It SHALL NOT
forward any agent configuration variable.

#### Scenario: The time zone is forwarded

- **WHEN** the host sets `TZ`
- **THEN** the container receives it

#### Scenario: The git identity is forwarded

- **WHEN** the host git config defines user name and email
- **THEN** the author and committer variables are forwarded

#### Scenario: .env.local is masked

- **WHEN** the project holds a `.env.local`
- **THEN** the container sees an empty read-only file there and the mask artifacts are removed on exit

#### Scenario: An excluded entry is masked at any depth

- **WHEN** a `.env*.local` or an `.aiignore`-excluded entry exists in the project or a tier, at the
  top level or below
- **THEN** the container sees an empty read-only file or directory there, caches and the scratch
  directory are not walked, and the mask artifacts are removed on exit

#### Scenario: A policy file stays read-only

- **WHEN** the project holds `.aiignore`, `.ai/run.json` or `.ai/ddr-acp-agent.json`
- **THEN** the container sees it readable but read-only

#### Scenario: No agent configuration variable crosses the boundary

- **WHEN** the container environment is composed
- **THEN** it carries no `DDR_ACP_AGENT_*` or key-bearing variable

## REMOVED Requirements

### Requirement: Session state and configuration are shared the same way the agent reads them

**Reason**: The host config directory is no longer mounted: it hands a command every file it holds

- other profiles and their keys included - and a bind target cannot be unlinked, so the key could
  not be consumed. The state half is unchanged and moves into its own requirement. **Migration**: None for the user: the
  container still reads its configuration from the same path,
  only the mount's source is a supervisor-made copy. A custom `openRouter.apiKeyFile` outside the
  config directory stays unresolvable in the container, as before.

## ADDED Requirements

### Requirement: Session state is shared read-write

The host session state directory SHALL be mounted read-write at the container's state path (`sandbox.stateDir` overrides
the host side), because a conversation must survive the ephemeral
container home; a state directory inside the project SHALL be skipped with a typed warning.

#### Scenario: State is shared read-write

- **WHEN** the sandbox starts
- **THEN** the host state directory is mounted at the container's state path

#### Scenario: A state directory inside the project is skipped

- **WHEN** the state directory lies inside the project directory
- **THEN** it is not mounted and a warning explains why

### Requirement: The configuration reaches the container as a private copy

The supervisor SHALL materialize the agent's configuration as a private copy - the config file, the
selected profile file and the resolved key file - and mount that copy read-write at the container's
config path, removing it on exit; the host config directory SHALL NOT be mounted. Only a key file
inside that directory can be carried into the copy.

#### Scenario: The container sees a private copy

- **WHEN** the container is composed
- **THEN** the mounted config directory holds the config file, the selected profile file and the
  key file, and nothing else from the host config directory

#### Scenario: A key outside the config directory is not carried

- **WHEN** `openRouter.apiKeyFile` names a file outside the host config directory
- **THEN** it is not carried into the copy and the agent's existing startup error stands

#### Scenario: The copy is removed on exit

- **WHEN** the container exits
- **THEN** the private copy is deleted
