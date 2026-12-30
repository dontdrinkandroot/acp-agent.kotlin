# inner-sandbox Specification

## Purpose

Bounds `bash` and `run`: each command executes inside an inner mount sandbox that
shows the system roots, the project, the trusted tiers and the tool caches, and nothing
host-private, with a rebuilt environment, so a model-composed command reaches neither the agent's
credentials nor the host's private files.

## Requirements

### Requirement: Commands run inside an inner sandbox unless it is disabled

`bash` and `run` SHALL use the inner mount-namespace sandbox unless started with `--no-sandbox`;
only command processes are bounded. The startup argument alone selects the mode. Permissions remain
agent-side and precede execution. A cwd at or above the agent user's home SHALL be refused because
its bind would expose the host home.

#### Scenario: A command is sandboxed by default

- **WHEN** a command is executed and the agent was not started with `--no-sandbox`
- **THEN** it runs inside the inner sandbox

#### Scenario: The startup argument disables it

- **WHEN** the agent was started with `--no-sandbox`
- **THEN** commands run directly, without a sandbox process, while agent-side permission checks still apply

#### Scenario: No environment variable selects the mode

- **WHEN** the agent environment contains a sandbox-related variable but the startup argument is absent
- **THEN** commands still run inside the inner sandbox

#### Scenario: Both command tools use the same view

- **WHEN** `run` executes a run configuration
- **THEN** it sees exactly what `bash` sees

#### Scenario: A refused call never reaches the sandbox

- **WHEN** the permission policy refuses or the user rejects a command
- **THEN** no sandbox is created and nothing executes

#### Scenario: A session rooted at the home is refused

- **WHEN** the session cwd is the agent user's home directory or one of its ancestors
- **THEN** the command fails naming the cwd and the two ways out, and no sandbox is created

#### Scenario: A project inside the home is fine

- **WHEN** the session cwd is a directory inside the home, such as a dotfiles checkout
- **THEN** the command runs inside the sandbox, with the private home, not the host home

#### Scenario: The agent process is outside the command view

- **WHEN** a file tool or an MCP tool is called
- **THEN** it is not wrapped in the command sandbox; only `bash` and `run` receive that view

### Requirement: The view holds the system roots, the project and the tiers

The sandbox SHALL rebuild the view from an empty filesystem root: system directories and `/sys`
read-only, a fresh procfs in a private PID namespace, a private IPC namespace, the minimal `/dev`, a
private home holding no host files, the session's temp directory at `/tmp`, the session cwd and the
agent's scratch directory read-write, and the tiers with their mode. A tier inside the cwd SHALL
keep the cwd's mount.

#### Scenario: The temp directory lasts as long as the session

- **WHEN** one command writes a file into `/tmp` and a later command of the same session reads it
- **THEN** the read succeeds because the same session temp directory is mounted for both commands

#### Scenario: The project is writable, the home holds no host files

- **WHEN** a command prints its working directory and lists its home
- **THEN** the cwd is the session directory, which it can write, and the home holds no host files (only the tool-cache
  mounts, if any)

#### Scenario: Tiers keep their mode

- **WHEN** a command writes into a writable tier and into a readable-only tier
- **THEN** the first write succeeds and the second fails

#### Scenario: A path in both tiers is mounted once writable

- **WHEN** the same existing directory outside the cwd occurs in the readable and writable tiers
- **THEN** exactly one read-write tier mount is emitted for that directory

#### Scenario: Host-private paths do not exist

- **WHEN** a command names the user's `~/.ssh`, a host path outside the view, or the config
  directory holding the API key file
- **THEN** the path is absent or empty and its content is unreadable

#### Scenario: Host processes are invisible

- **WHEN** a command lists the processes of its `/proc`
- **THEN** it sees only its own process tree, and the agent's root is not reachable through
  `/proc`

#### Scenario: Host IPC objects are unreachable

- **WHEN** a command lists the SysV shared-memory segments and semaphores, and the host holds some
- **THEN** it sees none of them, because it has its own IPC namespace

#### Scenario: Host binaries and TLS work

- **WHEN** a command runs a host binary or opens an HTTPS connection
- **THEN** the system directories are readable and the certificate store is found

#### Scenario: Shared memory is writable

- **WHEN** a command creates a POSIX shared-memory object under `/dev/shm`
- **THEN** it succeeds, because `/dev/shm` is a private, writable tmpfs

#### Scenario: Hardware facts are readable, not writable

- **WHEN** a command reads `/sys` and then writes into it
- **THEN** the read succeeds and the write fails, because `/sys` is mounted read-only

#### Scenario: A missing tier keeps the direct-run warning

- **WHEN** a configured directory tier does not exist on the host
- **THEN** the command runs without a mount for it and the existing configuration warning is logged

#### Scenario: A tier inside the cwd keeps the cwd's mode

- **WHEN** a configured tier lies inside the session cwd
- **THEN** the view carries only the cwd's read-write mount for it, and the existing warning states
  the skip

#### Scenario: A tier around the cwd keeps it writable

- **WHEN** a configured read-only tier contains the session cwd
- **THEN** the cwd stays writable inside the tier's read-only mount

#### Scenario: A wide tier is honored like any other

- **WHEN** a configured tier is the home directory or one of its ancestors
- **THEN** it is mounted with its configured mode, because a tier is the user's declaration, while
  the credentials stay out of the view

#### Scenario: The scratch directory stays readable and writable

- **WHEN** a command reads or writes the agent's scratch directory, at its resolved path and also
  when that path lies under `/tmp`
- **THEN** both succeed, because the explicit mount wins over the session temp directory

### Requirement: The credentials stay out of the view

The agent's state and config directories and the API key file SHALL expose no content to a
command: absent when no bound path contains them, masked when one does.

#### Scenario: A custom key file inside a bound path is masked

- **WHEN** `openRouter.apiKeyFile` names a key file inside the cwd or a configured tier
- **THEN** a command reads it empty and cannot write to it

#### Scenario: A tier around the config directory exposes no key

- **WHEN** a configured tier contains the agent's configuration directory
- **THEN** that directory stays out of the view, so the API key file is unreachable

#### Scenario: The agent's state directory is masked

- **WHEN** the agent's state directory lies inside the cwd or a tier
- **THEN** a command cannot read a session record through it

### Requirement: The view holds the caches, with a private Gradle home

With `sandbox.mountCaches` enabled (the default) the tool caches SHALL be mounted read-write at the
tool's own paths and their variables forwarded. The Gradle home SHALL stay private, with only its
cache leaves shared read-write. The switch SHALL apply to this per-command view.

#### Scenario: A cache persists between commands

- **WHEN** a command writes into a tool cache that exists at the host's default location
- **THEN** the next command of the session sees the written content, because the view mounts it
  where it lies and pins the tool's variable to that path

#### Scenario: An explicit cache is identity-bound and forwarded

- **WHEN** a cache variable names an existing absolute directory outside the session cwd
- **THEN** that directory is bound at the same host path and the variable keeps its configured value

#### Scenario: The cache switch disables sharing

- **WHEN** `sandbox.mountCaches` is false
- **THEN** no tool-cache or Gradle-cache mount is composed and no cache variable is forwarded

#### Scenario: The Gradle home stays private, its cache leaves persist

- **WHEN** a command writes into the private Gradle home and into a shared Gradle cache leaf
- **THEN** the next command sees only the leaf's content, not the registry or `gradle.properties`

#### Scenario: A Gradle home inside the project stays the project's

- **WHEN** the resolved Gradle home lies inside the session cwd
- **THEN** no private Gradle home is composed, because the cwd's read-write mount already shows it

#### Scenario: A missing default cache is not an error

- **WHEN** a tool's default cache directory does not exist on the host
- **THEN** no mount is composed for it, the condition is reported once per process, and the command
  still runs

#### Scenario: An explicit unusable cache fails the command

- **WHEN** a cache variable names a relative path, the root, or a directory that does not exist
- **THEN** the command fails with a message naming the variable

### Requirement: Exclusions bound the command view

A path inside the working directory or a trusted tier that the exclusion policy excludes on the read
axis SHALL be masked in the view - a file reads empty and refuses a write, a directory is empty and
read-only. A path excluded on the write axis only SHALL stay readable and refuse writes. Only
entries that exist when the command starts are masked, and the walk covers every depth. A walk that
cannot judge a directory SHALL fail the command instead of leaving it unwalked.

#### Scenario: An existing coded secret is unreadable and unwritable

- **WHEN** a coded secret such as `.env.local` or `.env.prod.local` exists in the working directory
  when the command starts, at any depth
- **THEN** reading it yields empty content and writing to it fails

#### Scenario: Dev and test env overrides stay visible

- **WHEN** `.env.dev.local` or `.env.test.local` exists in the working directory when the command
  starts and no project rule excludes it
- **THEN** the command can read and write it, because the code floor spares those names

#### Scenario: The mask's source cannot be poisoned

- **WHEN** a command writes into the agent's state directory, where the masks' source file lives
- **THEN** the write fails or the directory is absent, and a masked file still reads empty

#### Scenario: A project rule hides a file from the shell

- **WHEN** an `.aiignore` rule excludes a file inside the cwd
- **THEN** a command cannot read that file's content

#### Scenario: A masked directory refuses writes

- **WHEN** a command writes into a directory excluded by an `.aiignore` rule
- **THEN** the write fails, because the masked directory is read-only

#### Scenario: A secret in a trusted tier is masked too

- **WHEN** `.env.local` or `.env.prod.local` lies in a readable or writable tier, at any depth
- **THEN** it is masked like one in the working directory

#### Scenario: A policy file cannot be modified

- **WHEN** a command writes to `.aiignore` or to any entry of `.ddr-acp-agent/`
- **THEN** the write fails

#### Scenario: A broken rule file fails the command

- **WHEN** an `.aiignore` of the chain cannot be parsed
- **THEN** the command fails naming the file, instead of running with the rule ignored

#### Scenario: An unreadable directory fails the command

- **WHEN** a directory of the working directory or of a tier cannot be read
- **THEN** the command fails naming the path, instead of running with that subtree unwalked

#### Scenario: A secret created by the command itself is not covered

- **WHEN** a command creates a `.env.local` in the working directory that did not exist when it
  started
- **THEN** that command can read its own file, and the next command sees it masked

#### Scenario: Cache, scratch and temp directories are not walked

- **WHEN** a `.env.local` lies in a tool cache, in the agent's scratch directory or in `/tmp`
- **THEN** the shell can read it, because the promise covers the secrets the user wrote

### Requirement: A command receives a rebuilt environment

A command SHALL NOT inherit the agent's environment. It SHALL receive a closed set of identity,
terminal, locale, git-identity and cache variables plus `PWD` naming the view's cwd, and a
path-valued variable SHALL be forwarded only when its value lies inside the view, `PATH` excepted
because a search path grants no access; no secret-bearing variable SHALL be forwarded.

#### Scenario: The API key is not in the environment

- **WHEN** the agent's environment holds the API key or a token
- **THEN** the command's environment does not carry the variable or its value

#### Scenario: Identity and locale survive

- **WHEN** a command commits or prints text
- **THEN** the host git identity applies, and `HOME`, `PATH`, `TERM` and the locale are set

#### Scenario: A path outside the view is not forwarded

- **WHEN** a forwarded variable's value is a host path outside the view
- **THEN** its value is replaced by the view's path or the variable is omitted

#### Scenario: The SSH agent is not reachable

- **WHEN** the host exports `SSH_AUTH_SOCK`
- **THEN** the command does not receive it and signing fails with a permission error

### Requirement: A command keeps the host network

The sandbox SHALL share the host network namespace and SHALL NOT create a private one.

#### Scenario: Loopback and egress work

- **WHEN** a command reaches a loopback service of the host and downloads a dependency
- **THEN** both succeed

### Requirement: An unusable sandbox fails the first command loudly

When the sandbox cannot be created - the helper is missing or too old, or the kernel refuses the
namespaces - `bash` and `run` SHALL fail with a message naming the cause, a remedy and
`--no-sandbox`, and SHALL NOT run the command unsandboxed instead, not even with a warning.
The check SHALL run once per process on first use - a command or `/info` - under a bounded
timeout, and its result, failure included, SHALL be reused.

#### Scenario: The helper is missing

- **WHEN** no sandbox helper is resolvable on `PATH`
- **THEN** the first command fails naming the missing helper and the startup argument

#### Scenario: The kernel refuses the namespaces

- **WHEN** the helper is installed but cannot create its namespaces
- **THEN** the first command fails naming the refusal and the remedy

#### Scenario: A hanging helper is bounded

- **WHEN** the helper neither answers nor exits within the probe's budget (5 s per invocation,
  10 s in total)
- **THEN** the first command fails naming the timeout and the startup argument, and `/info` answers
  `unavailable` with the same cause

#### Scenario: No silent fallback

- **WHEN** the sandbox is unavailable
- **THEN** no command of that session runs outside the sandbox

#### Scenario: The failure is not retried

- **WHEN** the check failed and another command is called
- **THEN** it fails with the same message and the check is not repeated

### Requirement: A start that fails after the check keeps the helper's diagnostics

A sandbox start that fails although the check passed - the host changed under the running process,
or one mount of the view cannot be created - SHALL fail with the same named message, cause, remedy
and `--no-sandbox` included, and SHALL keep the helper's own diagnostic lines verbatim.

#### Scenario: A start that fails after the check is named too

- **WHEN** the helper refuses the namespace at spawn time or one mount of the view cannot be
  created
- **THEN** the command fails with the cause, the remedy and the startup argument, and its text
  keeps the helper's own diagnostic lines

### Requirement: The state is reported by /info

`/info` SHALL report the inner sandbox's state: active with the helper's version, disabled by
`--no-sandbox`, or unavailable with the cause. The state SHALL be resolved on first use, so the
answer is never unknown; answering costs no tokens and leaves no session trace.

#### Scenario: The state is named

- **WHEN** `/info` is answered
- **THEN** one line states whether the inner sandbox is active, disabled or unavailable

#### Scenario: The first /info resolves the state

- **WHEN** `/info` is answered before any command ran
- **THEN** the reply carries a definite state, because answering triggers the check, and no model
  request is made

#### Scenario: The disabled state costs no probe

- **WHEN** the agent was started with `--no-sandbox` and `/info` is answered
- **THEN** the state is `disabled` and no helper is started

### Requirement: The view is composed per command without writing to the host

The view SHALL be composed for every `bash` and `run` invocation, so an entry that appears while
a command runs is masked for the next one. Composition SHALL NOT create, delete or modify
anything on the host, SHALL NOT block the agent's handling of other requests, and SHALL fail
loudly when it exceeds its directory, entry or time bound or its composition deadline.

#### Scenario: A rule edit applies from the next command

- **WHEN** an `.aiignore` rule is edited between two commands
- **THEN** the next command honors the edited rules

#### Scenario: A secret appearing mid-turn is masked for the next command

- **WHEN** a `.env.local` is created by another process while a command runs
- **THEN** the next command cannot read it

#### Scenario: Nothing is created on the host

- **WHEN** the view is composed
- **THEN** no directory or file is created, deleted or modified on the host

#### Scenario: An oversized tree fails the command

- **WHEN** the composition exceeds its directory, entry or time bound for a walked root
- **THEN** the command fails naming that root and the bound

#### Scenario: A hung host query fails the command without blocking the agent

- **WHEN** a host query of the composition does not answer within the composition deadline
- **THEN** the command fails naming the deadline and the startup escape, while the agent keeps
  answering other requests

#### Scenario: A cancelled turn does not wait for a pending composition

- **WHEN** the turn is cancelled while the command view is still being composed
- **THEN** the tool call ends promptly and no sandbox process is started

### Requirement: The Android user home persists between commands

With `sandbox.mountCaches` enabled, the host's Android user home SHALL be mounted read-write at its
own path and `ANDROID_USER_HOME` SHALL be pinned to it. An explicit `ANDROID_USER_HOME` SHALL be an
existing absolute directory; a missing default `$HOME/.android` SHALL compose no mount, be reported
once per process and keep the command running. The directory is tool-owned state, not covered by the
exclusion walk.

#### Scenario: A keystore written by one command is seen by the next

- **WHEN** a command writes into the Android user home at its host default location
- **THEN** the next command of the session sees the written file at the same path, where
  `ANDROID_USER_HOME` names it, as does a host build

#### Scenario: An explicit Android user home is bound where it lies

- **WHEN** `ANDROID_USER_HOME` names an existing host directory
- **THEN** the view binds it at that path and a command reads the variable with that value

#### Scenario: A relocated preference directory keeps adb's home

- **WHEN** `ANDROID_USER_HOME` names a directory other than `$HOME/.android` and the host has both
- **THEN** a command can read the preferences at their path and adb's key at `$HOME/.android`

#### Scenario: A missing default is reported, not created

- **WHEN** `ANDROID_USER_HOME` is unset and `$HOME/.android` does not exist on the host
- **THEN** no mount is composed for it, the condition is reported once per process, and the command
  still runs

#### Scenario: An explicit unusable value fails the command

- **WHEN** `ANDROID_USER_HOME` is relative, `/`, or names a directory that does not exist
- **THEN** the command fails with a message naming the variable

#### Scenario: The cache switch disables the sharing

- **WHEN** `sandbox.mountCaches` is false
- **THEN** no Android user home mount is composed and no Android user home variable is forwarded

### Requirement: The Android SDK is shared only when it is real

With `sandbox.mountCaches` enabled, the selected explicit SDK variable (`ANDROID_HOME` first, then
`ANDROID_SDK_ROOT`) SHALL name an existing absolute directory and SHALL be visible at that host
path, with both variables pinned to the selected value. Without either, an existing
`$HOME/Android/Sdk` is shared and pinned at that path. A missing default composes nothing; an
unusable selected value fails the command naming the variable.

#### Scenario: An explicit SDK is identity-bound and pinned

- **WHEN** the selected explicit SDK variable names an existing absolute directory outside the session cwd
- **THEN** that directory is bound at the same host path and both variables carry the selected value

#### Scenario: Android home wins over SDK root

- **WHEN** both variables are set and `ANDROID_HOME` names an existing directory
- **THEN** `ANDROID_HOME` is selected, both variables carry its value, and the `ANDROID_SDK_ROOT` value is not used

#### Scenario: The default SDK is bound where it lies

- **WHEN** neither variable is set and `$HOME/Android/Sdk` exists outside the session cwd
- **THEN** that host directory is bound at the same path and both variables are pinned to it

#### Scenario: An SDK inside the cwd keeps the host path

- **WHEN** the selected SDK lies inside the session cwd
- **THEN** no additional mount is needed and both variables still name the host path

#### Scenario: A missing default SDK is not an error

- **WHEN** neither variable is set and `$HOME/Android/Sdk` does not exist
- **THEN** no SDK mount or variable is composed and the command still runs

#### Scenario: An unusable explicit SDK fails the command

- **WHEN** the selected variable is relative, `/`, or names a missing directory
- **THEN** the command fails naming that variable

#### Scenario: The cache switch disables SDK sharing

- **WHEN** `sandbox.mountCaches` is false and an SDK is configured
- **THEN** no SDK mount or Android SDK variable is composed

### Requirement: The exclusion walk revalidates cached directory state across commands

Within a session, a command's exclusion masks SHALL be revalidated from the directory state
recorded by the previous command instead of re-enumerating every walked root: an unchanged
directory (same identity and change time) contributes its recorded masks without being enumerated,
while a changed directory, changed rule file or changed walk input is scanned again. A failed walk
SHALL commit no state, and reused entries still count against the bounds.

#### Scenario: An unchanged tree reuses its recorded masks

- **WHEN** a second command is composed for a session and the walked directories, rule files and
  walk inputs did not change
- **THEN** the view carries the same masks as for the first command and no walked directory is
  enumerated again

#### Scenario: A change inside a directory is scanned again

- **WHEN** an entry is added to, removed from or renamed in a directory between two commands
- **THEN** the next command's view reflects the change and only that directory's subtree is
  enumerated again

#### Scenario: A rule edit is revalidated

- **WHEN** a rule file consulted by the exclusion chain changes between two commands
- **THEN** the next command evaluates the edited rules for the directories the rule file governs

#### Scenario: A failed walk is retried from scratch

- **WHEN** a walk failed and the cause is gone by the next command
- **THEN** the next command enumerates the roots afresh and no partial state from the failed walk
  is reused

#### Scenario: Reused state counts against the bounds

- **WHEN** the revalidated tree exceeds the directory, entry or time bound
- **THEN** the command fails naming the walked root and the bound

#### Scenario: A new session starts without recorded state

- **WHEN** a second session is created for the same working directory
- **THEN** its first command enumerates the roots itself, because recorded state is scoped to one
  session
