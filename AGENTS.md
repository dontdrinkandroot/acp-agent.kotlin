# AGENTS.md

Guidance for AI coding agents working in this repository.

## Project overview

This repository (`acp-agent.kotlin`) holds `acp-agent`, a coding agent that talks to JetBrains
IDEs exclusively over the **Agent Client Protocol (ACP)** - JSON-RPC 2.0 / NDJSON over stdio.
There is **no GUI/TUI**: the IDE launches the agent as a subprocess and drives it via
`stdin`/`stdout`. It acts strictly as an ACP **agent** - it only *consumes* ACP, never acts as a
client/IDE, and only *consumes* MCP servers. The target platform is Linux only.

## Tech stack

JVM-only application in a single module (`kotlin("jvm")` + `application`). Main sources in
`src/main/kotlin`, tests in `src/test/kotlin`. All owned versions are centralized in the
version catalog `gradle/libs.versions.toml` (single source of truth; declared versions match
what actually resolves).

| Layer            | Dependency                                                                                                                        | Version                      |
|------------------|-----------------------------------------------------------------------------------------------------------------------------------|------------------------------|
| Kotlin / plugins | `kotlin("jvm")`, `kotlin("plugin.serialization")`, `application` (JDK 25, Gradle 9.8.2)                                           | 2.4.21                       |
| Dep update check | `io.github.ben-manes.versions` (project plugin via catalog; `dependencyUpdates`)                                                  | 0.67.0                       |
| ACP              | `com.agentclientprotocol:acp`                                                                                                     | 0.36.0                       |
| MCP              | `io.modelcontextprotocol:kotlin-sdk-client`                                                                                       | 0.16.0                       |
| HTTP             | ktor client (CIO engine), ktor-client-encoding (gzip/deflate for `web_fetch`)                                                     | 3.6.1                        |
| HTML parsing     | jsoup (HTML -> line-based text for `web_fetch`; zero runtime deps)                                                                | 1.23.2                       |
| Media            | `org.apache.pdfbox:pdfbox` (PDF page rasterisation), `com.twelvemonkeys.imageio:imageio-webp` (WebP decode; pure Java, read-only) | 3.0.8 / 3.15.3               |
| Coroutines       | kotlinx-coroutines-core                                                                                                           | 1.11.0 (declared + resolved) |
| IO               | kotlinx-io-core                                                                                                                   | 0.9.2                        |
| JSON             | kotlinx-serialization-json                                                                                                        | 1.12.0 (declared + resolved) |
| LLM wire models  | owned (`llm/models/ResponsesWireModels.kt`, Responses API, no LLM framework)                                                      | -                            |
| UUIDv7 ids       | com.github.f4b6a3:uuid-creator (zero deps; `UuidCreator.getTimeOrderedEpoch()`)                                                   | 6.1.1                        |
| Logging          | kotlin-logging via slf4j-simple                                                                                                   | 8.0.4 / 2.0.20               |

`8.0.4` is pinned explicitly: ktor/ACP pull 7.0.0 and older 8.x, and 8.0.4 carries the
banner-suppressing API.

## Boundaries (do not silently change)

If a boundary looks contra-productive, overcomplicated or blocking, say so instead of working
around it. Each names the capability spec that owns it (`openspec/specs/<name>/spec.md`).

- **stdout carries the protocol.** Every byte must be an ACP JSON-RPC line; all logging goes to
  stderr (`agent-process`, plus the pitfall below).
- **`terminal/*` is not implemented on purpose.** The agent runs its own processes instead of
  delegating to the client's terminal and keeps ignoring the `terminal` capability.
- **Permissions are decided by path, never by trust** - cwd, the matching directory tier or (for
  reads) the scratch dir; `unlistedPaths = deny` refuses instead of prompting (`permissions`).
- **A project's grants belong to the session, not to the process.** `config.json` is read once at
  startup; the overlay (`.ddr-acp-agent/config.json`) and the project MCP declaration (`.ddr-acp-agent/mcp.json`) are
  resolved per session from the **session cwd**, because a client
  may launch the process anywhere (JetBrains: its cache tree). The legacy `.ai/ddr-acp-agent.json`
  and `.ai/run.json` paths are ignored (no fallback). The launch directory is no configuration
  input; a broken overlay or MCP declaration fails that session, never the process (`configuration`, `mcp-consumption`).
  A missing or non-directory configured tier entry is warned
  about and ignored in both files - never a trust root, never in the prompt, reported in `/info`.
- **Exclusions are a second, independent layer** - a path a tier permits can still be excluded
  by the `.aiignore` chain or the code floor, and the chain never changes what runs prompt-free (`file-tools`). The
  prompt states the mechanism and names no rule; only the refusal does.
- **One LLM provider:** OpenRouter's Responses API. `llm/models/ResponsesWireModels.kt` is the
  internal LLM contract; `LlmClient` is transport only (`llm-streaming`).
- **Wire items stay raw.** History items are `JsonObject`s, re-typed only when the typed value
  re-encodes identically, so a restored session replays byte-for-byte (`session-lifecycle`).
- **Reasoning is live-only**: replayed within a turn, cleared on every exit path, never
  persisted (`agent-turn`).
- **The request shape is a negative contract:** no `temperature`, `max_output_tokens`, `store`,
  `previous_response_id`, `include`, `reasoning.context` (`llm-streaming`).
- **The system prompt is a cached prefix.** Caches match a prefix, so a head change re-bills the
  conversation and can re-route OpenRouter's sticky provider (no `session_id` is sent). Durable
  inputs only - build, cwd, date, the configured sandbox mode, AGENTS.md, `.ddr-acp-agent/run.json`, tiers -
  in stable order; per-turn facts (mode, tools, plan) go into the conversation (`system-prompt`).
- **The inner sandbox is not a permission mechanism.** It bounds what a command can *see* (a
  whitelisted mount view, a rebuilt environment), never who may run what: the permission decision
  stays agent-side and precedes execution. Approval never widens the command view; kernel
  hardening and network isolation are non-goals (`inner-sandbox`).
- **No session-record migration; sessions are per profile and prompt-gated.** Old-dialect records fail at their first
  turn; no compat shim (`session-lifecycle`).
  Records live under `$XDG_STATE_HOME/ddr-acp-agent/sessions/<profile>/` (`default` implicit/reserved; earlier layouts
  ignored).
  `persist()` writes only after a user message, so abandoned sessions leave no records (`/info` reports profile+store).

## Conventions

* **We always adhere to Clean Code principles**:
  * **Meaningful Names:** Choose names that reveal intent. A variable or function name should explain why it exists and
    what it does without needing a comment.
  * **Functions Should Do One Thing:** Functions should be small and perform a single task. If you can extract a subset
    of a function into another, it’s doing too much.
  * **DRY (Don't Repeat Yourself):** Eliminate duplication. Every piece of logic should have a single, unambiguous
    representation in the codebase.
  * **Comment on "why" not "how":** Code should explain itself. Use comments only when you cannot express intent through
    code or to explain "why" (business logic), never "how." Make sure the "why" is always clear so when looking at the
    code again the intent is clear either through the code or comments.
  * **The Boy Scout Rule:** Leave the code slightly better than you found it, but keep changes related to the requested
    task.
* **We always adhere to SOLID principles**:
  * **Single Responsibility (SRP):** A class should have only one reason to change.
  * **Open/Closed (OCP):** Software entities should be open for extension but closed for modification.
  * **Liskov Substitution (LSP):** Subtypes must be substitutable for their base types.
  * **Interface Segregation (ISP):** No client should be forced to depend on methods it does not use.
  * **Dependency Inversion (DIP):** Depend on abstractions, not concretions.
* **We use test-driven development by default**, in small red→green→refactor cycles writing tests first.
  Do not write multiple tests at once, always one test, then implementation, then refactor.
  The tests are documenting our specification and expectations.
  If a test would be overly complicated, ask the user first if it is worth it.
* Use Kotlin sugar to make the code more readable.
* When fixing bugs add regression tests if reasonably possible.
* `_meta: JsonElement?` is threaded through every ACP model type exactly as the SDK does.
* **Never commit without the user requesting it**: never run `git commit`
  (or otherwise write to git history, e.g. `git push`, `git tag`) unless the
  user explicitly asks. The generic `git` run config is mutating (build/bash
  only, any subcommand); read-only inspection uses the fixed non-mutating
  `git_status`/`git_diff`/`git_diff_staged`/`git_log`/`git_show` configs.
* **Commit messages: a one-line description plus a one-paragraph body**:
  `<type>(<scope>): <summary>` (optionally ending in `(closes #N)` / `(fixes #N)`), a
  blank line and one prose paragraph - no further paragraphs (e.g. `fix(tools): keep .git out of
  tree-mutation diff evidence (fixes #79)`).
* **Backward compatibility is not a constraint**: This project is evolving rapidly; backward compatibility (including
  for sessions) is not a primary consideration during ongoing development—the only requirement is to keep
  users appropriately informed.
* **Mental load**: Consider the user's mental load. Avoid walls of text; use compact, concise, clear phrasing and
  include brief examples when they help with understanding.
* **Fact checking**: Verify facts and assumptions instead of guessing or relying on possibly outdated (training) data.

## Building / running

Dev loop: `./gradlew compileKotlin` / `compileTestKotlin` -> `test` (unit + black-box e2e) ->
`build` (the definition of done). Drive it through the `run` configurations: they wrap these and
`.ddr-acp-agent/scripts/show-test-failures.sh` in `timeout` (180s fast loop / single class, 300s
`build`/`test`), so a hung daemon surfaces as a timeout. The configurations are **not listed
here** - they are rendered into the system prompt from `<cwd>/.ddr-acp-agent/run.json` per turn, so `run` is
the source of truth; manage them with the `*_run_config` tools, and read the assembled prompt
with `system_prompt` (`agent/SystemPromptDump.kt`).

Launch and install paths (checked in, the only supported ones; the arguments are
`--profile <name>` and the repeatable `--no-sandbox`, everything else comes from the selected
`config.json`):

- `bin/build-agent` — `installDist`, then installs the result as a new, immutable release under
  `dist/agent/<label>/` and flips the `current` symlink atomically. The only builder; rerun it
  after changing the sources (run configuration `install_agent`).
- `bin/acp-agent` — the only launcher: resolves, leases and execs the installed release; never
  builds. Its `bash`/`run` commands run inside the **inner sandbox** (a per-command `bwrap` mount
  view; `--no-sandbox` turns it off). The agent process, file tools and MCP servers are not wrapped.

`bin/agent-install.sh` is shared by those two scripts (install root, resolve, PID lease, install,
prune). A launch without an installed release fails naming `./bin/build-agent`. `bwrap` is resolved
from `PATH`; an inherited `PATH` without a usable helper is a hard, named failure (`The inner
sandbox cannot be used`), never a silent direct-run fallback.

**Shutdown**: `runAgent` waits for `Transport.State.CLOSED`, then cancels pending incoming
requests, flushes live sessions (`persistAllSessions`), then closes the protocol - deliberately
not driven from the transport's `onClose` (`agent-process`).

## Tool Usage

* **Web research**: use `web_search_exa` then `web_fetch_exa` for anything you are unsure about -
do not guess, and verify API contracts, library versions and upstream behavior against primary
sources (cite what you checked).
* **GitHub issues**
  * Always set the **issue type** (`Bug` / `Feature` / `Task`).
  * Every **bug** additionally gets the **`Priority`** field (`Low`, `Medium`, `High`, `Urgent`)
  * Avoid redundant labels (like "bug" for a bug).
  * **Proactively create issues for newly discovered bugs** — file them, don't just mention them.
  * GitHub issues are the sole issue tracker.
  * When adding an issue, make sure it is not duplicated.
  * This is a public repo, so make sure no sensitive information is exposed.

## Layout

The package is the map - read `net.dontdrinkandroot/acpagent/<package>` before trusting any
summary here; observable behaviour is under `openspec/specs/`, one-off detail in KDoc.

- `Main.kt`, `BuildInfo.kt` - logging setup + strict argument parsing, `runAgent` (transport,
  registries, session factory, shutdown flush), build hash + version.
- `config/` - strict `config.json` parsing, `--profile`, project overlay and MCP declaration, key
  resolution, XDG.
- `llm/` - the Responses-API transport (hand-rolled SSE scan), owned wire models,
  `ChatCompleter`; `providerrouting/` - auto routing and its endpoints cache.
- `agent/` - the session: record/store, cross-process writer lease (`ProcessIdentity.kt`,
  `SessionWriterGuard.kt`), state, mode machine, prompt runner, tool-call executor, system
  prompt, permission policy, replay, Air extensions (`AirExtensions.kt`), terminal channel
  (`TerminalChannel.kt`), `/info`, `/compact`.
- `mcp/` - MCP consumption (stdio, streamable HTTP, classic SSE) and tool bridging.
- `mounts/` - the read-only mount inputs the command view renders (host facts, host probes, the
  tool-cache table + validation, Gradle leaf resolution, Android SDK and Android user home). The
  Android user home (`ANDROID_USER_HOME`, default `$HOME/.android`) holds the debug keystore and
  `adbkey`; adb ignores `ANDROID_USER_HOME` and reads only `$HOME/.android` (AOSP issue
  264750809), so a relocated preference directory keeps `$HOME/.android` mounted too.
- `tools/` - the tool set + `ToolRegistry`/`ToolCatalog`, `FileStore`, walkers, caps, exclusion
  and diff policies; media tools (`read_image`/`read_pdf`, magic-byte formats, image
  normalisation, PDF rendering), `ToolMedia`; the inner sandbox (`InnerSandboxView` composer,
  `CommandSandbox` probe, `CommandRunner` spawn seam, `ExclusionWalk`, `SessionTempDirectory`).
- `src/test/.../e2e/` - the black-box harness and its mocks; `src/test/.../launcher/` - the
  wrapper and install/prune contract; `src/test/.../spec/` - `SpecPinsTest`, the gate over the
  OpenSpec pin index.
- `bin/` - the launch wrapper, release builder and install helper; installs land in gitignored
  `dist/agent/`.
- `schemas/` - the published draft-07 JSON Schemas of `config.json`, the project overlay and project
  MCP declaration, gated against their parsers by `ConfigSchemasTest` (a new key needs both sides).
- `.ddr-acp-agent/run.json`, `.ddr-acp-agent/scripts/` - run configurations and `show-test-failures.sh`.
- `README.md` - user-facing docs; `openspec/` - the behaviour specs and in-flight changes.

## Specs (OpenSpec)

`openspec/specs/<capability>/spec.md` is the agreed behavior - the source of truth for what the
agent does. `openspec/changes/<name>/` is one unit of work: `proposal.md` (why, what, which
capabilities), `specs/<capability>/spec.md` as a **delta**, optional `design.md` (only real
decisions), `tasks.md`. `specs/` is written **only** by archiving - never edit it by hand during a
change, and never restate unchanged requirements in a delta.

Drive the CLI through the `spec_*` run configurations (`spec_list`, `spec_status`,
`spec_instructions`, `spec_validate` read; `spec_new_change`, `spec_archive` mutate); the folder
is plain Markdown, so `list_dir`/`read_file` also answer "which artifact is next".
`openspec/changes/archive/` is gitignored - an archived change stays local: its decisions are
merged into `openspec/specs/`; durable reasoning belongs in the change's `design.md`, here, or KDoc.

Workflow: GitHub issue -> *propose* writes the change folder, no source code -> user reviews ->
*apply* works `tasks.md`, ticking each box -> archive, close the issue with a comment on the
chosen approach. While a change is applied, its `tasks.md` is the progress record; `update_plan`
mirrors only the current task group.

`spec_validate` enforces the shape: `#### Scenario:` (four hashes) with a WHEN/GIVEN trigger and
a THEN outcome, requirement text under 500 characters, exact MODIFIED/REMOVED names,
`skip_specs: true` for a change without spec-level effect; in `tasks.md` only a checkbox counts.

Each requirement is pinned by a test, so spec and suite cannot drift apart. The pin lives in the
suite, never in the spec: a test class carries `@Pins("<capability>", "<requirement>")`, and a
`- **Pinned by**` line in a spec is an error because nothing resolves it against the suite. A
requirement no test can hold says why instead - every one of its scenarios carries a
`- **Unpinned**` line behind a known reason (upstream SDK, an environment the suite lacks,
manual validation, judgement). `SpecPinsTest` gates that every requirement is anchored or
explains itself, that every pin resolves to a compiled class running a test, and writes the
index to `build/reports/spec-coverage.md`. It checks that a pin *resolves*, never that it
asserts; `openspec/**/*.md` is a declared `test` input. The gate reads `openspec/specs/` only, so a
renamed or newly added requirement cannot be `@Pins`-anchored while its change is still open -
archive first, then repoint.

## Behaviour map

- **Runtime** - `agent-process` (startup, capabilities, `/info`, shutdown, direct launcher and
  installed releases), `configuration` (files, profiles, parser, key file, XDG, overlay, project
  MCP declaration, command cache sharing), `inner-sandbox` (the per-command view, its environment
  and its unavailability).
- **Sessions** - `session-lifecycle` (create/cwd gate, record, replay, list, title, pairing, end,
  one live writer lease per record),
  `agent-turn` (budget, wind-down, abnormal completions, repeat guard, cancellation),
  `system-prompt`, `prompt-content`, `context-compaction` (manual `/compact`: size-budget cut,
  chunked summarize fold, persisted compaction state + derived model view; history/replay stay
  complete; ACP `compaction_update` is stage 2, blocked on the SDK's v1 API).
- **Models & integrations** - `model-configuration` (options), `llm-streaming` (SSE, request
  shape), `provider-routing` (auto policy), `plan-tracking`, `mcp-consumption` (transports,
  bridging, stdio launch contract, project MCP servers), `air-extensions` (JetBrains Air
  declaration and tier-1 `_meta.jetbrains.air` payloads).
- **Tools** - `file-tools`, `media-tools` (multimodal tool-result channel, `read_image`/
  `read_pdf`, image/PDF normalisation, capability gates), `command-execution` (`bash`),
  `command-output-streaming` (terminal channel for `bash`/`run`), `run-configurations`,
  `web-fetch`, `utility-tools` (`calc`, `get_current_mode`, `check_agents_md_budget`),
  `permissions`, `tool-call-presentation`.

## Testing

Drive the suites through the run configurations: `test` (whole suite), `test_class` (one
class/method via `[args]`; re-links installDist) and `show_failures` (last run's failures).

Unit tests plus a **black-box e2e harness** (`net.dontdrinkandroot/acpagent/e2e`, sharing the
`E2eAgentTest` base): it runs the linked `installDist` agent as a separate OS process with the
real ACP SDK client and a local mock OpenRouter server, pinning the agent's **wire contract**.
The harness configures the agent **exclusively through `config.json`** (isolated
`$XDG_CONFIG_HOME/ddr-acp-agent` with the 0600 `openrouter.key` and a deep-merged config, e.g.
`connect(configJson = """{"tools": {"maxTurnRequests": 3}}""")`); no env-shaped input. A sentinel
(`ACP_E2E_AGENT_SENTINEL`) pins the MCP child-env allowlist, and two system properties wire the
harness (`tasks.test`): `acp.agent.binary` and `acp.test.classpath` (the **test runtime
classpath** - not a worker's `java.class.path`; the stdio MCP mock runs as a separate JVM).

**Tool schema pins**: each local tool pins its `parameters` schema as an encoded string
(`llmWireJson.encodeToString(tool.parameters)`, order-sensitive) in its own test class.
`ToolSchemaTest` checks structure over `ToolCatalog.kt`'s tool lists - pin a new tool in the same
change; `ToolSchemaWireTest` pins the builder.

**Inner-sandbox pin**: `InnerSandboxView`'s composition is pinned the same way -
`InnerSandboxArgvPinTest` holds rows per mount kind, one per namespace flag, one for the mount
order (shallowest destination first, the rank deciding ties, masks last) and the negative
closure "no environment variable selects a mode"; `InnerSandboxViewTest` covers the semantics
on a real fixture tree, `CommandSandboxTest` the probe with a fake helper on a private `PATH`.

**e2e change policy**: e2e scenarios pin the **wire contract** - protocol flow, security
boundaries, session/replay semantics - never internal orchestration (call counts, mock filler,
chunk splits). A behavioral change may update an assertion in the same commit with an equal pin;
an e2e failure without a behavioral change is a test-design smell.

**Inner sandbox in e2e**: the harness disables the layer (`E2eAgentTest.agentArguments()` returns
`--no-sandbox`) because the suite must test the agent, not the host's namespaces; `E2eInnerSandboxTest`
overrides it and skips when no usable `bwrap` exists or it already runs inside a user namespace.

**Manual validation** (outside the run configurations): `lint_scripts` for `bash -n` + `shellcheck`
on the wrapper, release builder and helpers; smoke-test `bin/acp-agent` by piping an `initialize`
request into it (keep stdin open briefly) with the key file in place. Client-side rendering
(`/info`, tool-call titles, media blocks in tool-call content) is verified by hand in the JetBrains
client. For the inner sandbox, compare one real `run` of `compile` with a `--no-sandbox` start.

**ACP SDK upgrade checklist** (`com.agentclientprotocol:acp`): read the release notes and
re-verify against the resolved sources (`sources` unpacks `acp-jvm-<version>/`): (1)
`model/SessionUpdate.kt` - the v1 `SessionUpdate.ToolCall` still has no programmatic `name`
member (checked at 0.36.0), so that absence is pinned on the raw wire only (issue #64); once
the model carries it, emit it (`ToolCallExecutor`, `ReplayUpdates`), drop the rule from
`tool-call-presentation` and close #64; (2) v1 prompt/cancel (one turn at a time per session,
overlapping prompt `-32603`, cancel targets its own turn, cancelled turn answers `CANCELLED`
after `AgentSession.cancel()`; `E2eCancelTest`); `AcpRequestCancelledException` is deliberately
*not* a `CancellationException`; (3) `AgentSupport` - `deleteSession` must keep succeeding for
unknown ids (`AgentSupportImplTest`), `session/list` paging over our `Sequence` (10 +
`nextCursor`, unexercised); (4) JSON-RPC helpers (`AcpExpectedError`, `JsonRpcException`,
`acpFail`, `jsonRpcInvalidParams`, `ACPJson`) stay stable; (5) since 0.36.0 `session/close` is
stable and an unknown or already closed id answers an empty response without calling
`AgentSession.close` (`E2eSessionPersistenceTest`).

## Pitfalls and learnings

- **stdout is the protocol stream**: the only legitimate stdout write is the transport output
  lambda in `Main.kt`. kotlin-logging 8.x prints an "initializing..." banner on first logger
  creation unless `KotlinLoggingConfiguration.logStartupMessage = false` is set first - `main()`
  does this (with `org.slf4j.simpleLogger.logFile=System.err`) before `runAgent` creates the
  first logger; do not move a top-level `val logger` ahead of it.
- **Assistant history items need `id` and `status`.** The Responses input rejects an assistant
  `message` without them: a provider item is captured verbatim, a synthesized one (continue note,
  wind-down summary, interrupted/content-filter note) carries `msg_<uuidv7>` and `status: "completed"` (`PromptRunnerTest`).
- **LLM wire JSON settings are load-bearing.** The shared `llmWireJson` (`llm/LlmWire.kt`) keeps
  `namingStrategy = JsonNamingStrategy.SnakeCase` (without it `call_id`/`output_tokens` silently
  fail to parse), `ignoreUnknownKeys`, `explicitNulls = false`, `encodeDefaults = true`; do not
  create a second `Json`: `LlmResponseGoldensTest` pins the shape, the store reuses the instance.
- **Stale e2e binary**: an IDE test run against an old `installDist` validates stale sources - re-link first.
- **A build must never rewrite the files a running agent loads classes from.** Classes load from
  `lib/*.jar` lazily, so a replaced jar turns the next still-unloaded class into a
  `NoClassDefFoundError` (surfaced as `-32603`, cached for that JVM's life). Hence: `test`/`installDist`
  own `build/install/` (which nothing long-lived runs from), the wrapper execs an immutable
  `dist/agent/` release leased by PID, and only `bin/build-agent` installs.
- **One file-selection grammar** (`tools/GlobGrammar.kt`) serves `grep`'s filter, `glob`'s
  `pattern` and the `.aiignore` rules (`GlobPattern.verdict`, a rule verdict next to `selects`).
  Candidates are the root-relative path plus the cwd-relative one when the root lies inside it; a
  branch without `/` tests the basename, a leading `/` anchors, a leading `!` negates. `.git` and
  symlinks are the only skips by name; a negated branch also prunes a matching directory entry,
  and `.aiignore` is the only ignore file consulted. An exclusion rule anchors at its own file's
  directory (never the cwd); `SearchCounters` renders the one result note (always on empty, else
  what was withheld).
- **The tool boundary has two failure classes.** `executeSafely` converts every non-cancellation
  failure into an error result; `InvalidToolArguments` (`requiredString`/`optionalString`/`rejectNull`)
  keeps its bare text, everything else gets the `"<label>: "` prefix; `ToolTarget.Rejected` means
  only "the policy excluded this path". A tool whose prologue *reads policy* (the `.aiignore`
  chain, via `resolveToolTarget`/`RootedExclusions`) puts it in `toolCall { }` instead, so a broken
  rule file still throws to the executor - pinned by `MoveDirectoryToolTest`.
- **The exclusion policy is one per turn.** `FileAccessExclusions` (`tools/FileAccessExclusions.kt`,
  `tools/AiIgnoreChain.kt`) composes the code floor with the `.aiignore` chain behind one
  `verdict(path, entryKind, axis)`. The chain root is the outermost trusted directory containing
  the path (cwd, both tiers, scratch); a `.aiignore` governs its own directory's contents and a
  broken one throws - cached for the turn, never a silent fallback. The floor is a complete layer
  above the chain (`.env*.local` read+write except `.env.dev.local`/`.env.test.local`, `.aiignore`
  read-only, the session project's `.ddr-acp-agent/` write-only, cwd-scoped: outside-cwd paths
  match bare basename rules only) and outranks `!` re-admission. Policy files are readable but never
  writable; `delete_`/`move_directory` gate on the write axis over every entry (empty excluded
  directories included) before mutating. The ancestor verdict is memoized per directory per turn.
- **A file read at test runtime is not an input by default** - a spec or schema edit would leave
  `test` UP-TO-DATE. `test_fresh` reruns everything; declare the file as an input (as `openspec/**`
  and `schemas/**` do).
- **The launch directory is not the project.** JetBrains launches local agents inside
  `~/.cache/JetBrains/<IDE>/air/acp-process/acp_<agent>`, so project facts come from the session
  cwd (`session/new` or the record). `Config.withProjectOverlay(cwd)` resolves the overlay and
  `readProjectMcpConfig(cwd)` the strict, literal-only MCP declaration before any host write; a
  broken one fails that session (`-32603`, naming the file), not the process. Sandbox tiers are
  per-session facts (`InnerSandboxSession`), never `InnerSandboxBase` ones.
- **The inner sandbox composes per command, off the handler and under a deadline.** `composeInnerSandboxView` (`tools/InnerSandboxView.kt`) stays pure; the walk builds its *own* `FileAccessExclusions` (a per-turn instance would break the "rule edit applies from the next command" cadence). `<state dir>/empty-mask` and `<scratch>/tmp/<sessionId>` are prepared at session assembly (a missing one fails the command naming it); masks come last, cover existing entries only, and a mask's source must never be a bound path. The exclusion walk is cached per session (`ExclusionWalkCache` on `InnerSandboxSession`, default fresh; `walkExcludedPaths` is a fresh cache): a recorded directory node is reused when its `fileKey` + `unix:ctime` (read before listing), walk context and rule-file stamp are unchanged, a changed/created/deleted `.aiignore` invalidates the subtree it governs (ancestor rule files above a walk root whole roots), input changes drop the state, reused nodes still count against the bounds, and any failure commits nothing; a filesystem without `unix:ctime` degrades to the uncached walk. `SandboxedCommandRunner` composes through `SandboxViewComposer` (private daemon pool, bounded await): the SDK serializes every handler on one dispatcher, so a blocking walk there freezes `session/cancel`, `/info` and other sessions, while a stalled mount fails the command at the deadline.
- **The command view is a whitelist, so it fails closed.** A cwd that is the home directory or an ancestor of it is refused by name (its bind would re-expose `~/.ssh` and friends); a missing mount source, a broken `.aiignore`, an unreadable directory or a walk bound (100,000 directories, 1,000,000 entries, 10 s) fails the command instead of widening or narrowing the view. The walk skips the write axis on read-only tiers, stats each entry once and sorts once; `--no-sandbox` is the only escape (a startup argument, never an env variable).
- **Command output streams in the turn coroutine, never from a reader thread.** A `flow { }`
  collector rejects emissions from another coroutine; `ProcessRunner.run` therefore runs the
  blocking wait and drain in child coroutines on `Dispatchers.IO`, feeds decoded chunks over one
  bounded `Channel` and calls its `onOutput` in the caller's context. `ToolContext.commandOutput`
  is the per-call sink (`ToolCallExecutor` binds it via `withCommandOutput`; only `bash` and `run`
  set `isCommandTool`), the key comes from `clientCapabilities._meta` (`agent/TerminalChannel.kt`).
  Chunks are never persisted or replayed (`E2eCommandOutputTest`).
- **`ToolContext.commandRunner` has no default** (like `fileExclusions`): a construction path that
  forgot it must not spawn unsandboxed. `DirectCommandRunner` is the disabled mode,
  `SandboxedCommandRunner` composes via the bounded composer; both share `shellArgv`.
- **One writer lease per session beside the record.** `<sessionsDir>/<id>.lease` (`{pid, start_time,
  boot_id}` via `llmWireJson`) names the holder; `.writer.lock` (OS flock + JVM monitor)
  serialises claim/release. Identity (`ProcessIdentity.kt`): PID + `/proc/<pid>/stat` field 22
  after the last `)` + boot id; dead, reused-PID, other-boot or undecodable leases are stale. A
  live foreign holder answers `-32600` `data.reason: "thread_active_writer"` (`activeWriterRefusal`):
  load/resume before the factory, `prompt`/mode/model/config in `ensureActive()`;
  `SessionState.persist()` skips the write under a foreign live lease. `SessionStore.list()` reads
  only `*.json`, the temp sweep only `session-*.tmp`. `AgentSupportImpl` requires the guard,
  `AgentSessionImpl`/`SessionState` take it optionally; Air learns `sessionWriterGuard` in
  `initialize._meta` (`E2eSessionWriterGuardTest`).
- **Sandbox test fixtures live under `build/`** (never `/tmp`: covered roots and the mount skip
  policy would prune them or make the test depend on the host).
- **Media is a second wire shape, not a second channel.** `function_call_output.output` is a plain
  string for a text-only result (the golden stays byte-identical) and an array of `input_text` +
  `input_image`/`input_file` parts only with media; the shared walker (`llm/WireParts.kt`,
  `agent/MediaWire.kt`) descends message `content` and output arrays for projection, compaction,
  replay and the `input_file` plugin scan. `ModelCapabilities` is fail-closed, read per call;
  `input_file` pins `file-parser`/`native`, never a parser engine. Fixtures: `MediaFixtures.kt`.
- **Compaction counts media at fixed cost** (2,000/image, 8,000/`input_file`; `encodedChars` stays
  literal): the summarize input carries placeholders, the size check compares estimated tokens.
- **JetBrains Air extensions are an opt-in namespace.** `AgentSupportImpl.initialize` parses
  `clientCapabilities._meta.jetbrains.air` once into an `AirClient` (`agent/AirExtensions.kt`) and
  hands it through the session factory; every Air-only key is gated on it, so other clients keep
  the standard wire byte-for-byte. Air keys go through the one `airMeta` builder
  (`_meta.jetbrains.air = {version: 1, ...}` beside sibling keys), never a hand-built object; tier
  1 is mode `kind`, the permission record, MCP marking and `loadReplayEnd`; `rawOutput` is omitted.
- **Gradle build cache can report a false green**: a `FROM-CACHE`/`UP-TO-DATE` run right after a
  test edit can hide failures - distrust a run without a `:test` execution line, use `test_fresh`.
- **ktor client redirect plugin vs. the manual redirect loop**: any client used with `WebFetcher`
  must set `followRedirects = false`; the plugin is on by default, consumes 30x responses itself
  and silently bypasses the per-hop SSRF re-validation.
- **JDK chunked `InputStreamReader` can spin forever**: `reader.read(chunk)` burns 100% CPU on
  zero-char reads (JDK 25; `jstack` shows `RUNNABLE` in `StreamDecoder.read`). The file line
  reader splits on `\n` bytes and decodes per line; take a `jstack` before blaming Gradle.
- **CIO engine request timeout**: the ktor CIO engine applies a default **15s aggregate
  `requestTimeout`** unless disabled (`engine { requestTimeout = 0 }`), silently killing long
  completions (`Request timeout has expired ...` - looks like a server error, is client-side).
  Only SSE-plugin requests are exempt; `LlmClient` disables it and guards with a 120s idle timeout.
- **SDK session state reporting**: `asModeState()` builds the session response from
  `defaultMode` + `availableModes` (not the live `currentMode`), so a restored session must set
  `defaultMode` to its persisted mode.
- **Client-side error surface**: the SDK client rethrows JSON-RPC errors as `AcpExpectedError`
  (message only); agent-side direct calls (unit tests) see `JsonRpcException` for `jsonRpcInvalidParams`.
- **SDK session events and opening rules (0.36.0)**: `ClientSessionOperations.notify` takes a
  `SessionEvent` (`Update` or the client-only `Setup`); agent code calls the `SessionUpdate`
  extension `com.agentclientprotocol.common.notify`. The client refuses a second
  `loadSession`/`resumeSession` for an open or opening id with `IllegalStateException`;
  `currentMode`/`configOptions` are deprecated: track `notify` or read the `setConfigOption` answer.
- **Gradle lock timeout**: `Timeout waiting to lock ...` is an OS *flock*; only `flock -n <lock>
  true` proves contention (idle daemons keep `modules-2.lock` open without holding it). Gradle
  hands a lock over via a **loopback UDP** ping that cannot cross network namespaces - hence the
  command sandbox keeps the host network (gradle/gradle#851). First aid: `./gradlew --stop`;
  nothing flocked = retry, visible holder = wait, flock without process = shared host
  `GRADLE_USER_HOME` (escalate). Never hand-delete a flocked lock file.

## Recipes

- **Add a tool** - implement `AgentTool` (`tools/Tool.kt`: `name`, `description`, JSON-schema
  `parameters`, `kind`, `mutating`, `execute`), register it in `ToolCatalog.kt` (`Main.kt`
  assembles the registry from those lists), add the schema pin and update `openspec/specs/` in
  the same change. `modes` and `targetPath` have defaults (mutating -> build/bash; the `path`
  argument) - override only to deviate. Decode with `requiredString`/`optionalString`/`rejectNull`
  (they raise `InvalidToolArguments`, which `executeSafely`/`toolCall` turn back into the plain
  error text); keep a path/exclusion prologue in `toolCall { }` so a broken `.aiignore` still
  throws, and resolve a path tool's target with
  `resolveToolTarget(...).pathOrReject { return@toolCall it }` (`ToolTarget.kt`) rather than an
  open-coded `when`. A file mutation reports its diff through `originalContent`/`toolResultDiff`
  (`DiffPolicy.kt`) - never its own pre-read `try`/`catch`. For MCP pinning, copy a mock:
  `MockMcpServer` (HTTP), `StdioMcpMockServer` (stdio, separate JVM) or `MockMcpSseServer` (SSE)
  - all three share `LocalHttpServer`, `MockMcpBehavior` and `mcpJsonRpcResponse`.
- **Add a configuration key** - add the nullable field to the matching `ConfigFile` group (and to
  the strict project parser only if the overlay may carry it), resolve its default in
  `Config.load`, then describe it in `schemas/config.schema.json` (and in
  `schemas/project-config.schema.json` for an overlay key) with its default, range and a
  description. `ConfigSchemasTest` fails until both sides agree, so the schema is never a
  stale second source of truth; the README's example and switch table change in the same commit.

## References

* [Agent Client Protocol](https://agentclientprotocol.com/llms.txt)
* [Model Context Protocol](https://modelcontextprotocol.io/llms.txt)
* [OpenRouter](https://openrouter.ai/docs/llms.txt)
* [Kotlin Coding Conventions](https://raw.githubusercontent.com/JetBrains/kotlin-web-site/refs/heads/master/docs/topics/coding-conventions.md)

## Self-Update Instruction

This guidelines file is a living document and MUST be actively maintained by the LLM Agent.

* **Trigger:** Whenever significant changes are made to the project that are related to any information provided here,
  the LLM Agent MUST immediately update this file (`AGENTS.md`) to reflect the current state of the project.
* **Budget:** Keep the file below 500 lines / 48 KiB. Review this budget after every change of this file.
* **Content:**
  * Add any information that could have helped the agent to solve the task more efficiently or in fewer steps.
  * Remove outdated, obsolete, or incorrect information.
  * Ensure all tech stack versions and library names are accurate.
  * Make sure the most important features are clearly documented, but in a compact and concise manner.
  * Keep the project structure up to date so that the most important files and directories are visible at a glance, no
    need to document every file and directory, rather give the Agent a hint of the general project structure and where
    it will find things.
* **No history:** this file documents the current state, not how it came about. Git holds the history, so do not keep
  changelog-style narration (what was removed/renamed/fixed, "previously", "used to", upgrade logs, closed-issue
  recaps). Keep only what still guides a decision: the rationale ("why") of a design choice, boundaries, and the
  constraints a future change must respect. When you touch a paragraph, prune its history in the same edit.
* **Protected:** Never update the "Conventions" or "Self-Update Instruction" section without being explicitly instructed
  to do so.
* **Proactivity:** Do not wait for explicit instructions to update these guidelines if you identify a discrepancy
  between the guidelines and the actual codebase.
