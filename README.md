# acp-agent

A coding agent that plugs into AI-capable IDEs and editors over the
[Agent Client Protocol (ACP)](https://agentclientprotocol.com) — JSON-RPC 2.0 over
stdio, no GUI of its own. The IDE launches it as a subprocess; the agent reads and
edits your project, runs commands, and talks to LLMs via
[OpenRouter](https://openrouter.ai).

## Features

- **Plan / Build / Bash modes** — read-only exploration by default (`plan`); file
  writes unlocked in `build`; shell access in `bash`. The mode gates which tools the
  model may call, so a sandboxed "plan first, then ask for changes" workflow works
  out of the box.
- **Path-aware permissions** — everything inside the project working directory is
  fair game; anything outside it (reads and writes alike) and shell commands ask you
  first. Permanent allow/deny decisions are remembered per session. Reads and greps in
  the agent's scratch directory (`/tmp/ddr-acp-agent`, the `scratchDir` config key)
  never ask, in any mode. A repository can add its own directories in
  `.ddr-acp-agent/config.json` without widening the global configuration (see
  [Project overlay](#project-overlay)).
- **Project exclusions** — gitignore-shaped `.aiignore` files keep trees like `build/` or
  `vendor/` out of the file tools (`!pattern` re-admits; an excluded directory cannot be
  lifted from below). The policy files themselves are readable but never writable for the
  model (see [Excluding files](#excluding-files-aiignore)).
- **Persistence** — every session survives restarts: list, resume, or fully reload (with replay) past conversations, per
  project directory.
- **Client fs proxy** — when the IDE supports it, file reads and writes go through
  the editor (unsaved buffers are visible, changes show up as reviewable diffs).
- **MCP tool consumption** — tools from MCP servers configured in the IDE or added per
  project in `.ddr-acp-agent/mcp.json` are bridged in, with untrusted behavior annotations
  honored only if you opt in.
- **Web fetch** — a built-in, prompt-free `web_fetch` tool retrieves HTTP(S) pages
  as line-numbered text (HTML converted, JSON/markdown passed through), paged like
  `read_file`. Binary payloads are refused loudly (download via `bash` instead),
  and non-public hosts (private ranges, loopback, CGNAT, IPv6 unique-local,
  multicast, ...) are blocked unless you opt in with
  `"tools": {"webFetch": {"allowPrivate": true}}`.
- **Media tools** — `read_image` (PNG, JPEG, GIF, WebP by content, never by extension) and
  `read_pdf` read a local file under the file tools' path policy and hand it to the model
  as multimodal tool content (`input_image`/`input_file` parts beside the result text).
  Images fit a 2-megapixel area budget with a 2,000-pixel edge cap; extreme aspect ratios
  are tiled at full resolution (at most 8 tiles) instead of being squashed, and no image
  exceeds 5 MiB of base64. A PDF goes natively to a file-capable model — the request then
  pins OpenRouter's `native` PDF engine, so it can never be routed through OCR — or as
  locally rasterised page images (144 dpi, at most 5 pages per call, a `pages` selection
  such as `1-3,5`) to an image-only model. A model with neither modality is refused: there
  is no OCR and no text-extraction fallback. A media result shows image blocks (a native
  PDF a resource link, never its bytes), bounded to a 4 MiB display budget, and
  `session/load` replays tool media and prompt images.
- **Run configurations** — project-defined commands in `.ddr-acp-agent/run.json` (also surfaced to the
  model as `run` tool configs) execute prompt-free in build and bash mode, and in plan mode when
  non-mutating; an optional `"mutating": true` flag marks a configuration as plan-unavailable (refused in plan mode
  instead of running). Mark a configuration mutating when running it changes durable project state (tracked files, git
  history, specs, installed releases), not merely because it writes: builds and
  tests whose writes stay in disposable, gitignored outputs (`build/`, caches, reports) can stay
  non-mutating so plan mode can run them. A command accepting arbitrary subcommands (generic
  `git [args]`) is mutating — separate configurations hold fixed read-only queries (e.g. with
  `[args]` after `--` as pathspecs only). The model's `args` array is passed to the command as
  positional parameters at the `[args]` slot — one element is one argument, never shell-interpreted.
- **Bounded output & budgets** — tool output is capped (no context explosions),
  shell commands are killed after a configurable timeout, and tool-calling turns are
  capped with a final synthesis pass. For a client that offers a terminal channel
  (`clientCapabilities._meta.terminal_output_delta` or `terminal_output`, e.g. JetBrains Air
  or Zed), `bash` and `run` announce a terminal and stream the command's output live as
  `tool_call_update` chunks in the declared key, closing with `terminal_exit` and the exit
  code; the model still receives the bounded result tails, and a client without the
  declaration keeps the plain wire.
- **`/info` slash command** — prints the configuration the agent actually resolved (version/build, session
  mode/cwd/model, reasoning and provider, behaviour switches,
  trusted paths incl. the API key *file*). Answered locally: no model call, no tokens,
  and it never enters the conversation.
- **`/compact` slash command** — summarizes older conversation history into a persisted
  summary and derives the model's view as that summary plus the newest quarter of the context
  window verbatim, capped at 15,000 tokens, so a long session can reclaim context. The stored
  history and load replay stay complete; the command is manual and costs one summarize model
  call (folded in chunks when one request cannot carry the range).

## Requirements

- A Java 25 runtime to run an installed release, a JDK 25 to install one, and an
  OpenRouter API key in an owner-only file.
- Bubblewrap 0.7.0 or newer on `PATH` and kernel support for unprivileged user
  namespaces for the default command sandbox. The IDE's `PATH` must also carry `java`.

## Quick start

```bash
# The key lives in a 0600 file, never in the environment.
mkdir -p ~/.config/ddr-acp-agent
printf '%s\n' "sk-or-..." >~/.config/ddr-acp-agent/openrouter.key
chmod 600 ~/.config/ddr-acp-agent/openrouter.key
/path/to/acp-agent/bin/build-agent  # install once; repeat after changing sources
/path/to/acp-agent/bin/acp-agent
```

Starting and installing are separate: `bin/build-agent` installs a new, immutable release
under `dist/agent/` and flips `current` atomically. `bin/acp-agent` only resolves, leases
and execs that release, so an IDE launch never waits for Gradle and a build cannot change
the classes a running session still loads. Superseded releases are pruned once no live
launcher leases them; a launch without an installed release fails naming `./bin/build-agent`.

### The command sandbox (default)

`bash` and `run` execute inside a **per-command** mount sandbox built with `bwrap` from
`PATH`. The whole agent process is not wrapped: file tools and MCP clients/servers keep
their normal host access, while agent-side path and tool permissions are checked separately
before execution.

Every command gets an empty filesystem root rebuilt from the system directories, `/sys`, a
fresh `/proc` in its own PID namespace, a private IPC namespace, minimal `/dev`, a private
home without host files, the session's `/tmp`, the project, configured tiers, the agent's
scratch directory and shared tool caches. Gradle gets a private home with only its cache
leaves shared. A command therefore reaches neither `~/.ssh`, `~/.aws`, `~/.gnupg`, browser
profiles, the SSH agent socket nor the API key file, and cannot write into the agent's state
directory.

- **Exclusions bound the shell too.** Coded env secrets and `.aiignore` targets in the
  project or a tier are masked at any depth. Policy paths stay readable but read-only. The
  view is composed per command, so a rule edit or new secret applies from the next command;
  only entries that exist when the command starts can be masked. The walk is bounded (100,000
  directories, 1,000,000 entries, 10 s) and the composition itself has a 15 s deadline: a tier
  that exceeds a bound or a mount that stops answering fails that command naming the root and
  the bound instead of stalling the agent, so narrow such a tier or exclude it with `.aiignore`.
- **The environment is rebuilt**, not inherited: identity, terminal, locale, git identity,
  allowed cache variables and `PWD` only. Tokens and `SSH_AUTH_SOCK` do not reach a command.
- **The network stays shared**, so builds fetch and host loopback services remain reachable;
  the IPC namespace is private.
- **A session cwd that is your home directory or an ancestor of it is refused**, because its
  bind would expose the whole home.
- **`sandbox.mountCaches: false`** disables tool-cache, Gradle-cache, Android SDK and Android
  user-home sharing. It does not disable the command sandbox.

Failure is loud, never a silent unsandboxed fallback: when `bwrap` is missing, too old or
cannot create its namespaces, every command fails with the cause, a remedy and the explicit
escape, and `/info` reports the state. The bounded check runs once per process on first use.
On Ubuntu 24.04, load the `bwrap-userns-restrict` AppArmor profile if the default
confinement denies unprivileged user namespaces.

`--no-sandbox` explicitly turns the command sandbox off; commands then run directly with
your whole environment and filesystem. Agent-side permissions still apply. The strict CLI
accepts only `--profile <name>` and the repeatable `--no-sandbox`; unknown arguments exit 2.
No environment variable selects this mode.

### Reaching MCP servers on the host

Commands share the host network namespace, and MCP servers run outside the command view.
Use `127.0.0.1` or `localhost` for a server on the host, for example:

```json
{
  "mcpServers": {
    "phpstorm": {
      "type": "sse",
      "url": "http://127.0.0.1:64442/sse",
      "headers": {
        "IJ_MCP_SERVER_PROJECT_PATH": "/srv/git/gitlab.com/sorst/philip/sdrnr.net"
      }
    }
  }
}
```

(Type and header shape above are as the IDE presents them; over ACP the agent receives the
protocol's `{name, url, headers: [{name, value}]}` SSE form.)

## IDE setup

Configure the agent as a custom ACP agent in your client with `bin/acp-agent` as the
command. The API key is read from a key file (see Configuration / API key), never from
the environment. To use a profile, append `--profile <name>`; to disable only the
per-command sandbox, append `--no-sandbox`.

JetBrains IDEs (ACP plugin), JetBrains Air and Zed are known to work. Example JetBrains custom
agent configuration:

```json
"DdrAcpAgent": {
  "command": "/srv/git/github.com/dontdrinkandroot/acp-agent.kotlin/bin/acp-agent"
}
```

### JetBrains Air

Air in IDEs reads custom ACP agents from `~/.jetbrains/acp.json` under `agent_servers`; the
standalone Air app keeps its own `acp.json` in its config directory (`$XDG_CONFIG_HOME/JetBrains/Air`
on Linux). Add the agent, save and restart the IDE:

```json
{
  "agent_servers": {
    "ACP Agent (Kotlin)": {
      "command": "/srv/git/github.com/dontdrinkandroot/acp-agent.kotlin/bin/acp-agent",
      "args": ["--profile", "work"],
      "use_idea_mcp": true,
      "use_custom_mcp": true
    }
  }
}
```

- `args` is exactly the launcher's argument list (`--profile <name>`, `--no-sandbox`); omit it
  for the default profile.
- `use_custom_mcp` passes the servers configured in `~/.jetbrains/mcp/mcp.json` to every
  session, `use_idea_mcp` exposes the IDE's own MCP server. Air supports `stdio` and HTTP servers
  in `mcp.json`; SSE is not supported there (the agent speaks all three transports).
- `bin/acp-agent` resolves `bwrap` from `PATH`: an IDE started without your shell `PATH` needs
  `bwrap` on its inherited `PATH`, or `"--no-sandbox"` in `args`.
- Air declares the `_meta.jetbrains.air` extensions at `initialize`. The agent then sends the Air
  mode kinds, the permission heading, MCP tool marks and the end-of-replay marker, and carries
  each tool result once (`content` only); other clients keep the plain ACP wire.

Tips:

- The editor fs proxy is on by default whenever the client offers it: reads and
  writes go through the editor (unsaved buffers are visible) and the client
  renders `write_file`/`edit_file` changes itself, so the agent skips its own
  diff blocks for those two. `"tools": {"fsProxy": false}` in `config.json`
  disables the proxy (e.g. when it misbehaves in your client); the agent then reads/writes
  files directly and emits whole-file diffs for every mutation — with the
  baseline read from disk, which can disagree with unsaved editor buffers.
  Move/delete change evidence is unaffected either way: those tools never go
  through the proxy and always report their diffs.
- The project working directory is whatever the IDE/editor passes as `cwd` —
  normally the opened project root. It must be an existing directory: a session
  whose `cwd` is missing or is not a directory is refused instead of running
  tools against the wrong tree.
- stdio MCP servers declared in the session start **in that project directory**
  and only see a small, fixed set of environment variables (`PATH`, `HOME`,
  `TMPDIR`, locale, `TERM`, `TZ`, `USER`). Anything else a server needs — a token,
  a project path — belongs in its own `env` entry in the MCP server
  configuration; secrets from the agent's environment are deliberately not
  inherited.

## Configuration

The agent is configured **exclusively through files**: built-in defaults,
overridden by the selected `config.json` and then by an optional project overlay
(`<project>/.ddr-acp-agent/config.json`). No environment variable carries an agent
setting (a `DDR_ACP_AGENT_*` variable is deliberately inert and produces no
warning). `config.json` is read once at startup — change it, then
restart/relaunch the agent. The project overlay is resolved **per session** from
the session's working directory, so an edit applies to the next session.

### Config file

`$XDG_CONFIG_HOME/ddr-acp-agent/config.json` (fallback `~/.config/ddr-acp-agent/config.json`).

**Profiles:** launch the agent with `--profile <name>` to select `<name>.json`
in the same directory (e.g. `--profile work` reads `work.json`) — a bare profile
name, no path. A `.json`-suffixed value is rejected (the suffix is added by the
agent), a selected profile must exist, and a missing default file simply means
"all defaults". The name `default` is reserved for the implicit default profile
and rejected as a `--profile` value. A profile also owns its own session store (see Sessions), so two client entries
with different profiles never see each
other's conversations. The argument parser is strict: any other argument ends
startup with an error naming it, so a mistyped `--profil work` can never
silently run on the default profile.

```json
{
  "openRouter": {
    "apiKeyFile": "/home/me/.config/ddr-acp-agent/openrouter.key",
    "defaultModel": "openrouter/auto",
    "baseUrl": "https://openrouter.ai/api/v1",
    "autoThroughputSorting": true
  },
  "tools": {
    "maxTurnRequests": 100,
    "fsProxy": true,
    "bash": {
      "timeoutSeconds": 600
    },
    "webFetch": {
      "allowPrivate": false
    },
    "agentsMdBudget": {
      "lines": 500,
      "kib": 48
    }
  },
  "mcp": {
    "trustAnnotations": true
  },
  "permissions": {
    "readableDirectories": ["/srv/git"],
    "writableDirectories": ["/srv/git/github.com/me/scratch"],
    "unlistedPaths": "prompt"
  },
  "scratchDir": "/tmp/ddr-acp-agent",
  "sandbox": {
    "mountCaches": true
  }
}
```

Every section and key is optional; absent means the default. Unknown keys are
ignored (a newer file still works with an older agent). A wrong type or an
invalid value fails at startup with the JSON path, e.g.
`config file '…/config.json': tools.bash.timeoutSeconds must be between 1 and 3600, got -5`.

### Editor completion (JSON Schema)

The configuration files are described by published [JSON Schemas](schemas/) (draft-07, which
IntelliJ IDEA and VS Code both support), so the editor completes the keys, shows
the documented default and range on hover, and flags a typo while you type
instead of at the next startup. Add the directive as the first key — the agent
ignores it:

```json
{
  "$schema": "https://raw.githubusercontent.com/dontdrinkandroot/acp-agent.kotlin/main/schemas/config.schema.json"
}
```

`schemas/project-config.schema.json` is the one for `.ddr-acp-agent/config.json` and
`schemas/project-mcp.schema.json` the one for `.ddr-acp-agent/mcp.json`; both accept the
directive explicitly, because those files refuse every key they do not know. `config.json`
needs no exemption — it ignores unknown keys anyway, and a `$schema` that never matches a
key name is simply one of them. Without touching
the file, map the schema by hand instead: *Settings | Languages & Frameworks |
Schemas and DTDs | JSON Schema Mappings* in IntelliJ IDEA, `json.schemas` with a
`fileMatch` in VS Code.

The schemas cannot rot into a nicer-looking lie: a test compares them with the
parsers — every key, type, range, enum and default — and fails when a
configuration key is added without its schema entry.

### Behaviour switches

Every key above is documented in the example — the most important ones:

| Key                               | Default                        | Description                                                                                                                                                                                                                                                                                                                                      |
|-----------------------------------|--------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `openRouter.defaultModel`         | `openrouter/auto`              | Initial model; switchable per session.                                                                                                                                                                                                                                                                                                           |
| `openRouter.baseUrl`              | `https://openrouter.ai/api/v1` | OpenAI-compatible endpoint (e.g. a proxy).                                                                                                                                                                                                                                                                                                       |
| `tools.maxTurnRequests`           | `100`                          | Tool-calling LLM iterations per prompt before a final text-only summary (>= 1).                                                                                                                                                                                                                                                                  |
| `tools.fsProxy`                   | `true`                         | `false` forces local file access even when the client offers the fs proxy.                                                                                                                                                                                                                                                                       |
| `tools.bash.timeoutSeconds`       | `600`                          | Shell command timeout, 1-3600 seconds (whole process tree is killed).                                                                                                                                                                                                                                                                            |
| `tools.webFetch.allowPrivate`     | `false`                        | `true` lets `web_fetch` reach private/loopback/CGNAT/ULA hosts (non-public addresses are blocked by default to prevent SSRF).                                                                                                                                                                                                                    |
| `tools.agentsMdBudget`            | `{"lines": 500, "kib": 48}`    | Budget the `check_agents_md_budget` tool reports against (both fields at least 1; override field by field in `.ddr-acp-agent/config.json`). No off switch - set a value the file never reaches.                                                                                                                                                  |
| `mcp.trustAnnotations`            | `true`                         | `false` treats all MCP tools as untrusted: always ask, even when the server claims read-only.                                                                                                                                                                                                                                                    |
| `permissions.readableDirectories` | *(none)*                       | Absolute paths (never `/`): the read-only path tools run there without a prompt. Existing directories also become read-only mounts in the command view. A project can add entries via `.ddr-acp-agent/config.json` (resolved per session). A directory that does not exist or is not a directory is warned about and ignored.                    |
| `permissions.writableDirectories` | *(none)*                       | Absolute paths (never `/`): the mutating path tools run there without a prompt (implies readable). Existing directories also become read-write mounts in the command view. A project can add entries via `.ddr-acp-agent/config.json` (resolved per session). A directory that does not exist or is not a directory is warned about and ignored. |
| `permissions.unlistedPaths`       | `prompt`                       | `prompt` asks via `session/request_permission`; `deny` refuses outright, naming the config entry that would have covered the path.                                                                                                                                                                                                               |
| `scratchDir`                      | `/tmp/ddr-acp-agent`           | The agent's own scratch directory, read-trusted like a readable directory. Must be absolute and not `/`; created `0700` and verified at session start. Never cleaned up.                                                                                                                                                                         |

### Inspecting the effective configuration (`/info`)

Type `/info` in a chat turn — the agent advertises it as a slash command, so the
IDE offers it in the command list and autocompletion — to print the
configuration it actually resolved: agent version and build, the session's cwd,
mode and model, the effective reasoning/provider selection, the behaviour
switches, and the trusted paths including the API key **file** (never the key
itself) and the project overlay that was applied to this session (`(none)` when
the session's directory has none). Configured directories that were ignored because
they are missing or not a directory appear in an `Ignored directories` section with
their reason and source file.

The command is answered locally: it spends no tokens, does not call the model
and does not become part of the conversation (not stored in the session record,
not replayed when the session is loaded). Everything after the command word is
ignored and the reply says so; `/infofoo` is an ordinary prompt.

Because `config.json` is resolved once at startup (see above), `/info` shows its
values from when the agent was launched — restart the agent after changing it.
The overlay is resolved per session, so its entries reflect the session you ask
from.

### Compacting older history (`/compact`)

When a long task fills the model's context window, type `/compact` in a chat turn.
The agent summarizes everything older than the newest quarter of the selected
model's context length - capped at 15,000 tokens, so a large context window never
retains more than that - in a dedicated summarize request (same model, no tools)
and reports how many items were summarized, how many stay verbatim and the
estimated model-view size before and after, followed by the full summary. The
recent tail stays verbatim; the summary enters the model's view as one user
message. Media parts count at a fixed cost in the estimate (2,000 tokens per image,
8,000 per PDF) instead of their base64 length, and the summarize request carries
placeholders in their place, never the media itself.

The full conversation stays in the session record and still replays on
`session/load`, so a compaction never loses history. A repeated `/compact`
summarizes the current view (the previous summary plus newer history) and
replaces the summary; it is refused when no history item was added since the
last compaction. A failed or inflated summary, or a refusal, answers with a
message naming the reason and leaves the previous view unchanged;
`session/cancel` during a summarize request cancels without writing state.
Like `/info`, the command adds nothing to the conversation, trailing text is
ignored and reported, and `/compactfoo` is an ordinary prompt.

### API key

The key is **only ever read from a file**, never from a variable holding the key
itself (a key in the environment leaks into every child process, `env` dumps and
`ps` output). Resolution order:

1. `openRouter.apiKeyFile` from `config.json`
2. `<config dir>/openrouter.key`

If none resolves, startup fails with the tried sources. **Every key file must be
owner-only (`0600` or `0400`)** — a group- or world-readable file is refused with
its path.

### Directory permissions

The session working directory is implicitly readable **and** writable.
Additionally, `readableDirectories` covers the read-only path tools (`read_file`/`read_image`/`read_pdf`/`list_dir`/
`glob`/`grep`) and
`writableDirectories` covers the
mutating ones (`write_file`/`edit_file`/`move_*`/`delete_*`, also readable).
Paths outside the cwd and outside every list follow `unlistedPaths`: `prompt`
(ask) or `deny` (hard refusal, fix the config lists instead).
`bash`, `run` and MCP tools keep their own permission rules.

### Excluding files (`.aiignore`)

A project can keep trees away from the file tools - build output, vendored code, generated
sources - by dropping gitignore-shaped `.aiignore` files next to them:

```gitignore
# One pattern per line; `{a,b}` alternates, a leading `!` re-admits.
build/
vendor/*
!vendor/keep/
```

* **The chain root is the outermost trusted directory containing the path** - the session cwd
  or a configured `permissions.readableDirectories`/`writableDirectories` entry (the agent's
  scratch directory counts as readable). Rules come from every `.aiignore` between that root
  and the judged path's parent, so **a configured tier above the project pulls its own
  `.aiignore` into the chain and can exclude the project itself**. A path outside every trusted
  directory has no project rules; only the code defaults apply.
* **A code floor outranks every rule:** `.env*.local` is excluded on both axes, except the
  Symfony overrides `.env.dev.local` and `.env.test.local`; no project rule can re-admit a coded
  secret. `.aiignore` and the session project's `.ddr-acp-agent/` entries are readable but never
  writable.
* **A rule file anchors at its own directory**: `build/` in `<project>/.aiignore` excludes
  `<project>/build` and everything below it, never a `build` tree elsewhere; a leading `/` pins
  a rule to that directory (`/generated/`), a branch without `/` matches the name at any depth.
  Rules are applied root-down and line by line, so the nearest deciding rule wins and within one
  file the last matching line does; `!pattern` re-admits. As in git, **a rule below an excluded
  directory cannot lift that exclusion** - re-admit the directory itself or use a content
  spelling (`build/*` plus `!build/lib/`).
* **An excluded directory keeps its whole content out of reach**: `list_dir`/`glob`/`grep`
  refuse it as a root and omit it from their results (`list_dir` states how many entries it
  withheld, an empty search's note counts the excluded directories), and
  `delete_directory`/`move_directory` refuse a tree that holds an excluded entry instead of
  destroying content the model may not write. Empty the parent file by file, or lift the rule.
* **Strict line format, no fallback:** a leading BOM, surrounding whitespace and a trailing `\r`
  are stripped; `#` at the start is a comment; there are no inline comments and no escapes; a
  `[abc]` class, a backslash escape or a `..` segment fails the tool call naming file, line and
  pattern. A broken rule file blocks exactly the calls that must read it - never silently
  un-ignores anything. Rules are read once per turn: an edit applies from the next turn.
* **Warning:** a pre-existing `.aiignore` that used to be inert now takes effect. `.gitignore`,
  `.ignore` and `.rgignore` are still not read.

### Policy files

`.aiignore` (at any depth) and every entry of the session project's own `.ddr-acp-agent/`
directory are **readable but never writable** for the model:
`write_file`/`edit_file`/`delete_file` and both move directions refuse them (as does a tree
mutation around them), because whoever can write the rule file can lift an exclusion and read the
file afterwards, and whoever can write a run configuration bypasses the dedicated tools'
permission prompt. `.aiignore` is edited by you; `.ddr-acp-agent/run.json` is managed by the
run-configuration tools; `.ddr-acp-agent/config.json` and `.ddr-acp-agent/mcp.json` are edited
by hand. A project rule may hide `.ddr-acp-agent/` entries on the read axis, but no rule can
make a policy file writable.

**The command view uses the same effective tier lists.** An existing readable directory is
mounted read-only and a writable one read-write at its host path. These mounts do not replace
the agent-side permission check, and file tools and MCP servers are not wrapped by the command
view. A missing or non-directory entry is warned about and ignored rather than becoming a trust
root or mount.

**The command view masks excluded entries.** For every `bash`/`run` invocation it walks the
project and tiers with the same policy the file tools use, then composes the masks last: an empty
read-only mount for a read-axis directory, an empty file for a read-axis file, and a read-only
bind of itself for a write-axis policy file. A coded env secret in a subdirectory is covered like
one at the top level. Because composition happens per command, a new entry or rule edit applies
from the next command.

### Project overlay

A repository can add its own permission directories without touching the global
lists: `<project>/.ddr-acp-agent/config.json` next to the checkout, resolved from the
session's working directory (the same directory `.ddr-acp-agent/run.json` lives in). The
legacy `.ai/ddr-acp-agent.json` and `.ai/run.json` paths are ignored - there is no fallback.

```json
{
  "permissions": {
    "readableDirectories": ["/srv/data/shared-fixtures"],
    "writableDirectories": ["/srv/build-cache"],
    "unlistedPaths": "prompt"
  }
}
```

* **Only `permissions.*` and `tools.agentsMdBudget` may be set here** —
  `readableDirectories`, `writableDirectories`, `unlistedPaths`, plus the
  `agentsMdBudget` group with its `lines` and `kib` fields. Every other key (tool
  settings, `mcp.*`, `openRouter.*`, `scratchDir`, `sandbox`) belongs in `config.json`
  and is refused with a message saying so. The file is parsed **strictly at every
  level**: unlike `config.json`, an unknown key fails the session instead of being
  ignored — a grant file that silently grants nothing is worse than a failing one.
  The one exception is a top-level `$schema` string, which only points the editor
  at [`schemas/project-config.schema.json`](schemas/) and changes no configuration.
* **Add-only merge:** the directory lists are unioned with the global lists (a
  project can add entries, never remove one); `unlistedPaths` replaces the global
  value in either direction. The budget group merges **field by field**: a present
  `lines` or `kib` replaces that field, an absent one keeps the global value, and an
  empty group changes nothing — so a project can lower its line limit without
  touching the inherited size limit.
* **Absolute paths only, never `/`**. A directory that does not exist or is not a
  directory is warned about and ignored, exactly like in the global lists: it never
  becomes a trust root, never appears in the system prompt and is reported in `/info`
  so you can see why a grant is not active. A relative path or `/` is still refused.
* **Merged entries look like global entries** for the session: prompt-free access,
  the system prompt's trusted-paths section and the command view's mounts all come from
  the same merged lists. `/info` names the project file when one was applied.
* **The file is readable but never writable for the model**, exactly like
  `.ddr-acp-agent/run.json`: `write_file`, `edit_file`, `delete_file` and both move
  directions refuse it (and so does a tree mutation around it), because a grant
  file the agent could rewrite is not a boundary. Reading and searching it is
  allowed - a refusal or a permission entry you need to discuss with the model
  stays quotable.
* **Read once per session, from the session's directory.** The session `cwd`
  (`session/new`) is the project; the directory the client happened to launch the
  process in is not a configuration input (JetBrains launches every local agent
  inside `~/.cache/JetBrains/<IDE>/air/acp-process/`). A session opened elsewhere
  therefore runs under *its own* overlay, and a broken overlay fails that session (`-32603`, naming the file) instead of
  the process - other projects keep working. A missing directory is not broken: it warns
  on every session that resolves the overlay and is ignored.
  An overlay edit applies to the next session, like `AGENTS.md`.

### Project MCP servers

A repository can add MCP servers to the ones the client declares in `session/new`:
`<project>/.ddr-acp-agent/mcp.json`, resolved from the session's working directory (never the
launch directory) at session creation, load and resume.

```json
{
  "$schema": "https://raw.githubusercontent.com/dontdrinkandroot/acp-agent.kotlin/main/schemas/project-mcp.schema.json",
  "mcpServers": {
    "db": {
      "type": "stdio",
      "command": "npx",
      "args": [
        "-y",
        "db-mcp"
      ],
      "env": {
        "PGURL": "postgres://localhost/app"
      }
    },
    "docs": {
      "type": "http",
      "url": "https://example.test/mcp",
      "headers": {
        "Authorization": "Bearer literal-token"
      }
    }
  }
}
```

* **`mcpServers` is required** and maps server names to entries with a `type`: `stdio` takes
  `command` (required), `args` (string array) and `env` (string map); `http` and `sse` take
  `url` (required) and `headers` (string map). The optional `$schema` string points the editor
  at [`schemas/project-mcp.schema.json`](schemas/). Values are **literal** — no `${VAR}`
  expansion; put tokens directly in the file or use the client's MCP configuration.
* **Strict and fail-loudly:** an unknown or missing key, wrong type, unknown `type` or invalid
  JSON fails that session (`-32603`, naming the file and JSON path), never the process or other
  sessions. A syntactically valid server that cannot start is skipped with a warning, like any
  other MCP server.
* **Add-only with client precedence:** the project file never replaces or removes a client
  server; a project server with a client server's name is skipped with a warning. Client
  servers connect first, so their tools win a name collision, and local tools stay
  unshadowable.
* **Same MCP contract:** project servers use the same transports, header forwarding, stdio
  launch contract (session cwd and allowlisted environment), tool bridging and connection
  lifecycle as client-declared servers. `/info` does not list them.
* **Read once per session:** an edit applies to the next session; a live session keeps the
  servers it started with. The file is an entry of `.ddr-acp-agent/`, so the model can read it
  but never write, delete or move it.

### Sandbox settings (`sandbox` group)

The global `config.json` recognizes exactly one setting in this group. The project overlay
cannot set `sandbox`; like other unknown global keys, unrecognized keys in this group are
ignored. When present, the group must be an object and `mountCaches` must be a boolean.

| Key           | Default | Description                                                                                                                                                                                                       |
|---------------|---------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `mountCaches` | `true`  | Shares host tool caches, Gradle cache leaves, the Android SDK and the Android user home with each command view. `false` disables those mounts and their cache variables; it does not disable the command sandbox. |

Tool-owned environment variables still configure the shared locations:
`ANDROID_HOME`/`ANDROID_SDK_ROOT`/`ANDROID_USER_HOME`, `UV_CACHE_DIR`, `PIP_CACHE_DIR`,
`COMPOSER_CACHE_DIR`, `YARN_CACHE_FOLDER`, `HF_HOME`, `NPM_CONFIG_CACHE`, `CARGO_HOME`,
`GOMODCACHE`, `NUGET_PACKAGES`, `PUB_CACHE`, `PNPM_CONFIG_STORE_DIR`,
`PNPM_CONFIG_CACHE_DIR`, `PNPM_CONFIG_ENABLE_GLOBAL_VIRTUAL_STORE`, `KONAN_DATA_DIR`,
`RUSTUP_HOME`, `GRADLE_USER_HOME` and `UV_LINK_MODE`, plus `TZ`, locale and git identity.
An explicit cache, SDK or Android user-home path must be absolute, not `/`, and an existing
directory; an unusable explicit value fails the command loudly. A missing default candidate
is reported and skipped, and composition never creates host directories.

Caches are bound at their host paths and their variables keep the configured spelling.
Gradle receives a private home at the resolved host path with only existing cache leaves
bound read-write; its daemon registry, logs and `gradle.properties` stay private.

For Android, `ANDROID_HOME` wins over `ANDROID_SDK_ROOT`; without either, an existing
`$HOME/Android/Sdk` is used. Both variables name the same host path, and an SDK inside the
project needs no additional mount. The Android user home defaults to `$HOME/.android` and
holds the debug keystore. adb ignores `ANDROID_USER_HOME` and reads only `$HOME/.android`
(AOSP issue 264750809), so a relocated preference directory keeps that adb directory mounted
too. A missing default Android directory is never created.

`scratchDir` is the agent's own host directory, created and verified as `0700` at session
start. It is read-write in the command view; the view's `/tmp` is the session's own directory
below it.

## Sessions

Session records live under `$XDG_STATE_HOME/ddr-acp-agent/sessions/<profile>/`
(fallback `~/.local/state/ddr-acp-agent/sessions/<profile>/`), one JSON file per
session, where `<profile>` is the selected `--profile` name or `default` when no profile was
selected. Every profile — the default included — owns its own directory, so `session/list`,
`session/load`, `session/resume` and `session/delete` only see that profile's sessions; an id
from another profile behaves like an unknown session. A session is only persisted once it has
a user message, so opening a client's New Session composer without prompting leaves no empty
`session/list` entries behind. Records are filtered by project directory in the client's
session list; sessions currently open in the running agent are marked via the `_meta` field
(`net.dontdrinkandroot/active`). Use the client's UI (or `session/list`, `session/load`,
`session/resume`, `session/close`, `session/delete`) to pick conversations back up after an IDE
or agent restart; work in progress can also be continued from the persisted plan. `/info`
reports the active profile and the session store directory.

**One live writer per record:** opening a session (create, load or resume) takes a writer lease
beside the record (`<id>.lease`, naming the process's PID, start time and boot id); the
directory's `.writer.lock` serialises claim and release. A second agent process — a second IDE
window, JetBrains Air next to the AI Chat tool window — that loads or resumes a held session is
refused with `-32600` and `data.reason: "thread_active_writer"`, the message names the holding
PID, and the record stays untouched; work on a live session whose lease another live process
holds is refused the same way and writes no record. Closing or deleting the session releases the
lease, and a dead holder frees the session: a lease whose process is gone, whose PID was reused
by another start time, that was taken in another boot or that cannot be decoded is claimed by
the next open, which reads the last persisted state.

**Upgrading:** records directly in the former shared `$XDG_STATE_HOME/ddr-acp-agent/sessions/`
directory and records under `profiles/<profile>/sessions/` are not read or migrated.

## Troubleshooting

**`No OpenRouter API key configured`** — no key resolved. The error lists the
tried sources: `openRouter.apiKeyFile` in `config.json`, and the default
`$XDG_CONFIG_HOME/ddr-acp-agent/openrouter.key`. Create that file with mode `0600`.
A custom `openRouter.apiKeyFile` may point to another regular file, subject to the same
owner-only permission check.

**`API key file … must be owner-only`** — the key file is readable by group or
others. Run `chmod 600 <file>`.

**Agent produces no output / connection drops immediately.** The agent speaks
NDJSON on stdout and logs to stderr; if a wrapper script or environment writes to
stdout, the protocol breaks. Use the provided wrapper as-is.

**`no agent release installed in … - run ./bin/build-agent`.** Launching never builds:
the wrapper execs an installed release, and none is present (or the `current` release is
incomplete). Install one with `./bin/build-agent` - and rerun it after changing the sources,
otherwise the IDE keeps starting the last installed release.

**`The inner sandbox cannot be used`.** The default mode needs `bwrap` on `PATH`
(bubblewrap ≥ 0.7.0) and a kernel that allows unprivileged user namespaces. The message
names the cause (missing, too old, namespaces refused, timeout), a remedy and the
`--no-sandbox` escape; the verdict is cached for the process, so a fixed host needs a
restart. `/info` reports the same state. On Ubuntu 24.04 load the `bwrap-userns-restrict`
AppArmor profile (or relax `kernel.apparmor_restrict_unprivileged_userns`).

**A `bash`/`run` command in the project fails with ENOENT for a toolchain** (`~/.sdkman`,
`~/.nvm`, `/opt/jdk`). The command view only shows the project, the tiers and the tool
caches; add the version-manager root as a read-only tier in `permissions.readableDirectories`
(or start with `--no-sandbox`).

**A `run` configuration writes outside the project and now fails.** The `run` tool executes in
the same view as `bash`: give the target a writable tier.

**A session rooted at your home directory cannot run commands.** Its bind would expose the
whole home, so the command view refuses it by name — open the project directory, or start with
`--no-sandbox`.

## Building from source

```bash
./gradlew build       # compile + unit tests + black-box e2e suite
./bin/build-agent     # install a release into dist/agent (the launch wrapper execs it)
```

`./gradlew installDist` alone only fills `build/install/` (what the test suite launches); the
wrapper never builds, so an installed release under `dist/agent/` is what you actually run.

Requires JDK 25. See [AGENTS.md](AGENTS.md) for the architecture, conventions and
the full development guide.
