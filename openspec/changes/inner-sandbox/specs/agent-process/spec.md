# Spec Delta

## MODIFIED Requirements

### Requirement: Startup arguments are strict

The agent SHALL accept `--profile <name>`, `--no-inner-sandbox` and `--consume-api-key` as
arguments. `--profile` SHALL be accepted at most once, the two switches repeatedly. Any other
argument SHALL end startup with exit code 2 and a one-line message naming it.

#### Scenario: An unknown argument exits 2

- **WHEN** the agent is started with an argument it does not know
- **THEN** it exits with code 2 and a message naming the argument

#### Scenario: The selected profile is the file read

- **WHEN** the agent is started with `--profile work`
- **THEN** it reads `work.json` as its configuration

#### Scenario: The inner sandbox can be turned off at startup

- **WHEN** the agent is started with `--no-inner-sandbox`
- **THEN** startup succeeds and its commands run without the inner sandbox

#### Scenario: The startup flags may be repeated

- **WHEN** `--no-inner-sandbox` or `--consume-api-key` is given more than once, as the container
  supervisor and a user both do
- **THEN** startup succeeds

#### Scenario: The key file is consumed

- **WHEN** the agent is started with `--consume-api-key` and `--no-inner-sandbox`
- **THEN** the resolved key file no longer exists after startup, and a key file that cannot be
  removed fails startup naming it

#### Scenario: Consumption without the container flag is refused

- **WHEN** the agent is started with `--consume-api-key` but without `--no-inner-sandbox`
- **THEN** startup ends with exit code 2 and a message naming both flags, and no file is deleted

### Requirement: /info is advertised and answered locally

Right after every session setup the agent SHALL advertise the `/info` slash command as the
complete command list. A `session/prompt` whose single text block is `/info` or starts with
`/info` followed by whitespace SHALL be answered with one Markdown message chunk and an
`end_turn` response, without touching session state: no history entry, no record, no model
call, no tokens. The reply SHALL report the inner sandbox's state among the switches.

#### Scenario: The command is advertised

- **WHEN** a session is created, loaded or resumed
- **THEN** an `available_commands_update` carrying `info` is sent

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
