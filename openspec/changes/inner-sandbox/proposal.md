# Proposal

## Why

A direct run (no container) executes model-composed shell commands with the agent's whole host
view and environment: `bash` and `run` reach every file the user can read - the API key file
included - and inherit every token the IDE exported. The container closes that hole, but its mount
list is fixed at launch, while a client may reveal the session working directory only after
startup (JetBrains Air), so the container cannot see the project it is meant to protect. An inner,
per-command boundary in host mode closes the credential and filesystem hole without replacing the
container.

## What Changes

- **Host mode runs commands in an inner mount view.** `bash` and `run` execute under a bubblewrap
  sandbox by default: an empty filesystem root rebuilt from the same inputs the container mounts (system roots and
  `/sys` read-only, a fresh `/proc` in a private PID namespace, a private IPC
  namespace, the minimal `/dev`, a private home, a session temp directory at `/tmp`, the session
  cwd, the agent's scratch directory, the permission tiers, the tool caches unless
  `sandbox.mountCaches` is false - the Gradle home
  private with its cache leaves shared), so a command
  sees the project and its trusted paths and nothing host-private.
- **The exclusion policy now also bounds the command view.** Entries the exclusion policy hides -
  from the code floor or the `.aiignore` chain - are masked in the view: a masked file reads empty
  and refuses a write, a masked directory is empty and read-only, and a write-axis exclusion (the
  policy files) makes the entry read-only. So the shell cannot read or write an existing regular
  file or directory the policy excludes, judged at its own path. Every depth of the working
  directory and of the trusted tiers is
  covered; the view is composed per command, so a secret that appears while a command runs is
  masked for the next one.
- **The credentials the user wrote are the target.** A `.env*.local` and the API key file are
  unreachable for a command, wherever they lie in a bound path - a configured tier (or the cwd)
  that contains the agent's config directory does not expose the key file, a custom
  `openRouter.apiKeyFile` is masked like the default one, and the agent's state directory is
  masked on the same rule. A command in a session whose working directory *is* the home directory (or an ancestor of it)
  is refused by name, because its bind would put `~/.ssh` and the rest of the
  home back into the view. A file a command creates itself is outside the promise: no mount can
  forbid a name that does not exist yet.
- **The environment is cleared and rebuilt.** A command no longer inherits the agent's environment:
  it gets a short allowlist of identity, terminal, locale, git-identity and cache variables plus
  `PWD` naming the cwd, and a path-valued variable is only forwarded when it points into the view.
- **The container disables it.** The sandbox supervisor starts the containerized agent with
  `--no-inner-sandbox`; inside the container commands stay unsandboxed, because Docker's default
  seccomp profile denies an unprivileged process the `clone`/`unshare` namespace flags bwrap needs (and on Ubuntu 24.04
  the default AppArmor confinement denies the user namespace a second time).
  The flag is a startup argument, visible to the user,
  and the only way to turn the layer off.
- **Failure is a named tool error, not a degraded run.** When bubblewrap is missing or cannot
  create its namespaces, every `bash`/`run` of that process fails with the cause, the remedy and
  the `--no-inner-sandbox` escape, and `/info` reports the state. The probe runs on first use -
  the first command or the first `/info` - and its result, failure included, is cached for the
  process; a start that fails anyway (the host changed, one mount cannot be created) fails with
  the same named message and keeps the helper's own diagnostics. The agent itself still starts,
  and a user who never runs a command and never asks `/info` never pays for the probe.
- **Networking is shared.** A command keeps the host network namespace, as in the container: builds
  and fetches need egress, and the Gradle lock handover is a loopback handshake a private network
  namespace would break. The IPC namespace is private, as in the container.
- **The container catches up to the same boundary.** Its renderer gets the same exclusion walk (read-axis entries
  masked, write-axis entries read-only, caches and scratch skipped), replacing
  the single `.env.local` special case, and the agent no longer sees the host config directory:
  the supervisor materializes a private copy (the config file, the selected profile, the resolved
  key) and the agent consumes the key file - it deletes it right after loading, because inside one
  container namespace the only way a file is unreachable for a command is that it no longer
  exists. A command therefore cannot read the API key there either.

## Capabilities

### New Capabilities

- `inner-sandbox`: the per-command mount view in host mode - its default, what it contains, the
  environment a command gets, how exclusions bound it, and how unavailability is reported.

### Modified Capabilities

- `agent-process`: startup accepts `--no-inner-sandbox` and `--consume-api-key` besides
  `--profile`, and `/info` reports
  the inner sandbox's state.
- `command-execution`: a command no longer inherits the agent's environment but the composed set,
  and the shell's process tree includes the sandbox process.
- `docker-sandbox`: the supervisor starts the containerized agent with `--no-inner-sandbox` and
  `--consume-api-key`, mounts a private config copy instead of the host config directory, and
  composes its masks from the exclusion walk.
- `system-prompt`: one line states that shell commands reach the working directory, the trusted
  paths and the tool caches but no host-private files, unless the agent was started with
  `--no-inner-sandbox`.

## Impact

- `tools/` - the spawn path (`ProcessRunner` gains argv/environment next to one shared
  `sh -c` builder), the `bash`/`run` callers through an injected `CommandRunner`, the per-command
  composition of the view, and the process-scoped `CommandSandbox` (probe, mask path, finding
  dedupe) that `runAgent` constructs once.
- A shared mount-input resolution (host facts, permission tiers, tool caches, host probes) used by
  both the container plan and the command view. The agent gains a consumer, so the shared part
  moves out of the supervisor-only `sandbox/` package - the agent must not import `sandbox/`.
- `config/AgentArguments.kt` (the startup flags), `sandbox/` argv composition and the private
  config copy, the key consumption on the agent side, the startup probe and
  `/info` rendering.
- Tests: the argv of the view is pinned like the `docker run` argv; the e2e harness passes
  `--no-inner-sandbox` and a dedicated sandboxed e2e class skips on a host without a usable
  bubblewrap.
- `README.md` and `AGENTS.md`.
