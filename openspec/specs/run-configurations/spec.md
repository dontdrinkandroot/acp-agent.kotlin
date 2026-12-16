# run-configurations Specification

## Purpose

Defines the project's durable run configurations and the two ways the agent uses them: the
prompt-free `run` tool that executes one, and the dedicated tools that create, update and
delete entries in the project's configuration file.

## Requirements

### Requirement: Run configurations live in a project file

Run configurations SHALL be read from `<cwd>/.ddr-acp-agent/run.json`, a JSON object mapping a name to an
entry with a command, an optional description and an optional boolean `mutating` flag. A missing or
unparseable file SHALL be treated as no configurations (logged), so a broken file never fails a turn.
An omitted or literal `false` flag SHALL mean non-mutating; literal `true` or any other present value
SHALL mean mutating.

#### Scenario: Configurations are read from disk every access
- **WHEN** the file changes between two calls
- **THEN** the next call sees the new entries

#### Scenario: A corrupt file reads as empty
- **WHEN** the file does not parse
- **THEN** the `run` tool reports an unknown configuration and the write tools refuse to touch the file

#### Scenario: A legacy run-configuration file is ignored

- **WHEN** the project holds only `.ai/run.json`
- **THEN** the run tool reads no configurations and the run-configuration tools write `<cwd>/.ddr-acp-agent/run.json`

#### Scenario: An absent flag is non-mutating

- **WHEN** an entry has no `mutating` field
- **THEN** the configuration counts as non-mutating

#### Scenario: A malformed flag fails closed

- **WHEN** an entry holds a `mutating` value that is neither omitted, `false` nor `true` (such as a string, number or
  `null`)
- **THEN** the configuration counts as mutating

### Requirement: run executes a configuration prompt-free in every mode
The `run` tool SHALL be available in plan, build and bash mode, SHALL be non-mutating and
SHALL never ask for permission. It SHALL execute the named configuration's command in the
session working directory and reject an unknown configuration with a result listing the
available names. A configuration marked `mutating` SHALL execute only in build and bash mode;
in plan mode `run` SHALL refuse it as disabled in plan mode, without prompting or executing.

#### Scenario: Available in plan mode

- **WHEN** the session runs in plan mode and the configuration is non-mutating
- **THEN** `run` executes the configuration without a permission request

#### Scenario: Unknown configuration
- **WHEN** the model names a configuration that does not exist
- **THEN** the call fails listing the available configuration names

#### Scenario: A mutating configuration is refused in plan mode

- **WHEN** the model calls `run` for a mutating configuration in plan mode
- **THEN** the call fails with the disabled-in-plan-mode error, naming the configuration and the modes it is available
  in, without a permission request and without executing the command

#### Scenario: A mutating configuration runs prompt-free in build and bash mode

- **WHEN** the model calls `run` for a mutating configuration in build mode or in bash mode
- **THEN** the configuration executes without a permission request

### Requirement: Arguments reach the command as positional parameters
The model's `args` array SHALL be delivered as positional parameters at the command's `[args]`
slot, one array element becoming one argv token that is never shell-interpreted. A
configuration without the slot SHALL reject a non-empty argument array; an empty array SHALL be
accepted.

#### Scenario: An element with whitespace stays one token
- **WHEN** `args` contains an element with spaces
- **THEN** the command receives it as a single argument

#### Scenario: No slot, no arguments
- **WHEN** the configuration's command has no `[args]` slot and arguments are passed
- **THEN** the call fails naming the configuration

#### Scenario: Shell metacharacters are not interpreted
- **WHEN** an argument contains shell syntax such as `;`, `$` or backticks
- **THEN** it reaches the command verbatim as one argv token

### Requirement: Run-configuration writes need build or bash mode
`create_run_config`, `update_run_config` and `delete_run_config` SHALL be offered only in
build and bash mode, SHALL be mutating (so they ask for permission), and SHALL write the file
atomically.

#### Scenario: Absent in plan mode
- **WHEN** the session runs in plan mode
- **THEN** the write tools are not offered and a call fails as disabled in the current mode

#### Scenario: A write asks for permission
- **WHEN** the model creates a configuration in build mode
- **THEN** a permission request precedes the write

#### Scenario: Writes are atomic
- **WHEN** a write is performed
- **THEN** the file is replaced atomically, never left half-written

### Requirement: The create tool validates name and command
`create_run_config` SHALL reject a blank name with a clean error result, reject a blank
command, and reject a name that already exists.

#### Scenario: A blank name is refused
- **WHEN** the name is blank
- **THEN** the call fails with "Run configuration name must not be blank"

#### Scenario: An existing name is refused
- **WHEN** the name is already defined
- **THEN** the call fails and the file is unchanged

#### Scenario: A blank command is refused
- **WHEN** the command is blank
- **THEN** the call fails and the file is unchanged

### Requirement: The update tool is field-level
`update_run_config` SHALL change only the fields that are provided: an omitted field keeps
its value, a blank command is rejected (never cleared), and an empty description clears the
description. Unknown names SHALL be refused.

#### Scenario: Omitted fields are kept
- **WHEN** only the command is updated
- **THEN** the description is unchanged

#### Scenario: A blank command is rejected
- **WHEN** the update sends a blank command
- **THEN** the call fails and the previous command stays

#### Scenario: Empty description clears
- **WHEN** the update sends an empty description
- **THEN** the entry ends up without a description

#### Scenario: Unknown name
- **WHEN** the update names a configuration that does not exist
- **THEN** the call fails

### Requirement: The delete tool removes one entry
`delete_run_config` SHALL remove exactly the named entry, SHALL refuse an unknown name, and
SHALL leave the other entries untouched.

#### Scenario: Delete keeps the rest
- **WHEN** one of several configurations is deleted
- **THEN** only that entry is gone

#### Scenario: Unknown name
- **WHEN** the delete names a configuration that does not exist
- **THEN** the call fails

### Requirement: The generic file tools cannot write the configuration file

The configuration file SHALL be refused to `write_file`, `edit_file` and `delete_file` and as a
move source or destination, so a rejected change cannot be re-applied without the dedicated tools'
permission prompt. It SHALL remain readable, listable and searchable unless a project rule hides
it. Unknown entry fields SHALL round-trip untouched through the dedicated tools.

#### Scenario: A rejected create cannot be re-applied through edit_file

- **WHEN** a `create_run_config` was rejected and the model tries `edit_file` or `write_file` on the file
- **THEN** the file tool refuses, naming the exclusion rule

#### Scenario: The configuration file is readable

- **WHEN** `read_file` names the configuration file
- **THEN** its content is returned, because reading it is not a way around the dedicated tools

#### Scenario: A project rule may hide the file from the model

- **WHEN** a project rule excludes the configuration file on the read axis
- **THEN** the generic tools omit it from listings and searches, while the dedicated tools keep reading and writing it

#### Scenario: The dedicated tools bypass the policy

- **WHEN** a project rule hides the file and a run-configuration tool is called
- **THEN** the call reads or writes the file directly and succeeds

#### Scenario: Unknown fields survive a write

- **WHEN** an entry carries a field the agent does not model and the entry is updated
- **THEN** the field is still present afterwards

### Requirement: The list tool marks mutating configurations

`list_run_configs` SHALL mark every entry declared mutating as available only in build and
bash mode (a plan-mode restriction), so the model can see the restriction before calling
`run`.

#### Scenario: A mutating configuration is marked

- **WHEN** `list_run_configs` lists a configuration declared mutating
- **THEN** its entry states that it is mutating (available in build and bash only)

#### Scenario: A non-mutating configuration is unmarked

- **WHEN** `list_run_configs` lists a configuration without the flag
- **THEN** its entry carries no mutating marker

### Requirement: The write tools accept the mutating flag

`create_run_config` and `update_run_config` SHALL accept an optional boolean `mutating`
argument, rejecting a non-boolean or explicit `null` value. `create_run_config` SHALL write
`mutating: true` only when the argument is `true`, and omit the key otherwise.
`update_run_config` SHALL set the key when `true`, remove it when `false`, and leave it
unchanged when omitted. Existing blank-command and description rules SHALL stay unchanged.

#### Scenario: Creating a mutating configuration

- **WHEN** `create_run_config` is called with `mutating: true`
- **THEN** the entry is written with `"mutating": true`

#### Scenario: Creating a non-mutating configuration omits the key

- **WHEN** `create_run_config` is called with `mutating` omitted or `false`
- **THEN** the entry is written without a `mutating` key

#### Scenario: Updating the flag

- **WHEN** `update_run_config` is called with `mutating: true` for an existing entry
- **THEN** the entry is written with `"mutating": true`

#### Scenario: Clearing the flag removes the key

- **WHEN** `update_run_config` is called with `mutating: false`
- **THEN** the `mutating` key is removed from the entry

#### Scenario: An omitted flag is unchanged

- **WHEN** `update_run_config` is called without a `mutating` argument
- **THEN** the entry keeps its existing `mutating` value

#### Scenario: A non-boolean flag is rejected

- **WHEN** `create_run_config` or `update_run_config` receives a `mutating` value that is not a JSON boolean (including
  `null`)
- **THEN** the call fails with an argument error and the file is unchanged

### Requirement: The mutating flag marks durable project state changes

A configuration SHALL be marked `mutating` when running it changes durable project state (tracked files, git history,
specs, installed releases), not merely because it writes. A
command whose writes stay in disposable gitignored outputs (build directories, caches,
reports) is not mutating, so plan mode can run it. A command accepting arbitrary
subcommands, such as generic `git [args]`, SHALL be mutating, with read-only queries as
separate configurations.

#### Scenario: The schema description states the durable-state criterion

- **WHEN** the model reads the `mutating` argument description of `create_run_config` or `update_run_config`
- **THEN** it defines mutating as changing durable project state rather than mere writing, so commands that only write
  disposable outputs can stay non-mutating

#### Scenario: A command over arbitrary subcommands is marked mutating

- **WHEN** a project defines a configuration whose command accepts arbitrary subcommands, such as generic `git [args]`
- **THEN** the entry carries `mutating: true` and read-only queries are separate non-mutating configurations
