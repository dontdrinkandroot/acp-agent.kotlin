# system-prompt Specification

## Purpose

Defines what the agent tells the model before it works: the assembled system prompt, the
mode status messages in the conversation, injected project instructions and the run
configurations it may execute.

## Requirements

### Requirement: The system prompt is mode-invariant
The system prompt SHALL NOT state the current mode. It SHALL carry a static table of what
the modes mean and SHALL state that the current mode and its tools are given in a status
message in the conversation.

#### Scenario: No current mode in the prompt
- **WHEN** the same session runs a plan-mode turn and a build-mode turn
- **THEN** the system prompt text is the same in both

#### Scenario: The modes table explains the modes
- **WHEN** the prompt is assembled
- **THEN** it describes plan as read-only, build as read-write and bash as build plus a permission-gated shell

### Requirement: The system prompt carries the session facts
The system prompt SHALL name the agent, the agent build (`<sha>` or `<sha>-dirty`), the
session working directory and today's date.

#### Scenario: Build and cwd are stated
- **WHEN** the prompt is assembled for a session
- **THEN** it carries the agent build identifier and the session cwd

### Requirement: The system prompt is rebuilt for every iteration
The system prompt SHALL be assembled per model iteration, re-reading the project
instructions and the run configurations from local disk each time, so mid-session edits to
either apply.

#### Scenario: A mid-session AGENTS.md edit applies
- **WHEN** the project instructions file changes between two turns
- **THEN** the next request carries the new text

#### Scenario: A mid-session run-configuration edit applies
- **WHEN** a run configuration is created or changed between two turns
- **THEN** the next request lists the new command

### Requirement: Project instructions are injected as a dedicated section
`<cwd>/AGENTS.md` SHALL be injected under the heading `## Project Instructions (from
AGENTS.md)`. A missing file SHALL be ignored silently and a read error SHALL be logged
without failing the turn.

#### Scenario: Instructions are injected
- **WHEN** the session cwd holds an AGENTS.md
- **THEN** its content appears in the request under that heading

#### Scenario: A missing file is ignored
- **WHEN** the session cwd holds no AGENTS.md
- **THEN** the request carries no project-instructions section and the turn runs normally

### Requirement: Run configurations are listed with name, command and description

The system prompt SHALL list every run configuration of `<cwd>/.ddr-acp-agent/run.json` as name,
command and optional description, plus how to execute one (config name, optional argument
array). A configuration declared `mutating` SHALL be marked as available only in build and
bash mode. An absent or unreadable file SHALL leave the section out.

#### Scenario: Configurations are listed
- **WHEN** the project defines run configurations
- **THEN** each appears with its command, and configs with a description show it

#### Scenario: No configurations, no section
- **WHEN** the project has no run configuration file
- **THEN** the prompt carries no run-configuration section

#### Scenario: A mutating configuration is marked

- **WHEN** a configuration is declared `mutating`
- **THEN** its listed entry states that it is mutating (available in build and bash only)

### Requirement: Trusted paths are rendered from the access tiers
When read or write tiers are configured, the prompt SHALL list the trusted paths: the
working directory as implicitly readable and writable, the read-only tier as available in
every mode, and the write tier as available in build and bash mode. When unlisted paths are
denied, it SHALL state that paths outside every tier are refused without a prompt. Only
effective entries SHALL be listed.

#### Scenario: Tiers are listed
- **WHEN** readable and writable directories are configured
- **THEN** the prompt lists each tier under its mode availability

#### Scenario: The deny policy is stated
- **WHEN** `permissions.unlistedPaths` is `deny`
- **THEN** the prompt states that paths outside the tiers are refused and that the user must extend the configuration

#### Scenario: No tiers, no section
- **WHEN** neither tier is configured
- **THEN** the prompt carries no trusted-paths section

#### Scenario: An ignored directory is not listed

- **WHEN** a readable or writable tier entry does not exist or is not a directory
- **THEN** the prompt never names that path, while the remaining effective entries are listed

### Requirement: Excluded files are announced with their escape hatch

The prompt SHALL state the exclusion mechanism and give one escape hatch per policy file. It SHALL
name no rule, no chain root or list of the files in force and never a refusal, and it SHALL render
unconditionally and stay byte-identical across rule-file edits. The stated mechanism SHALL be
complete enough to explain a refusal: an excluded directory keeps its content out of reach, so a
nearer rule re-admitting a child of it does not lift the exclusion.

#### Scenario: Exclusions are announced

- **WHEN** the prompt is assembled
- **THEN** it states that a rule file governs its own directory's contents, that the chain runs from
  the outermost trusted directory to the judged path's parent, that the nearest deciding rule wins
  and within one file the last matching line does, that `!pattern` re-admits, that a rule below an
  excluded directory cannot lift it, that a rule never applies to its own directory, that a path
  outside every trusted directory has no project rules, and that an edit applies from the next turn
    - all without naming a rule

#### Scenario: One escape hatch per policy file

- **WHEN** the prompt describes the policy files
- **THEN** it says `.aiignore` is never writable and is edited by the user, `.ddr-acp-agent/run.json`
  is managed by the run-configuration tools, and `.ddr-acp-agent/config.json` and
  `.ddr-acp-agent/mcp.json` are edited by hand

#### Scenario: No rule is named, not even a code default

- **WHEN** the prompt is assembled
- **THEN** `.env*.local` and every project pattern are absent, so only a tool call's refusal names the deciding rule

#### Scenario: The section renders unconditionally

- **WHEN** a session has no rule files at all
- **THEN** the mechanism section still renders, because it depends on no rule set

#### Scenario: A rule-file edit leaves the prefix byte-identical

- **WHEN** an `.aiignore` is edited between turns
- **THEN** the rebuilt prompt is byte-identical, because it names neither a rule nor a chain file's location

#### Scenario: A broken rule file surfaces in the call, not the prompt

- **WHEN** a rule file cannot be parsed
- **THEN** the prompt renders unchanged and the failing tool call names the file and line

### Requirement: The mode status message is written once per governing mode
A mode status message SHALL state the mode, its semantics and the tools available in it. It
SHALL be written to the conversation at prompt start, and only when the governing mode differs
from the last indicated one, so the model sees exactly one message per mode that actually
governs a turn.

#### Scenario: The first prompt states the mode
- **WHEN** a fresh session receives its first prompt
- **THEN** one mode status message precedes the user message

#### Scenario: Repeated flips coalesce
- **WHEN** the mode is switched several times without a prompt in between
- **THEN** the next prompt carries one status message, for the latest mode

#### Scenario: A switch back writes nothing
- **WHEN** the mode is switched to another mode and back before the next prompt
- **THEN** no new status message is written

#### Scenario: The status message names the mode's tools
- **WHEN** the mode is build
- **THEN** the message lists the tools available in build mode

### Requirement: The indicated mode is restored from the trail
A restored session SHALL take the last indicated mode from its conversation's mode status
messages, so a mode that governed a turn is not re-announced. A record without any such
message SHALL get one at its next prompt.

#### Scenario: A restored trail is not doubled
- **WHEN** a session whose trail ends with its current mode's status message is loaded and prompted
- **THEN** no additional status message is written

#### Scenario: A legacy record self-heals
- **WHEN** a record carries no mode status message
- **THEN** the next prompt writes one for the governing mode

### Requirement: The prompt carries plan guidance in every mode
The system prompt SHALL state that `update_plan` is available in every mode and that a plan
outlives mode switches and turns, and SHALL instruct the model when to use it: for three or
more distinct steps, many tool calls or an explicit request, never for single-step work or as
padding.

#### Scenario: Plan usage is guided
- **WHEN** the prompt is assembled
- **THEN** it states the plan's availability in every mode and the trigger for using it

### Requirement: The prompt guides the plan's lifecycle
The system prompt SHALL instruct the model to keep the plan live - exactly one entry
`in_progress`, entries marked `completed` as soon as they are done - and to revise it when the
work changes: add discovered steps, drop unnecessary ones, split a coarse one, reorder. It
SHALL state that a plan no longer matching the work is a defect, that finished entries are
consolidated into one completed entry per theme, and that closing the turn requires nothing
left `in_progress`.

#### Scenario: The lifecycle rules are stated
- **WHEN** the prompt is assembled
- **THEN** it requires one `in_progress` entry, immediate completion, revision on change, consolidation and an empty `in_progress` list at turn end

#### Scenario: Plan mode hands back the settled plan
- **WHEN** the session runs in plan mode
- **THEN** the prompt states that the settled plan is what the turn hands back

### Requirement: The prompt states that the plan has no blocked status
The system prompt SHALL state that the plan has no `blocked` status, so a blocker is reported
in the reply instead of being encoded as a status.

#### Scenario: The missing status is stated
- **WHEN** the prompt is assembled
- **THEN** it states that no `blocked` status exists and that blockers go into the reply

### Requirement: The prompt forbids restating a plan it already sent
The system prompt SHALL forbid repeating a plan that `update_plan` already delivered, because
the client renders it; the reply summarizes what changed and what comes next instead.

#### Scenario: Restatement is forbidden
- **WHEN** the prompt is assembled
- **THEN** its communication rules forbid repeating a just-sent plan

### Requirement: The command view is stated in one line

Unless the agent was started with `--no-inner-sandbox`, the prompt SHALL state in one line that
shell commands reach the working directory, the trusted paths and the tool caches, with a private
home that holds no host files and no host-private paths. It SHALL name no mechanism, helper, mount
operation or hidden path, and SHALL state nothing when the flag is given.

#### Scenario: A configured sandbox is stated

- **WHEN** the agent was not started with `--no-inner-sandbox`
- **THEN** the prompt carries one line saying that shell commands see the working directory, the
  trusted paths and the tool caches

#### Scenario: A disabled sandbox is not stated

- **WHEN** the agent was started with `--no-inner-sandbox`
- **THEN** the prompt carries no such line, because it would be false

#### Scenario: No mechanism is named

- **WHEN** the line is rendered
- **THEN** it names neither the sandbox helper, a mount operation, nor a list of hidden paths

#### Scenario: The line does not drift

- **WHEN** a rule file is edited between two turns
- **THEN** the line stays byte-identical, because it restates no rule
