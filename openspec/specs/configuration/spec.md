# configuration Specification

## Purpose

Defines how the agent is configured: the configuration file and profiles, what a project may
add on top, the API key rule, the permission tiers as configuration, and where session state
lives.

## Requirements

### Requirement: Configuration comes from files only
The effective configuration SHALL be built from built-in defaults, overridden by the selected
`config.json` and then by the project overlay. No environment variable SHALL carry an agent
setting; a `DDR_ACP_AGENT_*` variable SHALL be ignored silently.

#### Scenario: An environment variable changes nothing
- **WHEN** a `DDR_ACP_AGENT_*` variable is set
- **THEN** the effective configuration is unchanged and no warning is printed

#### Scenario: The file wins over the default
- **WHEN** the configuration file sets a value
- **THEN** that value applies instead of the built-in default

### Requirement: The configuration file lives in the XDG config home
The agent SHALL read `$XDG_CONFIG_HOME/ddr-acp-agent/config.json`, falling back to
`~/.config/ddr-acp-agent/config.json`, once at startup.

#### Scenario: The file is read at startup
- **WHEN** the configuration changes after startup
- **THEN** the running agent keeps the values it started with until restarted

### Requirement: A profile selects another configuration file
`--profile <name>` SHALL select `<name>.json` in the configuration directory. The value
SHALL be a bare name (a `.json` suffix is rejected), a selected profile SHALL exist, the name
`default` SHALL be reserved for the implicit default profile, and a missing default file SHALL
mean "all defaults".

#### Scenario: A profile file is selected
- **WHEN** the agent starts with `--profile work`
- **THEN** `work.json` is read

#### Scenario: A suffixed profile is rejected
- **WHEN** the value ends in `.json`
- **THEN** startup fails with a message naming the rule

#### Scenario: A missing profile fails
- **WHEN** the selected profile file does not exist
- **THEN** startup fails instead of silently using defaults

#### Scenario: The default profile name is reserved

- **WHEN** the agent starts with `--profile default`
- **THEN** startup fails with a message naming the reserved name

#### Scenario: No default file means defaults
- **WHEN** no configuration file exists and no profile was selected
- **THEN** the agent starts on the built-in defaults

### Requirement: The parser is strict about values and lenient about unknown keys
A wrongly typed or out-of-range value SHALL fail startup with a message naming the file and the
JSON path. An unknown key in `config.json` SHALL be ignored, so a newer file still works with
an older agent.

#### Scenario: An out-of-range value
- **WHEN** `tools.bash.timeoutSeconds` is `-5`
- **THEN** startup fails naming that path and the accepted range

#### Scenario: An unknown key is ignored
- **WHEN** the file carries a key the agent does not know
- **THEN** startup succeeds

### Requirement: The API key is read from a file only
The key SHALL be resolved from `openRouter.apiKeyFile` first and then from
`<config dir>/openrouter.key`. If neither resolves, startup SHALL fail listing the sources
tried. A key file readable by group or others SHALL be refused, naming its path.

#### Scenario: The configured path wins
- **WHEN** `openRouter.apiKeyFile` names an existing owner-only file
- **THEN** that key is used

#### Scenario: The default location is used
- **WHEN** no key path is configured and the default file exists
- **THEN** that key is used

#### Scenario: No key fails startup
- **WHEN** no key file resolves
- **THEN** startup fails listing the paths tried

#### Scenario: A too-open key file is refused
- **WHEN** the key file is readable by others
- **THEN** startup fails naming the file

### Requirement: The behaviour switches have validated defaults

The agent SHALL apply these defaults and reject invalid values: `openRouter.defaultModel`
(`openrouter/auto`), `openRouter.baseUrl`, `openRouter.autoThroughputSorting` (enabled),
`tools.maxTurnRequests` (100, at least 1), `tools.fsProxy` (enabled),
`tools.bash.timeoutSeconds` (600, 1 to 3600), `tools.webFetch.allowPrivate` (disabled),
`tools.agentsMdBudget.lines` (500, at least 1), `tools.agentsMdBudget.kib` (48, at least 1)
and `mcp.trustAnnotations` (enabled).

#### Scenario: The defaults apply

- **WHEN** no configuration file exists
- **THEN** the agent runs with the documented defaults

#### Scenario: A zero iteration budget is refused

- **WHEN** `tools.maxTurnRequests` is 0
- **THEN** startup fails naming the minimum

#### Scenario: An unusable size budget is refused

- **WHEN** `tools.agentsMdBudget.lines` or `tools.agentsMdBudget.kib` is 0
- **THEN** startup fails naming that path and the minimum

#### Scenario: No budget field means the default budget

- **WHEN** the configuration sets one budget field and omits the other
- **THEN** the omitted field keeps its default, so 500 lines and 48 KiB apply unless overridden

### Requirement: The permission tiers are configuration
`permissions.readableDirectories` and `permissions.writableDirectories` SHALL hold absolute
paths, never `/`, with a trailing slash normalized away. `permissions.unlistedPaths` SHALL
accept `prompt` (default) and `deny`.

#### Scenario: Invalid entries are refused
- **WHEN** a tier entry is relative or `/`
- **THEN** startup fails naming the entry

#### Scenario: A trailing slash is normalized
- **WHEN** an entry ends with `/`
- **THEN** it names the same directory as without it

#### Scenario: A missing directory only warns

- **WHEN** a configured directory does not exist or is not a directory
- **THEN** a warning naming the configuration file is logged, the entry is ignored, and the agent starts

### Requirement: Session state lives in the XDG state home

Session records SHALL live under `$XDG_STATE_HOME/ddr-acp-agent/sessions/<profile>/`,
falling back to `~/.local/state/ddr-acp-agent/sessions/<profile>/`, one file per
session, where `<profile>` is the selected profile name or `default` when no profile was
selected. Records directly in the legacy shared `sessions/` directory or below
`profiles/<profile>/sessions/` SHALL NOT be read.

#### Scenario: The state home is honoured
- **WHEN** `XDG_STATE_HOME` points at a directory
- **THEN** records are written below it, under the active profile's directory

#### Scenario: No profile selects the default store

- **WHEN** the agent starts without `--profile`
- **THEN** its session records live under `.../ddr-acp-agent/sessions/default/`

#### Scenario: A selected profile owns its store

- **WHEN** the agent starts with `--profile work`
- **THEN** its session records live under `.../ddr-acp-agent/sessions/work/`

#### Scenario: The legacy shared store is ignored

- **WHEN** a record exists directly in the former `.../ddr-acp-agent/sessions/` directory
- **THEN** no profile lists or loads it

#### Scenario: The previous profile-tree store is ignored

- **WHEN** a record exists only in `.../ddr-acp-agent/profiles/<profile>/sessions/`
- **THEN** no profile lists or loads it

### Requirement: The project overlay overrides the AGENTS.md budget field by field

A `tools.agentsMdBudget` group in the project overlay SHALL override the inherited budget one
field at a time: a present `lines` or `kib` replaces that field, an absent one keeps the
inherited value, and an empty group changes nothing. The value rules SHALL be the global
file's, so a value below 1 SHALL fail startup. The result SHALL be the effective budget.

#### Scenario: A partial override keeps the inherited field

- **WHEN** the global file sets 500 lines and 48 KiB and the project file sets only `lines` to 300
- **THEN** the effective budget is 300 lines and 48 KiB

#### Scenario: An empty group inherits everything

- **WHEN** the project file carries `"agentsMdBudget": {}`
- **THEN** the effective budget is the inherited one, unchanged

#### Scenario: An unknown budget field is refused

- **WHEN** the project file sets `tools.agentsMdBudget.bytes`
- **THEN** startup fails naming that key and naming the fields the group defines

### Requirement: The configuration files are described by a published JSON Schema

The repository SHALL publish draft-07 JSON Schema documents for the global configuration file, the
project overlay and the project MCP declaration at stable URLs. Each schema SHALL accept exactly the
keys and value rules its parser applies: the global schema names every key with its default, range
and enum yet permits unknown keys, while the overlay and project MCP schemas are closed to exactly
the keys their parsers refuse.

#### Scenario: The published global schema matches the parser

- **WHEN** the schema is resolved from its published URL
- **THEN** it declares draft-07 and a document generated from it parses through the configuration parser unchanged

#### Scenario: A new configuration key cannot outrun its schema

- **WHEN** a configuration key is added to the parser without a schema entry
- **THEN** the test suite fails

#### Scenario: The overlay schema mirrors the refusals

- **WHEN** the overlay schema is applied to a project file
- **THEN** it accepts `permissions.*`, `tools.agentsMdBudget` and `$schema` and rejects every other key, exactly as the parser does

#### Scenario: The project MCP schema mirrors the refusals

- **WHEN** the project MCP schema is applied to an MCP declaration
- **THEN** it requires `mcpServers`, accepts `$schema` and the three server shapes and rejects every other key or type,
  exactly as the parser does

### Requirement: A configured directory that cannot be used is warned and ignored

A `permissions.readableDirectories` or `permissions.writableDirectories` entry that does not
exist or is not a directory SHALL produce a warning naming the source configuration file and be
ignored: it SHALL NOT become a trust root, SHALL NOT be listed in the system prompt and SHALL
NOT be mounted. The check SHALL run when its source is resolved - at startup for the global
file, on every session for the project overlay.

#### Scenario: A missing global directory warns and is ignored

- **WHEN** the global file names a directory that does not exist
- **THEN** a warning naming that file is logged and the path is not a trust root and is absent from the system prompt

#### Scenario: An entry that is not a directory warns and is ignored

- **WHEN** a tier entry points at a regular file
- **THEN** the warning says it is not a directory and the entry is ignored like a missing one

#### Scenario: The project overlay warns per session

- **WHEN** a project overlay names a directory that does not exist
- **THEN** each session resolving that overlay logs a warning naming the overlay file and starts without that grant

#### Scenario: A directory appearing later stays untrusted

- **WHEN** a configured directory was missing at resolution and is created afterwards
- **THEN** it stays ignored until its source is resolved again - at the next startup for the global file, at the next
  session for the overlay

### Requirement: The project overlay is resolved per session

`.ddr-acp-agent/config.json` in the session's cwd SHALL be resolved at session creation, load and
resume; the launch directory SHALL NOT be consulted. The file MAY contain only `permissions.*`,
`tools.agentsMdBudget` and `$schema`; any other or unknown key SHALL fail that session, naming
where the key belongs. Directory lists SHALL union with the global lists, `unlistedPaths` SHALL
replace the global value, and a named directory SHALL be absolute and not `/`.

#### Scenario: The overlay adds a directory

- **WHEN** the project file lists an extra readable directory
- **THEN** that directory is trusted for the session without changing the global file

#### Scenario: The overlay follows the session

- **WHEN** the agent was launched in one directory and a session is opened on a project that
  carries an overlay
- **THEN** that project's grants apply to the session, whatever the launch directory holds

#### Scenario: The launch directory is not a configuration input

- **WHEN** the launch directory carries an overlay that the session's directory does not
- **THEN** it changes nothing for the session, so a client that launches the agent in a cache
  directory configures nothing by accident

#### Scenario: A non-permission key is refused

- **WHEN** the project file sets a tool or model setting outside its `tools.agentsMdBudget` group
- **THEN** the session fails naming the key and its home

#### Scenario: An unknown key is refused

- **WHEN** the project file carries a key the overlay does not define
- **THEN** the session fails

#### Scenario: An editor directive is accepted

- **WHEN** the project file carries a top-level `$schema` string
- **THEN** the session is created and the directive changes no configuration

#### Scenario: A malformed editor directive is refused

- **WHEN** the project file carries a `$schema` that is not a string
- **THEN** the session fails naming that key

#### Scenario: A missing directory warns and is ignored

- **WHEN** the project file names a directory that does not exist or is not a directory
- **THEN** a warning naming the overlay file is logged, the entry grants no access, and the session starts

#### Scenario: The overlay is a file-tool exclusion

- **WHEN** the model tries to write, delete or move the overlay file
- **THEN** the file tools refuse it, so a grant cannot be re-applied or withdrawn without the user

#### Scenario: The overlay file is readable

- **WHEN** the model reads the overlay file
- **THEN** its content is returned, because reading a grant file bypasses no prompt

#### Scenario: A widened tier can pull in a chain root

- **WHEN** the overlay adds a readable directory that contains the session cwd
- **THEN** that directory's `.aiignore` joins the cwd's exclusion chain, because widening trust widens the chain

#### Scenario: A legacy overlay location is ignored

- **WHEN** a project holds only `.ai/ddr-acp-agent.json` and no `.ddr-acp-agent/config.json`
- **THEN** the session is created and the legacy file grants nothing

### Requirement: The sandbox group controls command cache sharing

The only recognized key in the global `sandbox` group SHALL be `mountCaches` (boolean, default
`true`), controlling cache-related sharing in the per-command sandbox. The agent SHALL read it; the
project overlay SHALL NOT set `sandbox`. Other keys SHALL follow the global unknown-key rule.

#### Scenario: Cache sharing is enabled by default

- **WHEN** `sandbox.mountCaches` is absent
- **THEN** the command sandbox shares eligible tool and Gradle caches and any real Android SDK/user home under the
  existing view rules

#### Scenario: The switch disables command cache sharing

- **WHEN** the global configuration sets `sandbox.mountCaches` to `false`
- **THEN** no cache-related mount or variable is composed for `bash` or `run`, including Gradle, the Android SDK and the
  Android user home

#### Scenario: A wrongly typed switch fails startup

- **WHEN** `sandbox.mountCaches` is not a boolean
- **THEN** startup fails naming `sandbox.mountCaches`

#### Scenario: An unrecognized sandbox key is ignored

- **WHEN** the global file carries an unrecognized `sandbox` key with any JSON value alongside a valid `mountCaches`
- **THEN** startup succeeds, that key and its value have no effect, and `mountCaches` still applies

#### Scenario: The project overlay cannot set the group

- **WHEN** a project overlay carries a `sandbox` group
- **THEN** the session fails naming `sandbox` as a global-only key
