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
  capped with a final synthesis pass.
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

- **Docker variant (recommended)**: Docker, a JDK 25 and an OpenRouter API key. The
  image ships the agent runtime and its toolchain; the sandbox entry point runs the
  supervisor from an installed release of *this checkout*, so install one with
  `./bin/build-agent` first (and again after changing the sources). The host needs a
  JDK 25 for that install, and the IDE's `PATH` must carry `java` (the generated start
  script resolves it) and `docker` (the wrapper and the supervisor resolve it). Starting
  the agent never builds, so the first IDE launch is immediate.
- **Direct variant**: a Java 25 runtime to run an installed release, a JDK 25 only to
  install one, and an OpenRouter API key.

## Quick start

### Docker

```bash
mkdir -p ~/.config/ddr-acp-agent
printf '%s\n' "sk-or-..." >~/.config/ddr-acp-agent/openrouter.key
chmod 600 ~/.config/ddr-acp-agent/openrouter.key
/path/to/acp-agent/bin/build-agent  # install the agent once (repeat after changing sources)
/path/to/acp-agent/bin/acp-agent-sandbox
```

The key never travels through the environment. It lives in your config
directory (default `~/.config/ddr-acp-agent`); the supervisor does not mount that
directory, it materializes a **private copy** — the config file you selected, the
profile file and the resolved key — into a temporary directory and mounts *that*
read-write at the container's own `$XDG_CONFIG_HOME/ddr-acp-agent`. The containerized
agent is started with `--consume-api-key`, which deletes the key file right after
loading it (a key that cannot be removed fails the start), and the supervisor removes
the whole copy when the container exits. So no process inside the container — a
`bash` command included — can read the key. Everything else your host config directory
holds (other profiles and their keys, backups) never enters the container. The same
`config.json`/`openrouter.key` work for the direct and the sandboxed variant.

One limit: only a key *inside* the config directory can be carried into the copy, so a
custom `openRouter.apiKeyFile` pointing elsewhere stays unresolvable under the docker
sandbox (it always was). The direct variant reads it normally.

The sandbox entry point runs the installed agent release, then makes sure
`ghcr.io/dontdrinkandroot/acp-agent:latest` exists: it runs `docker image inspect`
and builds the image locally via `./build-docker` when it is missing (or when you
pass `--rebuild`). It **never pulls** — update the upstream image with a manual
`docker pull ghcr.io/dontdrinkandroot/acp-agent:latest` before starting; the
inspect then succeeds and the build is skipped. A profile needs the image to be
built from a release that reads `--profile` (one `--rebuild` after upgrading).
The image runs
hardened: no capabilities, read-only rootfs, tmpfs home, non-root user matching
your host UID. The home and Gradle tmpfs mounts are exec-allowed because
toolchains execute native binaries extracted into them (AAPT2 from Maven,
Kotlin/Native). Your project directory — the directory the IDE launches the agent
from, which it also passes as the session `cwd` (nothing enforces that identity,
so launch the agent from the project root) — is bind-mounted at the identical
path and used as the container's workdir, and session state is
persisted on the host so conversations survive container restarts.

Your host Android SDK is shared into the container automatically: when
`ANDROID_HOME` (or `ANDROID_SDK_ROOT`) is set it must be an existing absolute
directory (anything else aborts the supervisor) and is mounted read-write at the
identical path with both variables pinned to it; otherwise an existing
`$HOME/Android/Sdk` is picked up and mounted at
`/home/dev/Android/Sdk`. Either way both variables point at the mounted path, so
Gradle builds, `sdkmanager`, `adb` and similar tools work without further setup. Notes:

- Android builds resolve the SDK location in this order: `local.properties`
  (`sdk.dir`) first, then the `ANDROID_HOME` / `ANDROID_SDK_ROOT` environment
  variables (per AGP's `SdkLocator`). A `local.properties` in the project
  pointing at a host-only path therefore overrides the container mount and
  breaks container runs — delete it (or point it at the container path). The
  supervisor always pins both variables to the same path, satisfying AGP's
  newer check that they must match when both are set.
- No emulator/AVDs, KVM or USB devices: the container cannot run emulators;
  `connectedAndroidTest` and `adb devices` see no devices.

Your host **Android user home** is shared with both sandboxes too (same switch as the
caches), because it holds the debug keystore and adb's key: without it AGP creates a new
`~/.android/debug.keystore` per sandbox run (a different debug signature, so an install
over an existing app fails), and adb presents a new host identity to every device (each
device asks for USB-debugging authorization again). An explicit `ANDROID_USER_HOME` must be
an existing absolute directory; it is mounted at the identical path and forwarded. Without
it, an existing `$HOME/.android` is mounted at `/home/dev/.android` and the variable is
pinned there. adb ignores `ANDROID_USER_HOME` (AOSP issue 264750809) and reads only
`$HOME/.android`, so a relocated preference directory keeps the host's `$HOME/.android`
mounted at the container home as well. A missing `~/.android` is never created (create it,
or run a host build once, to stop the signature churn); `sandbox.mountCaches: false`
disables the sharing. The directory carries adb's private host key — the same accepted
exposure as the shared `~/.m2` and `~/.cargo` credentials.

### Reaching MCP servers on the host

The container runs in the **host network namespace by default** (`--network host`) and
`host.docker.internal` is mapped to `127.0.0.1`, so MCP servers running on the
host are reachable from the container at that name — e.g. the PhpStorm MCP
server:

```json
{
  "mcpServers": {
    "phpstorm": {
      "type": "sse",
      "url": "http://host.docker.internal:64442/sse",
      "headers": {
        "IJ_MCP_SERVER_PROJECT_PATH": "/srv/git/gitlab.com/sorst/philip/sdrnr.net"
      }
    }
  }
}
```

(Type and header shape above are as the IDE presents them; over ACP the agent
receives this translated into the protocol's `{name, url, headers: [{name,
value}]}` SSE form.)

### Direct

```bash
# The key lives in a 0600 file, never in the environment.
mkdir -p ~/.config/ddr-acp-agent
printf '%s\n' "sk-or-..." >~/.config/ddr-acp-agent/openrouter.key
chmod 600 ~/.config/ddr-acp-agent/openrouter.key
/path/to/acp-agent/bin/build-agent  # install the agent once (repeat after changing sources)
/path/to/acp-agent/bin/acp-agent
```

Starting and installing are separate: `bin/build-agent` builds the distribution and installs
it as a new, immutable release under `dist/agent/` (flipping the `current` symlink), and the
entry points only resolve, lease and exec that release. So an IDE launch never waits for
Gradle, and a build during a running session cannot change the classes that session still
loads - a rewritten jar would otherwise surface as an internal error after the next class
lookup. Superseded releases are pruned once no launcher uses them; a launch without an
installed release fails naming `./bin/build-agent`.

#### The inner sandbox (default in a direct run)

Without a container there is no outer boundary, so `bash` and `run` execute inside a
per-command **mount sandbox** built with `bwrap` from `PATH` (bubblewrap 0.7.0 or newer):
every command gets an empty filesystem root rebuilt from the system directories, `/sys`,
a fresh `/proc` in its own PID namespace, a private IPC namespace, the minimal `/dev`, a **private home that holds no
host files**, the session's own `/tmp`, the project, the
configured tiers, the agent's scratch directory and the shared tool caches (with a private
Gradle home whose cache leaves are shared). A command therefore reaches neither
`~/.ssh`, `~/.aws`, `~/.gnupg`, the browser profiles, the SSH agent socket nor the API key
file — and it cannot write into the agent's state directory.

- **The exclusion policy bounds the shell too.** A coded env secret (`.env*.local` except
  `.env.dev.local` and `.env.test.local`) or an `.aiignore` target in the project or a tier is
  masked at any depth: a file reads empty and refuses a write, a directory is empty and read-only,
  and the policy paths (`.aiignore` and `.ddr-acp-agent/`) stay readable but read-only. The view
  is composed per command, so a rule edit or a new secret applies from the next command. Only
  entries that exist when the command starts can be masked — a coded secret the command creates
  itself is outside the promise (the next command masks it).
- **The environment is rebuilt**, not inherited: identity, terminal, locale, git identity,
  cache variables and `PWD` only. A token or `SSH_AUTH_SOCK` in the agent's environment does
  not reach a command.
- **The network stays shared** (builds fetch, Gradle's lock handover is a loopback
  handshake); the IPC namespace is private.
- **A session whose working directory is your home directory (or an ancestor of it) is
  refused** by name, because its bind would put the whole home back into the view.
- **`sandbox.mountCaches: false`** now also disables the cache mounts of the command view, so
  `false` means no cross-command cache reuse in host mode either.

Failure is loud, never a silent fallback: when `bwrap` is missing or cannot create its
namespaces, every command fails with the cause, a remedy and the escape, and `/info` reports
the state. The check runs once per process on first use (the first command or the first
`/info`) under a bounded timeout.

Prerequisites: install bubblewrap (`apt install bubblewrap`). On Ubuntu 24.04 the default
AppArmor confinement denies unprivileged user namespaces unless the `bwrap-userns-restrict`
profile is loaded — a command then fails naming that remedy.

`--no-inner-sandbox` turns the layer off (commands then run directly, with your whole
environment and filesystem), and `bin/acp-agent-sandbox` always passes it: inside the
container the outer sandbox is the boundary, and Docker's default seccomp profile denies the
namespaces `bwrap` needs. `--consume-api-key` is supervisor-internal and valid only together
with `--no-inner-sandbox`; on its own the agent exits 2 without deleting anything.

## IDE setup

Configure the agent as a custom ACP agent in your client. The command is one of the
two entry points above; the API key is read from a key file (see Configuration /
API key), never from the environment. To use a profile, append
`--profile <name>` (the sandbox entry point forwards it into the container).

JetBrains IDEs (ACP plugin) and Zed are known to work. Example JetBrains custom
agent configuration:

```json
"DdrAcpAgent": {
  "command": "/srv/git/github.com/dontdrinkandroot/acp-agent.kotlin/bin/acp-agent-sandbox"
}
```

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
name, no path, so it resolves identically on the host and inside the docker
container. A `.json`-suffixed value is rejected (the suffix is added by the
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
  "scratchDir": "/tmp/ddr-acp-agent"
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

| Key                               | Default                        | Description                                                                                                                                                                                                                                                                                                                                   |
|-----------------------------------|--------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `openRouter.defaultModel`         | `openrouter/auto`              | Initial model; switchable per session.                                                                                                                                                                                                                                                                                                        |
| `openRouter.baseUrl`              | `https://openrouter.ai/api/v1` | OpenAI-compatible endpoint (e.g. a proxy).                                                                                                                                                                                                                                                                                                    |
| `tools.maxTurnRequests`           | `100`                          | Tool-calling LLM iterations per prompt before a final text-only summary (>= 1).                                                                                                                                                                                                                                                               |
| `tools.fsProxy`                   | `true`                         | `false` forces local file access even when the client offers the fs proxy.                                                                                                                                                                                                                                                                    |
| `tools.bash.timeoutSeconds`       | `600`                          | Shell command timeout, 1-3600 seconds (whole process tree is killed).                                                                                                                                                                                                                                                                         |
| `tools.webFetch.allowPrivate`     | `false`                        | `true` lets `web_fetch` reach private/loopback/CGNAT/ULA hosts (non-public addresses are blocked by default to prevent SSRF).                                                                                                                                                                                                                 |
| `tools.agentsMdBudget`            | `{"lines": 500, "kib": 48}`    | Budget the `check_agents_md_budget` tool reports against (both fields at least 1; override field by field in `.ddr-acp-agent/config.json`). No off switch - set a value the file never reaches.                                                                                                                                               |
| `mcp.trustAnnotations`            | `true`                         | `false` treats all MCP tools as untrusted: always ask, even when the server claims read-only.                                                                                                                                                                                                                                                 |
| `permissions.readableDirectories` | *(none)*                       | Absolute paths (never `/`): the read-only path tools run there without a prompt. Under the docker sandbox this list **is** the read-only mount list. A project can add entries via `.ddr-acp-agent/config.json` (resolved per session). A directory that does not exist or is not a directory is warned about and ignored.                    |
| `permissions.writableDirectories` | *(none)*                       | Absolute paths (never `/`): the mutating path tools run there without a prompt (implies readable). Under the docker sandbox this list **is** the read-write mount list. A project can add entries via `.ddr-acp-agent/config.json` (resolved per session). A directory that does not exist or is not a directory is warned about and ignored. |
| `permissions.unlistedPaths`       | `prompt`                       | `prompt` asks via `session/request_permission`; `deny` refuses outright, naming the config entry that would have covered the path.                                                                                                                                                                                                            |
| `scratchDir`                      | `/tmp/ddr-acp-agent`           | The agent's own scratch directory, read-trusted like a readable directory. Must be absolute and not `/`; created `0700` and verified at session start. Never cleaned up.                                                                                                                                                                      |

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
message.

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
Additionally, `readableDirectories` covers the read-only path tools (`read_file`/`list_dir`/`glob`/`grep`) and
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

**Docker sandbox:** the two lists *are* the mount list — a readable directory is
mounted read-only, a writable one read-write, at the identical in-container path, so
the agent trusts exactly what is mounted. The supervisor reads the same files
(`config.json` plus the project overlay) and composes the mounts from the merged
`permissions.*`; a configured directory that does not exist aborts the sandbox (docker cannot mount it). (The agent
itself warns about and ignores such a directory.)

**Both sandboxes mask the excluded entries.** The supervisor walks the project and the
tiers at container start with the same policy the file tools use and composes one
read-only empty mount per read-axis entry (and a read-only bind of itself per write-axis
policy file); a coded env secret in a subdirectory is covered like one at the top level. The
container has one namespace for its whole lifetime, so its masks are a snapshot taken at
start — an entry that appears while it runs is masked on the next start. The direct
variant's command view is composed per command and therefore masks it for the next one.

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
  the system prompt's trusted-paths section and the inner sandbox's mount view all
  come from the same merged lists. `/info` names the project file when one was
  applied. (Under the docker sandbox the supervisor still composes its mounts from
  the *launch* directory, because it never sees a session.)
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

The sandbox supervisor reads the `sandbox` group of the same `config.json`; the agent reads
`mountCaches` from it too, because that switch governs both sandboxes (every other key is
container-only). The project overlay cannot set any of them. Every key is optional; absent means
the default.

| Key           | Default                         | Description                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
|---------------|---------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `network`     | `host`                          | Docker network. The default `host` shares the host network namespace: this is what makes Gradle's cross-process cache locking work (the lock handover is a loopback UDP ping that does not cross network namespaces, so a bridge-networked container fails with `Timeout waiting to lock` after ~60s), and it lets the container reach host loopback services. Set e.g. `development` to restore isolation — compose service names then resolve again through Docker's embedded DNS.                                                 |
| `stateDir`    | `$XDG_STATE_HOME/ddr-acp-agent` | Host directory for agent state (all profiles' session stores, mounted at the container's `~/.local/state/ddr-acp-agent`). Absolute path. Useful when your home is fscrypt-encrypted (see Troubleshooting).                                                                                                                                                                                                                                                                                                                           |
| `mountCaches` | `true`                          | `false` disables sharing host tool caches (uv, cargo, …, and the Android user home) inside a sandbox - the container's mounts *and* the direct variant's command view, so `false` means no cross-command cache reuse in host mode either. Gradle is special in both: only its content-addressed cache leaves are shared rw - and only while this is `true` - never the whole `~/.gradle`; the daemon registry/logs and per-version state live in a private `.gradle` (a container tmpfs, or a per-command tmpfs over the host path). |
| `homeVolume`  | *(tmpfs)*                       | Named Docker volume for the container home instead of a tmpfs.                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `extraArgs`   | `[]`                            | Additional `docker run` arguments (a JSON array of literal tokens, never word-split).                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| `capAdd`      | `[]`                            | Linux capabilities to add back (a JSON array, e.g. `["SYS_PTRACE"]`).                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| `rwRootfs`    | `false`                         | `true` leaves the container rootfs writable.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |

Host environment variables that are a *tool's* own configuration still apply and are
shared into the sandbox: `ANDROID_HOME`/`ANDROID_SDK_ROOT`/`ANDROID_USER_HOME`, `UV_CACHE_DIR`,
`PIP_CACHE_DIR`, `COMPOSER_CACHE_DIR`, `YARN_CACHE_FOLDER`, `HF_HOME`,
`NPM_CONFIG_CACHE`, `CARGO_HOME`, `GOMODCACHE`, `NUGET_PACKAGES`, `PUB_CACHE`,
`PNPM_CONFIG_STORE_DIR`/`PNPM_CONFIG_CACHE_DIR`/`PNPM_CONFIG_ENABLE_GLOBAL_VIRTUAL_STORE`,
`KONAN_DATA_DIR`, `RUSTUP_HOME`, `GRADLE_USER_HOME`, `UV_LINK_MODE`, plus `TZ`, the locale and the git
identity. An unusable value (relative, `/`, a missing directory) fails loudly in both modes.
Docker itself comes from `PATH` (see Troubleshooting). `stateDir`, `homeVolume`, `extraArgs`,
`capAdd` and `rwRootfs` are container-only knobs — the direct variant masks its own state
directory instead of mounting it.
`scratchDir` keeps its sandbox semantics: under docker it is a *container* path (the
container's `/tmp` is a private tmpfs, so scratch content is per-container-session); in a
direct run it is the agent's own `0700` directory, read-write inside the command view, and
`/tmp` inside the view is the session's own directory under it.

### Migrating from `ddr-acp-agent-docker`

The bash launcher is gone: `ddr-acp-agent` and `ddr-acp-agent-docker` no longer
exist, and the agent's configuration is file-only — no `DDR_ACP_AGENT_*` variable
is read any more (a leftover is silently inert, so do not rely on it), and the
`--skip-pull` flag was removed outright (a strict argument parser now rejects it
with exit code 2).

| Old | New |
|---|---|
| `command: …/ddr-acp-agent-docker` | `command: …/bin/acp-agent-sandbox` |
| `command: …/ddr-acp-agent` | `command: …/bin/acp-agent` |
| `args: ["--skip-pull"]` | remove — the sandbox entry point checks `docker image inspect` and builds locally; it never pulls |
| `DDR_ACP_AGENT_CONFIG_FILE=work.json` | `args: ["--profile", "work"]` (reads `work.json`; a `.json` suffix is rejected) |
| `DDR_ACP_AGENT_DOCKER_*` (`STATE_DIR`, `HOME_VOLUME`, `MOUNT_CACHES`, `NETWORK`, `RW_ROOTFS`, `CAP_ADD`, `EXTRA_ARGS`) | the `sandbox` group above (`stateDir`, `homeVolume`, `mountCaches`, `network`, `rwRootfs`, `capAdd`, `extraArgs`) |
| `DDR_ACP_AGENT_TOOLS_FS_PROXY` & friends | the matching `config.json` keys (`tools.fsProxy`, …) |
| `DDR_ACP_AGENT_PERMISSIONS_READABLE_DIRECTORIES` / `…_WRITABLE_DIRECTORIES` | `permissions.readableDirectories` / `writableDirectories` — one list drives the mounts and the agent's trust |
| `DDR_ACP_AGENT_SCRATCH_DIR` | `scratchDir` |
| `DOCKER_BIN` | remove — docker is resolved from `PATH` |
| image `ghcr.io/dontdrinkandroot/acp-agent.kotlin:latest` | `ghcr.io/dontdrinkandroot/acp-agent:latest` (`docker pull` once) |
| `ACP_DOCKER_*` (the older spellings) | dead, as before |

`XDG_CONFIG_HOME`/`XDG_STATE_HOME`/`TZ`/`HOME` stay environment variables — they
are standard host facts, not agent config. The option values in `config.json` are
**JSON types** now: `"fsProxy": false`, not `"0"` (a wrong type fails at startup
with the JSON path). A trailing slash in a permission list entry is normalized
away, so `/srv/git/` and `/srv/git` name the same mount.

Under the docker sandbox the API key must sit in your host config directory (`<config dir>/openrouter.key`, `0600`),
because that is all the supervisor copies into
the container: `openRouter.apiKeyFile` may name it there, but a path outside the directory
cannot be carried, so it stays unreadable inside the container. The key file itself is
deleted right after the agent loads it.

**Direct variant:** install `bwrap` (bubblewrap ≥ 0.7.0) — without it every `bash`/`run`
fails with a named error and `/info` says `unavailable`. Start the agent once with
`--no-inner-sandbox` if that host cannot run the sandbox (see the Direct section).

## Sessions

Session records live under `$XDG_STATE_HOME/ddr-acp-agent/profiles/<profile>/sessions/`
(fallback `~/.local/state/ddr-acp-agent/profiles/<profile>/sessions/`), one JSON file per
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

**Upgrading:** the former shared `$XDG_STATE_HOME/ddr-acp-agent/sessions/` directory is no
longer read. Old records carry no profile marker, so the agent cannot assign them; move the
files you want to keep into `profiles/default/sessions/` (or the matching profile directory)
by hand.

## Troubleshooting

**Sessions list stays empty / `Required key not available` in stderr logs.**
Your project or home directory is on an fscrypt-encrypted filesystem with a
v1 policy (e.g. systemd-homed fscrypt homes). Containers cannot access the
kernel keyring holding the decryption key, so the agent cannot write its session
records to `$XDG_STATE_HOME`. Point the host-side state directory somewhere
unencrypted:

```bash
sudo mkdir -p /srv/acp-agent-state && sudo chown "$USER" /srv/acp-agent-state
```

```json
"sandbox": { "stateDir": "/srv/acp-agent-state" }
```

**`No OpenRouter API key configured`** — no key resolved. The error lists the
tried sources: `openRouter.apiKeyFile` in `config.json`, and the default
`$XDG_CONFIG_HOME/ddr-acp-agent/openrouter.key`. Create that file with mode
`0600`. Under the docker sandbox only a key inside that config directory is carried
into the container's private copy; a key file outside it stays unreadable there.

**`API key file … must be owner-only`** — the key file is readable by group or
others. Run `chmod 600 <file>`.

**Agent produces no output / connection drops immediately.** The agent speaks
NDJSON on stdout and logs to stderr; if a wrapper script or environment writes to
stdout, the protocol breaks. Use the provided entry points as-is.

**`no agent release installed in … - run ./bin/build-agent`.** Launching never builds:
the entry points exec an installed release, and none is present (or the `current` release
is incomplete). Install one with `./bin/build-agent` - and rerun it after changing the
sources, otherwise the IDE keeps starting the last installed release.

**Docker: image missing / stale.** The sandbox entry point never pulls: update with
`docker pull ghcr.io/dontdrinkandroot/acp-agent:latest`, or build locally with
`./build-docker` (or pass `--rebuild`).

**`docker CLI not found on PATH`.** The wrappers, `build-docker` and the supervisor
all resolve docker from `PATH` — launch the IDE from a session where docker is on
`PATH` (or fix the IDE's environment).

**`The inner sandbox cannot be used`.** A direct run needs `bwrap` on `PATH`
(bubblewrap ≥ 0.7.0) and a kernel that allows unprivileged user namespaces. The message
names the cause (missing, too old, namespaces refused, timeout), a remedy and the
`--no-inner-sandbox` escape; the verdict is cached for the process, so a fixed host needs a
restart. `/info` reports the same state. On Ubuntu 24.04 load the `bwrap-userns-restrict`
AppArmor profile (or relax `kernel.apparmor_restrict_unprivileged_userns`).

**A `bash`/`run` command in the project fails with ENOENT for a toolchain** (`~/.sdkman`,
`~/.nvm`, `/opt/jdk`). The command view only shows the project, the tiers and the tool
caches; add the version-manager root as a read-only tier in `permissions.readableDirectories`
(or start with `--no-inner-sandbox`).

**A `run` configuration writes outside the project and now fails.** The `run` tool executes in
the same view as `bash`: give the target a writable tier.

**A session rooted at your home directory cannot run commands.** Its bind would expose the
whole home, so the command view refuses it by name — open the project directory, or start with
`--no-inner-sandbox`.

## Building from source

```bash
./gradlew build       # compile + unit tests + black-box e2e suite
./bin/build-agent     # install a release into dist/agent (the launch wrappers exec it)
./build-docker        # build the container image locally
```

`./gradlew installDist` alone only fills `build/install/` (what the test suite launches); the
wrappers never build, so an installed release under `dist/agent/` is what you actually run.

Requires JDK 25. See [AGENTS.md](AGENTS.md) for the architecture, conventions and
the full development guide.
