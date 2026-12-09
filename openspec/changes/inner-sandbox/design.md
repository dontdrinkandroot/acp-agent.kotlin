# Design

## Context

See `proposal.md` - Why.

The agent does not know whether it runs in a container: the supervisor relays bytes and the
containerized agent reads the same `config.json` file, so no configuration key can express "I am
already contained". The container's mount list is composed at launch from the host's permission
tiers, the tool caches and the host facts; the inner view needs the same inputs, but produced by
the agent, per command, in a different package.

Two facts measured on this repository (warm page cache, 1,194 directories, 6,610 entries, no
`.aiignore`): a directory walk with per-entry rule matching costs ~14 ms. A full `$HOME` walk (52,435 directories)
costs ~670 ms, `~/.gradle` (23,521) ~270 ms - the last two are why the walk
covers the working directory and the tiers only (decision 4) and not the cache roots. A per-command
composition therefore costs two orders of magnitude less than the commands it guards.

## Goals / Non-Goals

**Goals:**

- A model-composed command reaches neither the agent's credentials nor host-private files: a
  `.env*.local` and the API key file the user wrote are unreadable and unwritable for a command.
- The view is derived from the same inputs as the container's mounts, so the two modes cannot
  diverge on what a project may touch.
- The agent stays usable on a host where the sandbox cannot run.

**Non-Goals:**

- Replacing the container or nesting the sandbox inside it (Docker's default seccomp profile denies
  an unprivileged process the namespace flags bwrap needs, and on Ubuntu 24.04 the default AppArmor
  confinement denies the user namespace as well; an inner layer there would need weakening the
  outer one).
- Network isolation (`--unshare-net`): breaks Gradle's loopback lock handover and every fetch.
- Absence semantics for excluded entries - masking keeps the mount list small; see decision 4.
- A name that does not exist yet: a command creating a `.env*.local` is outside the promise; see
  decision 5.
- Secrets inside a shared tool cache (`~/.m2/settings.xml`, `~/.cargo/credentials.toml`): those
  cache mounts are read-write as they are in the container, and the container shares them the same
  way. The floor covers `.env*.local`, and the Gradle home is private (decision 14); the remaining
  publishing tokens are a separate exposure, tracked separately.
- The host git configuration (`~/.gitconfig`, `~/.config/git/config`): not in the view, exactly as
  in the container - the identity travels in `GIT_AUTHOR_*`/`GIT_COMMITTER_*`, while `commit.gpgsign`,
  signing keys, aliases, `core.hooksPath` and `url.insteadOf` (which may carry tokens) do not.
  Mounting it would add a mount pair to both renderers and expose those URLs; a repository that
  requires signed commits fails visibly and the remedy is `--no-inner-sandbox`.
- Any new configuration key: the layer is a startup fact, not a policy knob.
- Kernel hardening against a hostile command: the view bounds what a command can *see*, not what
  the kernel can be tricked into. Nested user namespaces stay allowed (`--disable-userns` is not
  set), and egress stays open - a command the user approved runs with the same reach it would have
  had in the container; see the follow-up list.
- Sandboxing the agent process itself and the MCP stdio servers it launches: the view bounds a
  command, not the JVM. An MCP server started by the agent already gets an allowlisted child
  environment (`mcp-consumption`: `MCP_INHERITED_ENV` plus the declared variables) but keeps the
  host's whole filesystem; that gap is untouched by this change (and is not made worse by it).

## Decisions

### 1. Startup arguments select the mode and the key's fate, not an environment variable

`--no-inner-sandbox` and `--consume-api-key` are the added accepted arguments; the supervisor sets
both. An environment
variable would contradict `docker-sandbox` ("Only host facts, never agent configuration, are
forwarded") and would let any parent process turn the layer off invisibly. The flags are visible in
`ps` and in the wrapper. Both flags are idempotent (repeated occurrences allowed), because the
supervisor adds its own occurrence to the forwarded arguments and a user may pass either one too (`--consume-api-key`
stays valid only together with `--no-inner-sandbox`).

*Alternatives:* an `ACP_SANDBOX_CONTAINER=1` marker (needs an env exception, random users cannot
opt out); detecting `/.dockerenv` (a heuristic where a fact is available); wrapping the whole JVM
under the sandbox (`bin/acp-agent`), which would put the permission model and the exclusion chain
inside a truncated view.

### 2. The view is a whitelist built from the container's inputs

An empty root plus explicit binds. A blacklist (`--ro-bind / /` plus masks) fails open: every new
credential file is readable until a mask is added, and it would make host mode weaker than
container mode. Whitelist is fail-closed and gives mode parity: what a project can touch is the
same in both modes, so `command-execution` does not branch on the mode.

The whitelist has one consequence the composer must enforce: a session cwd that contains the
agent's home - `/`, `/home`, the home itself, any of its ancestors - would bind the host home over
the private one and put `~/.ssh`, `~/.aws`, `~/.gnupg` and browser profiles back in the view. Such
a cwd fails the command with a named error (cwd, reason, the two ways out: open the project
directory, or `--no-inner-sandbox`). It is the same fail-closed choice: masking the credential
directories instead would be a second, open-ended list next to the floor. A dotfiles checkout *inside* the home
(`~/dotfiles`) keeps working.

The tier list keeps the container's answer to overlapping entries, because the same configured
entry must not have two meanings: a tier *inside* the session cwd is covered by the cwd bind and
skipped with the container's warning ("inside the project directory") instead of narrowing it back
to read-only. A subdirectory that must stay unwritable is a `.aiignore` rule, which is the mechanism
for that - not a readable tier. A tier that *contains* the cwd is identity-mounted like any other;
the cwd carries its own read-write mount and keeps it.

A tier that names the home directory, an ancestor of it or any other wide path is honored the same
way: identity-mounted with its configured mode. The asymmetry with the cwd refusal is deliberate -
a tier is the user's own declaration that this path belongs to the project, while the cwd arrives
from the client. Refusing the declaration would make host mode stricter than both existing
boundaries (the file tools allow a target inside a matching tier prompt-free, `permissionDecision`, and
the container mounts the same list), which is the mode divergence decision 7 exists to prevent. The
masks apply inside such a tier unchanged: the walk masks a `.env*.local` at any depth, and the
config and state directories and the resolved key file are masked wherever a bound path contains
them.

*Alternative:* mirror the host and mask known secrets - cheaper, but the drift is unbounded.

The system roots are derived from the host, not hard-coded: a host whose `/bin`, `/sbin`, `/lib`,
`/lib64` (and the `/lib32`/`/libx32` siblings when present) is a symlink into `/usr` gets the same
symlink in the view (a bind there would break the merged-usr layout), a host that keeps them as
directories gets a read-only bind. `/etc` is
bound whole, because a file-by-file choice would be a second policy inside a root that already
carries the host's own permissions (`/etc/shadow` stays unreadable, not because of us).
`/sys` is read-only when the host has one, matching the container, which also sees a read-only
`/sys` (Docker mounts a fresh read-only sysfs there; the view binds the host's). It carries
hardware, device and cgroup
facts a build tool probes for and no user credential, so denying it
would only make a tool guess differently in host mode than in container mode - the same parity
reason the caches are shared. The one
extra mount that is a file: the resolved target of an `/etc/resolv.conf` symlink (systemd-resolved's
`/run/systemd/resolve/...` is the common case; an `/etc/resolv.conf` that is a regular file rides the
`/etc` bind), bound at its resolved path, without which every name lookup fails with a misleading
error. `/run` is
otherwise absent, which is also what removes the session bus, the keyring and the SSH agent
socket.

A fresh `/proc` in a private PID namespace and the minimal `/dev` (`--dev`) complete the process
view. The view also gets its own IPC namespace (`--unshare-ipc`), as the container does by default:
without it a command shares the host's SysV segments, semaphores and message queues, so a same-uid
process could list and attach to objects it does not own - the one IPC form the private `/dev/shm`
and the absent `/run` do not already cover, and it costs nothing a build needs.
`/dev/shm` is then a private tmpfs (`--perms 1777 --size 67108864 --tmpfs /dev/shm`):
`--dev` leaves `/dev/shm` on the `/dev` tmpfs, whose default size is half of RAM, while Docker
hands the container a 64 MiB `1777` `/dev/shm`; the explicit mount matches that cap and mode.
`--perms` and `--size` modify the *next* `--tmpfs`, so this block follows `--dev`. The host's procfs
is never mounted: `/proc/<pid>/root` would hand the agent's own root -
the config directory and the key file included - to the command, and without a PID namespace a
re-parented grandchild (a Gradle daemon) could outlive the command. The private home sits at the
host `$HOME` path, so a tool's default cache candidate (`$HOME/.cache/uv`, `$HOME/.m2`) resolves
where the tool expects it and `HOME` names it; the home is sized like the container's (`--size 1073741824` - the flag
takes a plain byte count, never a `1g` suffix), so a
runaway build fails loudly instead of filling the host's memory. `/tmp` is not a tmpfs at all but
the session's temp directory (decision 17).
The command starts in the session cwd (`--chdir`), which also makes `PWD` name the view's cwd (see decision 6).

The agent's scratch directory is bound read-write at the path `prepareScratchDirectory` verified (the symlink-resolved
one `/info` shows, not the configured spelling), after the session temp
directory (its parent) and before the masks. It is the one path the agent and the command share on purpose - the
documented
workflow writes a file there and runs it with `bash`. The container's scratch is its own
container-local `/tmp/ddr-acp-agent` (the supervisor never mounts the host scratch), so both modes
give the command a scratch the agent owns, but not the same bytes. It is a read-trust root already (`0700`, owned by the
agent's user), so a command sees only what agent sessions put there.

### 3. `run` and `bash` share one view

A run configuration's `[args]` slot expands to `"$@"`, so `command = "sh -c \"$@\""` makes `run`
model-composed in effect. A weaker sandbox for `run` would be a documented hole with a
respectable name, and two policies would drift. Consequence: a run configuration writing outside
cwd/tiers now fails loudly and is fixed visibly with a tier.

The argument channel survives unchanged: the composed argv carries the same `/bin/sh -c <command>
sh <args...>` tail it carries today, so the model's elements stay positional parameters, `"$@"`
stays a literal expansion and nothing is re-quoted or re-split by the outer layer.

### 4. Excluded entries are masked, not absent

The cwd is bound read-write, so an excluded entry inside it cannot simply be left out. Masking (a pre-created empty
regular file bound read-only over a file, an empty tmpfs remounted
read-only over a directory) needs one mount operation per excluded entry. Absence would need
either per-entry binds of the whole tree (thousands of mount operations, and a walk miss hides a
legitimate path) or an overlayfs per command.

An empty regular file rather than `/dev/null`: bubblewrap remounts every bind `nodev` unless it is
a `--dev-bind`, so a bound `/dev/null` fails `open` with EACCES instead of reading empty, and a
`--dev-bind` followed by `--remount-ro` is `nodev` again. The empty file is prepared once per agent
process by session assembly - never by a composition - as `<state dir>/empty-mask`, mode `0600`:
the state directory is masked in the view, so a command can never write into the mask's *source*
(which would make the masked destination show that content; the scratch directory, the other
candidate, is bound read-write and would). The composer takes the path as an input and fails naming
it when it is gone, like any other mount whose source disappeared. Every composition stays free of
the host write. A bind target that does not exist is created by the
helper - and because the target's parent is a bind of a host directory, that creation would land on
the host. Masks therefore only ever cover entries that exist, which is the whole of what this layer
promises; see decision 5 for the boundary.

*Alternative:* absence via `--tmpfs cwd` plus per-entry binds - truer semantics, but it turns the
walk into the mount list and makes a walk failure a hole in the view.

Three details follow. First, the walk is the existing one (`file-tools`: no symlinks followed,
`.git` never entered), so a hidden entry is whatever those tools would hide - and a symlink named
like an excluded entry is not masked, because a mask would be mounted *onto its target*; the link
resolves only where its target lies inside the view, so it can reach nothing the view does not
already show. Second, it covers
every depth of the working directory and of the trusted tiers - a `.env*.local` in a subdirectory
is masked like one at the top. Third, cache directories are not walked: they are tool-managed,
generated content, so a user-authored secret does not live there, and walking them would cost
~270 ms per command for `~/.gradle` alone. The exclusion policy's floor still refuses a
`.env*.local` everywhere - the file tools stay absolute; the shell sees what the walk found. The
scratch directory is not walked either, for a different reason: everything in it was written by
the agent or by the command, not by the user, and the promise protects the secrets the *user*
wrote (decision 5) - a `.env*.local` the agent or a command left there is not a host secret, and
the file tools keep the floor anyway.

A directory the walk cannot read fails the composition, naming the path - the same fail-closed
choice as a broken rule file, and for the same reason: the walk is the *justification* for the
masks, so a silently skipped subtree would leave a hole in the promise while the prompt still
states the boundary. Skipping and reporting (as the search tools count skips) would be cheaper for
a wide tier but makes the statement false.

A fourth detail carries the axis: an entry excluded on the read axis is masked, an entry excluded
on the write axis only - the policy files `.aiignore`, `.ai/run.json` and `.ai/ddr-acp-agent.json` -
is bound read-only onto itself (`--ro-bind`), so it stays readable and refuses a write. Masks are
composed last, after the cwd, tier and cache binds, or a later bind would put the excluded content
back - with one consequence the policy already implies: a rule that excludes a directory also hides
a tier or cache that lies inside it, because the rule owns the subtree.

### 5. The protected assets are existing files the user wrote, nothing else

The target is not "the shell must never be able to spell this name". It is: a `.env*.local` and
the API key file the user created are unreachable for a command. Both are covered by existing
files - the first by the walk and the mask, the second by masking the resolved key file path
itself and the config and state directories wherever a bound path contains them. A configured
tier or the cwd around `~/.config` would otherwise hand over the key file, and
`openRouter.apiKeyFile` may name any absolute path, so the resolved file is masked by its own
path - a cache directory is not walked, so the walk alone could never reach it.

What this deliberately does not cover: a command creates a `.env*.local` that did not exist, and
reads its own file. That file holds only what the command wrote; it is not a host secret, the
next command's composition masks it, and no mount-based sandbox can forbid a name that does not
exist yet (see decision 4). It is a non-goal, not an open hole to be closed later.

*Alternative:* pre-masking non-existent names - impossible without the helper creating them on
the host; an access interceptor with deny semantics (FUSE or an LSM) - a different mechanism,
and outside what this change replaces.

### 6. The environment is rebuilt, and path-valued variables must stay inside the view

`--clearenv` plus an allowlist, `--clearenv` first so the allowlist is the final environment.
Bubblewrap keeps `PWD` when it clears the environment, so the
view sets it deliberately (`--chdir <session cwd>`) instead of inheriting the agent's; every other
variable is part of the closed set. The rule "a forwarded path-valued variable must name a path
inside the view" is mechanically checkable and makes `SSH_AUTH_SOCK` fall out on its own: its
socket lives in `/run/user/<uid>`, which is not bound. A cache variable is forwarded at its view
location, the way the container pins its `cacheEnv`; `PATH` is the single documented exception -
it is a search path, not an access, and an entry outside the view simply does not resolve.

*Alternatives:* inherit and unset known secrets (fails open on the next one); forward everything
and rely on file absence alone (loses the loud "this token is not here" signal).

### 7. One shared input resolution, two renderers

The container view mounts the state and config directories because the agent lives there; the
command view must not, because that is where the API key is. So the views differ, but their
inputs must not: host facts, permission tiers, cache validation, `TZ`/`TERM` are
resolved once and consumed by both, and so is `sandbox.mountCaches` - the switch governs whether
host caches appear *inside a sandbox*, which is true of both renderers, not which sandbox is
composed. One seam
stays per renderer: the container's cache resolution
creates a missing explicit cache directory (a `mkdir -p`, which is a host write), while the
command view must not write to the host and refuses a missing configured directory. The shared
part is the cache table, its candidates, its validation rules and the switch; the creation stays
container-only. Everything moves out of the supervisor-only package into
`net.dontdrinkandroot.acpagent.mounts` - a neutral name, so neither mode's vocabulary owns it and
`tools/` never imports `sandbox/`. The agent imports it, never the reverse.

*Alternative:* two independent resolvers - cheaper now, but a new cache or tier would work in one
mode and not the other.

### 8. The command view's composition never writes to the host, and an unusable configuration fails loudly

A configured cache variable that is relative, the root or points at a non-existent directory is a
configuration error and fails the command. A missing *default* cache candidate is not: no mount is
composed, the condition is reported once per process (keyed by cache name, so a per-command
composition does not repeat the line), and the command still runs - a fresh host must not be
unable to run `bash`. The composer stays a pure function and *returns* its findings next to the
mount list; the caller owns the once-per-process dedupe. A global cache inside the composer would make the
pinned composition depend on test order. Only the command view reports a missing default candidate:
the container keeps its silent skip, so its plan warnings (and the exact lists `SandboxPlanTest`
pins) stay unchanged. Nothing is created by the command view's composition (the
session temp
directory is session assembly's, decision 17); the container's
supervisor keeps its `mkdir -p` for an explicit cache and the Gradle leaves, and the agent
prepares only its own scratch directory at session assembly.

*Alternative:* create the missing directories as the container's supervisor does - a tool call
would write to the host before executing anything.

### 9. Unavailability fails the first command, not startup

Refusing to start would make the agent unusable on a host where the helper is missing or where
AppArmor restricts unprivileged user namespaces (Ubuntu 24.04 denies them unless the
`bwrap-userns-restrict` profile is loaded) - including for users who never run a command. The
probe is therefore lazy: it runs on first use - the first `bash`/`run` or the first `/info`,
whichever comes first - bounded, and consists of the helper's version plus one real sandbox start (a minimal view: a
read-only bind of the host root, running `/bin/true` so the exec is part of the
check), so it tests namespace, mount and exec capability without becoming a second policy. `/info` is the observation
surface, so it
triggers the observation: it is never answered with an unknown state, because answering resolves
it. A definite answer still costs no tokens - one bounded probe (the version query plus the start),
no model request, no
history entry, no record; `--no-inner-sandbox` answers `disabled` without a probe. The result,
success included, is memoized for the process behind a lock, so a concurrent `/info` and command
cannot disagree, and the cached failure states that a fixed host needs a restart. The probe is
bounded per invocation: 5 s for the version query and 5 s for the start, 10 s in total - a helper
that hangs is answered as `unavailable` ("the helper did not answer within 10 s") and cached like
any other failure, so `/info` stays answerable. The version
floor is 0.7.0 (the first release with `--size`, which the sized tmpfs mounts need; `--clearenv`
arrived in 0.5.0); the real start is the authoritative part of the check, so a feature gap fails
the same way a missing binary does. The failure is a tool error
carrying cause, remedy and the escape, produced by the existing error-conversion path: a missing
binary, an old one, a kernel refusal and a hanging helper each produce a distinct message.

*Alternatives:* probe at startup - costs every user a child process for a `/info` line they may
never ask for; refuse to start when the check fails - honest, but it denies an otherwise working
agent.

The helper is `bwrap`, resolved from `PATH` exactly like the supervisor resolves `docker` - no
absolute-path ladder and no configuration key (the layer is a startup fact, and a config knob
would let a file select the boundary). A host without a usable helper therefore fails with the
same named error the probe produces.

The probe cannot be the only channel, because the host can change under a running process, and a
composition can fail after it succeeded: one mount target disappears during the walk, or the argv
exceeds the argument limit. A start that fails *after* the probe therefore has to stay a named
error too. bubblewrap prefixes every diagnostic of its own with `bwrap:` and nothing else uses
that prefix, so the spawn path recognizes it - a non-zero exit whose stderr is (almost entirely)
a `bwrap:` block becomes the same named failure, with the helper's original lines kept verbatim
and the cause, remedy and escape appended. A command that merely prints `bwrap:` itself hits the
same branch; that is accepted, because the original text stays visible and only two sentences are
added.

*Alternatives:* pass the raw stderr through - no code, but it omits remedy and escape, exactly the
case an Ubuntu 24.04 user hits; instrument the helper with `--json-status-fd` - a mechanically
cleaner split, but fd plumbing and a dependency on the helper's JSON internals for a branch that
one prefix test closes.

### 10. The view is composed per command, and the walk is cheap enough for it

Every `bash`/`run` invocation composes its own view. That is what makes the promise in decision 5
true for a file the *user* creates while the turn runs (an editor save, a `git checkout`, a build
script) instead of only for one that existed at turn start - and it costs one walk of the working
directory plus the tiers per command: 14 ms for this repository, and the caches are not walked at
all (decision 4), so a tier-free project stays in the two-digit millisecond range. Composition
also cannot write to the host (decision 8), so a per-command cadence buys freshness without
introducing side effects per command. The walk therefore builds its **own** exclusion policy:
`FileAccessExclusions` is a per-turn object that caches rule files and ancestor verdicts, so
reusing the turn's instance would apply whatever the turn read first and break the next-command
cadence the spec requires.

*Alternative:* compose once per turn and reuse it - saves the second command's 14 ms and reopens
the window the previous paragraph closes. *Alternative:* cache for the session - additionally
splits the rule-edit cadence between the file tools (per turn) and the shell (per session).

### 11. The enumeration bound is a runaway guard, and masks have none of their own

100,000 directories. It exists for a configured tier that covers a huge tree (a `/nix/store`, a
mounted network share), not for performance: this repository needs 1,194 directories, `$HOME`
needs 52,435, so a 50,000 bound would refuse a legitimate `$HOME` tier. A tier `/` never reaches
the walk - the mount resolution refuses it. A composition beyond the bound fails naming the
walked root.

The bound counts directories, and masks have no second limit: every mask is derived from an entry
of the same walk, so the mask count is a function of the tree the bound already admits. A project
holding thousands of `.env*.local` files is pathological rather than plausible, and a second
constant would add a failure mode for a tree nobody has - a repository that reaches it fails
loudly anyway, because bubblewrap caps its own argument list at 9000 (`parse_args_recurse`), long
before the kernel's argv limit. The guard exists
to catch a misconfigured root, not to ration a normal project.

### 12. The mount order is part of the contract

The full order is: empty root, system roots with `/sys`, `/proc` and `/dev`, the private home, the
session temp directory on `/tmp`, then every host bind sorted **shallowest destination first**, then
the masks last. Sorting
by destination depth is the container's own rule for the tiers, extended to the whole view, and it
is what makes two guarantees coexist: a tier that *contains* the cwd is shallower than the cwd, so
the cwd's read-write mount still wins (decision 2), while a tier under `/tmp` or a cache under the
private home is deeper and lands on top of the private filesystem. Two operations with the same
destination keep a fixed rank, and the higher rank wins: the private home and the session temp
directory on `/tmp` (lowest), then
the tiers, the cwd, the scratch directory, the caches, and the private Gradle home with its leaves

- so a tier naming the host home replaces the private one, a tier naming the Gradle home still
  loses to the private Gradle home (decision 14), and the scratch directory wins over a tier naming
  it. A mask over any bound entry wins because it is composed last.

Operations apply in argument order, so `/tmp` is composed *before* the deeper binds:
the agent's scratch directory defaults to `/tmp/ddr-acp-agent`, and a `/tmp` mount
composed after the tier binds would hide the files the agent wrote there from the command - the
same kind of "two answers about one path" the change exists to remove. The same order makes a tier
that names a path under `/tmp` land on top of the session temp directory, where the container's plan
instead skips it with a warning ("covered by the container tmpfs"). The
divergence is deliberate: the container's `/tmp` is a private tmpfs of the whole session, so a
host path under it has nothing to show, while in a direct run `/tmp` is the session temp directory
and `/tmp/ddr-acp-agent` holds real files. The order is pinned row by row, not just the set of
mounts.

### 13. The sandbox drops capabilities, owns its process tree and creates no terminal

bubblewrap leaves no capabilities to the sandboxed process by default, and the view gets the
minimal `/dev` (`--dev`) instead of a host device bind. bubblewrap also sets `PR_SET_NO_NEW_PRIVS`
before the exec, so a setuid binary inside the view (`sudo`, `passwd`) cannot regain privileges -
one property less to pin, because the helper does it unconditionally. No `--unshare-user` is passed: bubblewrap
creates its user namespace by itself when it is not installed setuid (and 0.12 removed setuid
support altogether), so the view works on an unprivileged host and exposes no extra flag to
forget. `--unshare-pid` makes bubblewrap the pid 1
of the sandbox: the fresh `/proc` can only show the command's own tree, and the kernel kills the
namespace when bubblewrap exits, so a re-parented Gradle daemon cannot outlive the command.
`--unshare-ipc` closes the SysV IPC bridge the private `/dev/shm` does not cover (decision 2), and
the network namespace stays shared. `--new-session` detaches the command from the controlling
terminal (bubblewrap's own recommendation when no seccomp filter forbids `TIOCSTI`);
`--die-with-parent` makes bubblewrap
and its tree die with the agent, and the existing tree-kill covers timeouts and cancellation.
None of them is optional: without them a command could outlive the turn, read the agent's procfs,
write to the terminal that a client owns or reach a same-uid process's IPC objects.

### 14. The Gradle user home stays private, its cache leaves are shared

The view does not bind the host `~/.gradle`. It gets the container's pattern: a private,
exec-allowed tmpfs at the host `$HOME/.gradle` with the host's cache leaves bound read-write on
top (`caches/modules-2`, `wrapper/dists`, `jdks`, the `jars-*`/`build-cache-*`/`transforms-*`
families, and per version the two shared children over a fresh version directory). The container's
rule has a reason that holds here verbatim: a shared daemon registry lets a sandboxed `./gradlew
--stop` or a pruning client kill the IDE's daemons. A Gradle daemon cannot survive a command
anyway - bubblewrap is pid 1 of the private PID namespace (decision 13) - so nothing is lost by
keeping the registry private, and `~/.gradle/gradle.properties` stops being readable from a
command. The version-bound directories are fresh per command for the same reason they are a tmpfs
in the container: their siblings (file hashes, kotlin-dsl, the configuration-cache keystore) must
not be shared. The private home sits at the *resolved* Gradle home path - an explicit
`GRADLE_USER_HOME` names the tmpfs destination and the leaf paths alike, so a host that relocates
its Gradle home gets the same layout in the view instead of a second, silently different one.

One case composes nothing: when the resolved Gradle home lies inside the session cwd, the cwd's
read-write mount already shows the project's own Gradle home, and a private tmpfs there would hide
the user's data instead of a daemon registry - the container skips the same case.

*Alternative:* bind the whole host Gradle home - simpler with one mount, but it hands the shell a
write channel into the IDE's daemons and contradicts the container rule for no gain.

### 15. The prompt states the view in one line, and states nothing when it is off

The prompt is a cached prefix, so a new line is a head change that re-bills the conversation -
but the configured mode (`on` unless `--no-inner-sandbox`) is a startup fact, as durable as the
tiers and the build hash, so it costs one re-bill per restart, not per turn. The probe outcome is
deliberately not part of the line: a host capability can flip, the line describes the boundary
rather than the host, and an unusable helper is reported where it bites - every command and
`/info`. Without the line the model burns turns on `gh auth status`, `ssh-add -l` or
`cat ~/.npmrc` and reads the resulting ENOENT as a broken project
instead of a boundary. The configured mode therefore joins AGENTS.md's list of durable prompt inputs (build, cwd, date,
AGENTS.md, `.ai/run.json`, tiers) rather than the per-turn section. The line
states the restriction and names no mechanism and no hidden path, exactly like the exclusion
section, so it stays byte-identical across rule edits and `/info` and the argv pin remain the
places where the mechanism is visible. When the layer is off the line is omitted rather than
negated: a cached prefix should not carry a statement that is false.

It is its own section, not folded into the trusted-paths section: that section renders nothing when
no tier is configured, and folding would drop the statement exactly on a tier-free project where
the cwd and the caches are all a command sees.

### 16. The e2e harness disables the layer; one dedicated class exercises it

The suite must test the agent, not the host's namespace permissions. A dedicated class covers
what only a real process shows (secret unreachable, exclusion masked, no host write) and skips
when the helper is unusable *or* when the test itself already runs inside a namespace (nested
sandbox), because the argv pin already covers the composition.

### 17. The temp directory belongs to the session, not to the command

`/tmp` is a session-scoped host directory, bound at `/tmp` into every command's view: the direct
mode's counterpart of the container's one-tmpfs-per-container. A per-command tmpfs would be
cheaper, but it would make `echo x > /tmp/a` work in the container and vanish here - two commands
of one session are one workflow, and a model cannot tell a fresh `tmpfs` from a wiped directory.

The directory is `<scratch>/tmp/<sessionId>`: the scratch directory is the agent's own `0700`
read-trust root, prepared at session assembly, already bound read-write, and already outside the
walk (decision 4) - and the state directory, the other candidate, is deliberately masked from the
view, so a temp directory there would fight its own mask. Session assembly prepares the directory (created if missing,
`0700`, verified like the scratch; only the *composition* must not write,
decision 8); the composition only binds it and fails
naming the path if it is gone, like any other mount whose source disappeared. One subdirectory per
session gives each session its own `/tmp` content, as the container's per-container tmpfs does; it
is not an isolation boundary between sessions, because the scratch directory is bound read-write
into the view and a command can reach a sibling session's subdirectory through it.

Cleanup is hygiene, not part of the boundary - the mount is composed per command, so a leftover
directory changes nothing about what a command sees. It happens only when it hurts nobody: `close`
and `delete` can land mid-turn (`AgentSessionImpl.close` says so; `deleteSession` removes the
session unconditionally), so the directory is removed best-effort only when that session runs no
turn, and otherwise left in place. No background sweeper, no retry: a crash or a busy session
leaves the directory behind, and the growth is a few megabytes per finished session under the
scratch the agent already never cleans. The accepted cost is that `/tmp` is a host directory, so it
has **no size cap** where the container's tmpfs has one: a runaway build that writes into `/tmp`
can fill the host disk.

### 18. The container composes its masks from the same walk, as a start-time snapshot

The supervisor walks the project and the tiers with the same `FileAccessExclusions` the file tools
and the command view use - one policy, three consumers, so the container cannot drift back to
"`.env.local` at the top level only". A read-axis entry becomes an empty read-only mount over the
entry (a file, or an empty directory over a directory), a write-axis entry a read-only bind of
itself; caches and the scratch directory stay unwalked (decision 4), and only entries that exist at
start are masked. The mask artifacts are one empty file and one empty directory in the
supervisor's temp area, created before `docker run` and removed in the same `finally` block the
existing `.env.local` mask uses; a single artifact serves many destinations, so the count costs
argv length, not files.

The one asymmetry that cannot be removed: the container has a single namespace shared by the agent
and every command, so the masks are a **snapshot taken at container start**. An entry that appears
while the container runs is not masked until the next start, where the host mode masks it for the
next command (decision 10). The container's lifetime is the session, so the window is one session
long; the alternative - an inner per-command layer inside the container - is the non-goal.

The walk lives in `tools/` (the exclusion policy) and the supervisor imports it, the same direction
as the shared mount resolution (decision 7): `tools/` never imports `sandbox/`, and a policy exists
once. Derived data (the verdicts) is rendered twice, by two renderers.

### 19. The container reads a private config copy, and the key is consumed

Inside one namespace a file is unreachable for a command only when it no longer exists, so the
container's config directory cannot stay mounted as it is. The supervisor instead materializes a
private copy in its temp area - `config.json`, the selected profile file, and the key file at the
relative location it has in the host config directory - and mounts *that* read-write at the
container's config path. Everything else the host config directory holds (other profiles and their
keys, backups) never enters the container, which is a second improvement the copy buys: today all
of it is visible to a command.

A copy is also what makes consumption possible: a bind *target* cannot be unlinked (EBUSY), while a
file inside the copied directory is an ordinary file, so the agent can delete it. The supervisor
therefore starts the containerized agent with `--consume-api-key`, which makes the agent remove the
resolved key file immediately after `Config.load` has read it (fail loudly if it cannot), and the
supervisor deletes the whole copy on exit. After startup no process in the container - the agent's
children included - can read the key. The flag is a startup argument for the reason decision 1
gives, and it is supervisor-internal - but it deletes the file it resolves, so a slip in a direct
run would destroy the user's real key. Consumption is therefore valid only together with
`--no-inner-sandbox`, the flag the supervisor always sets and a direct run sets only on purpose;
without it the agent refuses startup naming both flags, which turns a typo into a message instead
of a deleted credential. The consumption is logged once (path only, never the value).

Two limits stay and are documented rather than papered over: only a key inside the config
directory can be carried into the copy, so a custom `openRouter.apiKeyFile` pointing elsewhere
remains unresolvable in the container (it is today, for the same reason); and `/info` still names
the key *path*, which no longer holds a file after consumption - the honest reading, since `/info`
names the source, never the value.

*Alternative:* keep the read-only host config mount and mask the key inside the container - impossible
without a per-command namespace; *alternative:* mount the host config directory read-write so the
agent can unlink the key in place - it would hand a command the power to delete the user's real
key file.

### 20. One process-scoped sandbox object and one injected command runner

Three things are process-wide and not per session: the memoized probe result, the
`<state dir>/empty-mask`, and the once-per-process dedupe of the missing-cache findings. They live
in one `CommandSandbox` object that `runAgent` constructs once and hands to the session factory.
`--no-inner-sandbox` constructs the same object in the `disabled` state, so `/info` and the spawn
path have one shape instead of two; the composer stays a pure function next to it.

The *spawn* seam is a `CommandRunner` carried by the `ToolContext` - no default, for the same reason
`fileExclusions` has none: an optional collaborator that a construction path forgets would silently
spawn unsandboxed. `DirectCommandRunner` keeps today's behaviour for the disabled case;
`SandboxedCommandRunner` is bound to the session facts (cwd, verified scratch directory, session
temp directory) and composes the view per call. The tools name `sh -c <command> sh <args...>` in
exactly one builder both runners use, so the positional-parameter channel of issue #4 cannot drift
between the modes, and `ProcessRunner` stays the spawn primitive (timeout, cancellation, bounded
stream capture) while taking the argv and the environment instead of composing the shell tail
itself.

*Alternatives:* tool-constructor injection - structurally impossible for the shared local tools,
which are assembled once per process while the view is bound per session; a companion-object
singleton - shorter, but global state leaks between tests and hides the object's lifetime.

## Risks / Trade-offs

- A whitelist view misses a path a build needs (`~/.sdkman`, `~/.nvm`, `/opt/jdk`, a custom
  `-Duser.home` location) → the failure is a loud ENOENT; the remedy is a version-manager root (read-only) or a tier,
  both already mounted for the container.
- `/tmp` is a host directory without a size cap (decision 17) → a runaway build can fill the host
  disk where the container's tmpfs stops at 1 GiB. Accepted for session parity: a command that
  wants to fill the disk can do so in the cwd as well.
- A session rooted at the home (or above it) loses `bash`/`run` → deliberate and named (decision 2):
  the alternative would put `~/.ssh`, `~/.aws` and the browser profiles back into the view. The
  remedies are a project directory and `--no-inner-sandbox`.
- A tier that names the home (or another wide path) re-exposes `~/.ssh`, `~/.aws`, `~/.gnupg` and
  browser profiles to the shell → accepted as the user's declaration (decision 2): the file tools
  read the same bytes through the same tier and the container mounts the same list, so refusing it
  would split the modes. The credentials this change targets stay masked, and walking that tier
  costs ~670 ms per command (`$HOME`, 52,435 directories - inside the bound, decision 11).
- No `~/.local/bin`, no `SSH_AUTH_SOCK`, no `~/.aws`, no `~/.config`, no Docker socket →
  deliberate; the affected tools fail visibly (a run configuration that shells out to `docker`
  cannot reach `/var/run/docker.sock`, which no tier can grant because tiers are directories). A
  user needing one has `--no-inner-sandbox`.
- Masking differs from refusal in error shape → the spec states it; tool messages keep naming the
  rule for the file tools.
- `/sys` is the host's sysfs, read-only: a command can read hardware, device and cgroup facts (interface names, CPU
  topology, no credential) → accepted for container parity; the layer bounds
  what a command can *use*, not what it can infer about the machine.
- A pathological tree (thousands of `.env*.local` names) turns into thousands of mounts → accepted (decision 11): it is
  a function of a tree the directory bound admits, and such a project fails
  loudly on bubblewrap's 9000-argument cap (or the kernel's argv limit beyond it) rather than
  silently.
- The shell sees a `.env*.local` that appeared inside a cache directory, while `read_file` refuses
  it everywhere → accepted: caches hold generated content, and walking them would cost ~270 ms per
  command. A cache directory configured as a tier *is* walked, because a tier is user intent.
- The container is weaker than this layer in three places that stay: its mask is a snapshot taken
  at container start (one namespace, one mount set - an entry that appears later is not masked
  until the next start), the host config directory is not mounted at all (so a custom
  `openRouter.apiKeyFile` outside it still does not resolve there), and the state directory is
  mounted read-write, so a command can read the session records. Follow-up, not part of this
  change.
- Cache-derived credentials inside a *shared cache leaf* (`~/.m2/settings.xml`,
  `~/.cargo/credentials.toml`) stay readable in both modes; `~/.gradle/gradle.properties` is not,
  because the Gradle home is private (decision 14).
- The host git config is not in the view, as in the container: the identity is forwarded through
  `GIT_AUTHOR_*`/`GIT_COMMITTER_*`, but `commit.gpgsign`, a signing key, aliases and `url.insteadOf`
  rewrites do not apply → a repository that requires signed commits fails visibly in both modes;
  the remedy is `--no-inner-sandbox` or a repository setting the user chooses.
- A host without a usable helper loses `bash`/`run` (not the agent) → `/info` and every
  command's message name the cause and the remedy; the container mode remains the fallback.
- A slow (not broken) helper is reported `unavailable` after the 10 s probe budget (decision 9) and
  the verdict is cached, so it needs a restart → accepted; the budget serves `/info`, which must
  answer, and 5 s per invocation is far above bwrap's normal start.
- Per-command process lifetime: no Gradle daemon survives between commands, because the view's
  Gradle home is a private tmpfs and bubblewrap caps the process lifetime (decision 14). The
  container keeps one daemon for the whole session, so host mode is *slower* here, not equal →
  the run configurations' timeouts already assume a cold daemon, and the shared cache leaves keep
  a re-run from re-downloading or re-transforming.
- The shared resolution moves code out of `sandbox/` → a one-time move with its tests; the
  container argv pin table must stay green unchanged.
