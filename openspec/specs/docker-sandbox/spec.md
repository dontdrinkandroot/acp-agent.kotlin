# docker-sandbox Specification

## Purpose

Defines the sandbox entry point: how the agent is launched inside a Docker container with the
host project, the host's caches and exactly the configured trust paths, and how the supervisor
process relays the protocol without interpreting it.

## Requirements

### Requirement: The sandbox has its own entry point

The repository SHALL provide two launch wrappers: a direct one that execs the agent, and a
sandbox one that ensures the container image and execs the supervisor. Both SHALL exec an
installed release and never build at launch. The wrappers SHALL forward the agent's arguments
unchanged; the sandbox wrapper consumes its own `--rebuild`. The supervisor SHALL add
`--no-inner-sandbox` and `--consume-api-key` to the containerized agent's arguments.

#### Scenario: An unknown argument exits 2

- **WHEN** the sandbox wrapper is started with an argument the agent does not accept
- **THEN** it exits with code 2

#### Scenario: The profile reaches the agent

- **WHEN** the wrapper is started with `--profile work`
- **THEN** the containerized agent's argv carries the same flag and value

#### Scenario: A launch without an installed release fails by name

- **WHEN** either wrapper is started while no release is installed
- **THEN** it exits non-zero naming the command that installs one, and no build runs

#### Scenario: The container disables the inner sandbox

- **WHEN** the container command is composed
- **THEN** the containerized agent's argv carries `--no-inner-sandbox`, and no environment variable
  selects the mode

#### Scenario: A forwarded flag does not double up fatally

- **WHEN** the user passes `--no-inner-sandbox` to the sandbox wrapper
- **THEN** the containerized agent's argv carries it twice without failing, because the supervisor
  adds its own occurrence

### Requirement: The wrapper never pulls the image
The sandbox wrapper SHALL inspect the image and build it locally when it is missing or when a
rebuild is requested. It SHALL never pull, so updating the upstream image stays an explicit
`docker pull`.

#### Scenario: A missing image is built
- **WHEN** the image is not present locally
- **THEN** the wrapper builds it with the local build script before running it

#### Scenario: An existing image is used
- **WHEN** the image is present locally and no rebuild was requested
- **THEN** no build runs

### Requirement: The supervisor relays bytes and never parses the protocol
The supervisor SHALL copy the container's stdout to its own stdout and the container's stderr
to its own stderr without merging them, SHALL NOT interpret ACP messages, and SHALL write
nothing to stdout itself.

#### Scenario: Both streams stay separate
- **WHEN** the container writes to stdout and stderr
- **THEN** each arrives on the matching stream of the supervisor

#### Scenario: The relay is byte-transparent
- **WHEN** the client sends a request through the supervisor
- **THEN** the container receives the same bytes and its answer reaches the client unchanged

### Requirement: stdin EOF is a half-close, not a kill
When the supervisor's stdin reaches EOF it SHALL close the child's stdin and keep waiting, so
the agent can finish its shutdown flush. Signals sent to the supervisor SHALL be forwarded to
the container, and the container's exit code SHALL become the supervisor's exit code.

#### Scenario: EOF does not kill the container
- **WHEN** the client closes the supervisor's stdin
- **THEN** the container keeps running until it exits on its own and its final output still arrives

#### Scenario: SIGTERM is forwarded
- **WHEN** the supervisor receives SIGTERM
- **THEN** the container receives it and the supervisor waits a bounded time

#### Scenario: The exit code propagates
- **WHEN** the container exits with a non-zero code
- **THEN** the supervisor exits with the same code

#### Scenario: A missing docker is named
- **WHEN** no docker CLI is resolvable on `PATH`
- **THEN** the supervisor exits 127 with a message naming docker

### Requirement: The project is mounted at its identical path
The launch directory SHALL be bind-mounted read-write at the identical in-container path and
SHALL be the container's working directory, so paths in the agent's answers stay valid on the
host. The launch directory is assumed to be the session working directory.

#### Scenario: The project bind and workdir
- **WHEN** a sandbox is started from a project directory
- **THEN** the argv carries that directory as both mount and workdir

### Requirement: The container is hardened
The container SHALL run with all capabilities dropped, `no-new-privileges`, a read-only root
filesystem unless `sandbox.rwRootfs` is set, a tmpfs at `/tmp`, and the host user's uid and gid.

#### Scenario: The hardening flags
- **WHEN** the container command is composed
- **THEN** it carries the dropped capabilities, the non-privileged flag, the read-only rootfs and the host uid/gid

#### Scenario: The uid matches the host user
- **WHEN** the supervisor runs as a user
- **THEN** the container runs with that user's real uid and gid

#### Scenario: A writable rootfs is opt-in
- **WHEN** `sandbox.rwRootfs` is true
- **THEN** the read-only flag is absent

### Requirement: Host networking is the default
The container SHALL use the host network namespace by default, so the container can reach
host-loopback services and Gradle daemons can hand over their locks. `sandbox.network` SHALL
select an explicit network instead, and the host gateway name SHALL be mapped either way.

#### Scenario: Host network by default
- **WHEN** no network is configured
- **THEN** the argv carries host networking and the loopback host mapping

#### Scenario: An explicit network
- **WHEN** `sandbox.network` names a network
- **THEN** that network is used and the gateway mapping points at the host gateway

### Requirement: The container home is a private overlay
The container home SHALL be a tmpfs, or the configured named volume, with uid-mapped tmpfs
mounts for `~/.local`, `~/.local/share`, `~/.local/state` and - when a config directory is
mounted - `~/.config`, so no mount point is created root-owned inside the container.

#### Scenario: The home overlay mounts
- **WHEN** the container command is composed
- **THEN** it carries the home tmpfs and the per-directory uid mounts

#### Scenario: A named volume replaces the home tmpfs
- **WHEN** `sandbox.homeVolume` is set
- **THEN** the volume is mounted as home instead of the tmpfs

### Requirement: Host tool caches are shared at their own paths
With cache sharing enabled, a cache configured by environment variable SHALL be mounted at its
identical in-container path with the variable forwarded unchanged; a set-but-unusable cache
configuration (relative, `/`, uncreatable) SHALL fail loudly. Without a configured variable, an
existing default cache directory SHALL be mounted at the tool's in-container default and the
variable SHALL be pinned to it. `sandbox.mountCaches: false` SHALL disable all cache mounts and
cache forwarding.

#### Scenario: An explicit cache is identity-mounted
- **WHEN** a cache variable such as `UV_CACHE_DIR` is set
- **THEN** the directory is mounted at the same path and the variable is forwarded verbatim

#### Scenario: An invalid cache configuration fails before docker runs
- **WHEN** a cache variable points at a relative path, `/` or an uncreatable directory
- **THEN** the supervisor fails before starting the container

#### Scenario: The toggle disables sharing
- **WHEN** `sandbox.mountCaches` is false
- **THEN** no cache mount and no cache variable is composed

### Requirement: Gradle shares only its caches
The whole Gradle user home SHALL NOT be shared. Instead the container SHALL get a private,
exec-allowed Gradle home tmpfs and, on top of it, the shared content-addressed cache leaves -
downloaded modules, wrapper distributions, JDKs and the version-bound transform and generated-jar
caches - so host and container daemons never share a daemon registry, log or configuration-cache
key.

#### Scenario: Cache leaves are shared read-write
- **WHEN** a host Gradle home exists and cache sharing is enabled
- **THEN** the cache leaves are mounted at their in-container paths over a private Gradle home

#### Scenario: Version directories from wrapper distributions are shared
- **WHEN** the host holds wrapper distributions for a Gradle version that has no cache directory yet
- **THEN** that version's cache directory is still shared

### Requirement: The Android SDK is mounted only when it is real
An explicit `ANDROID_HOME` or `ANDROID_SDK_ROOT` SHALL win over the other, be identity-mounted
and forwarded; a set-but-unusable value SHALL fail loudly. Without a variable, an existing
default SDK directory SHALL be relocated to the container default with both variables pinned.

#### Scenario: Explicit SDK
- **WHEN** `ANDROID_HOME` is set to an existing directory
- **THEN** it is mounted at the same path and both variables carry that path

#### Scenario: An unusable SDK path fails loudly
- **WHEN** the SDK variable is relative, `/`, or names a missing directory
- **THEN** the supervisor fails before starting the container

### Requirement: The permission lists are the mount list
The merged `permissions.*` lists (file plus project overlay) SHALL be mounted at their identical
paths - readable read-only, writable read-write, a path in both mounted read-write once - before
the built-in mounts, shallowest first. A configured directory that does not exist SHALL abort
the sandbox.

#### Scenario: Tiers mount with their mode
- **WHEN** both permission lists name directories
- **THEN** each is mounted with the matching mode at its host path

#### Scenario: A duplicate entry mounts once, writable
- **WHEN** a path is listed as both readable and writable
- **THEN** exactly one read-write mount is emitted

#### Scenario: A missing directory aborts
- **WHEN** a configured directory does not exist
- **THEN** the supervisor fails before starting the container

#### Scenario: Paths under a covered root are skipped with a warning
- **WHEN** a permission entry lies inside the project, the container home or a tmpfs path
- **THEN** no extra mount is emitted and a warning states the skip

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

- **WHEN** a `.env.local` or `.env.prod.local` or an `.aiignore`-excluded entry exists in the
  project or a tier, at the top level or below
- **THEN** the container sees an empty read-only file or directory there, caches and the scratch
  directory are not walked, and the mask artifacts are removed on exit

#### Scenario: A dev or test override stays visible

- **WHEN** the project holds `.env.dev.local` or `.env.test.local` and no project rule excludes it
- **THEN** the container sees the file as it is, because the code floor spares those names

#### Scenario: A policy file stays read-only

- **WHEN** the project holds `.aiignore` or a `.ddr-acp-agent/` entry
- **THEN** the container sees it readable but read-only

#### Scenario: No agent configuration variable crosses the boundary

- **WHEN** the container environment is composed
- **THEN** it carries no `DDR_ACP_AGENT_*` or key-bearing variable

### Requirement: An installed release outlives the install that replaces it
Installing SHALL create a new release and repoint the current one atomically, SHALL NOT modify or
remove a release a running launcher is using, and SHALL remove a release only when it is neither
current nor leased by a live launcher. Reinstall frequency therefore cannot affect a running
session.

#### Scenario: Reinstalling during a running session
- **WHEN** a release is installed while an agent launched from the previous release still runs
- **THEN** that agent keeps reading the files it started with and its next class load succeeds

#### Scenario: A leased release survives pruning
- **WHEN** a release is no longer current but a live launcher leases it
- **THEN** installing another release leaves it in place

#### Scenario: A superseded release of a dead launcher is pruned
- **WHEN** a release is neither current nor leased by any live process
- **THEN** the next install removes it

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

### Requirement: The Android user home is shared only when it is real

With cache sharing enabled, the host's Android user home SHALL be shared read-write. An explicit
`ANDROID_USER_HOME` SHALL be an existing absolute directory, be identity-mounted and forwarded;
otherwise an existing `$HOME/.android` SHALL be mounted at the container's home with the variable
pinned. adb's fixed `$HOME/.android` lookup SHALL keep working when the variable names another
directory. An unusable value SHALL fail before the container starts.

#### Scenario: An explicit Android user home is identity-mounted

- **WHEN** `ANDROID_USER_HOME` names an existing host directory
- **THEN** it is mounted at that identical path and the container receives the variable with that value

#### Scenario: The default Android user home is relocated

- **WHEN** `ANDROID_USER_HOME` is unset and `$HOME/.android` exists on the host
- **THEN** it is mounted at the container home's `.android` and the variable is pinned to that container path

#### Scenario: A relocated preference directory keeps adb's home

- **WHEN** `ANDROID_USER_HOME` names a directory other than `$HOME/.android` and the host has both
- **THEN** both are mounted - the preferences at their path with the variable forwarded, `$HOME/.android`
  at the container home's `.android`

#### Scenario: An unusable Android user home fails loudly

- **WHEN** `ANDROID_USER_HOME` is relative, `/`, or names a missing directory
- **THEN** the supervisor fails before starting the container, naming the variable

#### Scenario: The toggle disables the sharing

- **WHEN** `sandbox.mountCaches` is false
- **THEN** no Android user home mount and no Android user home variable is composed
