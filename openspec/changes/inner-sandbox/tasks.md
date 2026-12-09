# Tasks

## 1. The shared input resolution

- [x] 1.1 Move the mode-neutral inputs out of the supervisor-only package into
  `net.dontdrinkandroot.acpagent.mounts`: the host facts (uid, gid, home, XDG roots, config dir,
  `TERM`, `TZ`, git identity, tool environment), the host probes (`HostProbes`/`RealHostProbes`),
  and the tool-cache table with its validation (relative value, root, against a missing directory)
  and its `sandbox.mountCaches` switch
  plus the Gradle leaf resolution (leaf list, version derivation from the cache and wrapper
  directories) - the table, the rules, the switch and the leaf list are shared; the container's
  create-if-missing step (explicit caches, Gradle leaves) stays container-only (design decision 7; the command view must
  not write to the host). The permission-tier merge
  already lives in `config` (`mergePermissionTiers`) and is only consumed. Keep `HostFacts.cwd` out
  of the moved type - the command view takes the session cwd as an argument, the container view
  keeps its launch directory. One alignment the shared validation forces: the container silently
  ignores a relative `GRADLE_USER_HOME` today, while the command view makes a relative or root
  cache value fatal (design decision 8) - both modes adopt the fatal rule, so the table has one
  behaviour (the container's `mkdir -p` for a missing directory stays container-only). The shared
  table returns a missing *default* candidate only as a command-view finding: the container keeps
  its silent skip, so `SandboxPlan`'s warnings and the exact lists `SandboxPlanTest` pins stay
  unchanged. Verify that
  `sandbox/` and the new package compile and that the existing sandbox tests pass unchanged.
- [x] 1.2 Pin the moved resolution against the same fixture facts the sandbox pin table uses (`uid=1001`, fixture
  paths), so the container plan's argv does not change - `test_class` on
  `SandboxCompositionPinTest`, `SandboxPlanTest`, `SandboxFailLoudlyTest` (plus the new
  relative-`GRADLE_USER_HOME` refusal) and the cache tests, then the full sandbox test package.

## 2. The command view

- [x] 2.1 Write the pure composer: session cwd, tiers, caches, key file, config/state dirs, host
  facts in, an ordered list of mount operations out - empty root, system directories read-only with
  the symlinked `/bin`, `/sbin`, `/lib`, `/lib64` (and `/lib32`/`/libx32` when present) mirrored,
  `/sys` read-only, the `resolv.conf` target bound, a fresh `/proc` in a private PID and IPC
  namespace, the
  minimal `/dev` with a writable `/dev/shm` tmpfs,
  the private home at the host `$HOME` path, the session temp directory on `/tmp`, then the host
  binds sorted
  shallowest destination first (a tier inside the cwd skipped with the container's warning): the
  tiers, the session cwd read-write, the scratch directory read-write at its verified path, the
  tool caches read-write, the private Gradle home at the resolved Gradle home path (explicit
  `GRADLE_USER_HOME` or the host `$HOME/.gradle`) with the host's cache leaves read-write on top,
  and the masks last (a pre-created empty regular file bound `--ro-bind` over a file, a tmpfs plus
  `--remount-ro` over a directory, an
  `--ro-bind` of a write-excluded policy file; the empty file is `<state dir>/empty-mask`, prepared
  by session assembly and never by the composition, and a `/dev/null` bind cannot serve, because
  bwrap's binds are `nodev`; the config and state directories and the resolved
  key file masked wherever a bound path contains them; a session cwd that is the home or an
  ancestor of it fails the composition instead). Test first (`InnerSandboxViewTest`): a project and
  a tier keep their mode, a tier containing the cwd leaves it writable, the home holds no host
  files, a masked file reads empty and refuses a write, a masked directory is empty and refuses a
  write, the scratch directory is readable and writable both at a path under `/tmp` and
  at one outside it, a missing tier is skipped with the configuration warning, a tier inside the
  cwd emits no narrower mount, a tier (and the cwd) containing the config or state directory still
  exposes no key file and no record, a custom key file inside a tier is masked, a cwd at the home
  is refused while a cwd inside the home composes, a tier naming the home is mounted like any
  other tier, `sandbox.mountCaches: false` composes no cache mount and forwards no cache variable;
  the Gradle home carries the leaves but no host registry or `gradle.properties`, and
  a Gradle home inside the cwd composes no private mount. No
  process started.
- [x] 2.2 Give the session its temp directory: session assembly prepares
  `<scratch>/tmp/<sessionId>` (created if missing, agent-owned, `0700`, verified like the scratch)
  next to the scratch preparation, together with the process-wide `<state dir>/empty-mask`
  (`0600`, idempotent - design decision 4), the composer
  binds the temp directory at `/tmp`, and the composition fails naming the path when it is gone. Remove it
  best-effort on `close`/`delete` only when that session runs no turn (otherwise leave it; cleanup
  is hygiene, no sweeper, no retry). Test
  first: two commands of one session
  share `/tmp`, two sessions mount different directories at `/tmp` (the scratch bind still exposes
  a sibling's subdirectory - not an isolation claim), the scratch mount still wins over `/tmp`, and
  a missing
  session temp directory fails the composition.
- [x] 2.3 Add the environment block to the composer: cleared environment, the allowlist (identity,
  terminal, locale, git identity, caches, `PWD`), the path-valued invariant and the `PATH`
  exception. The argv composes `--clearenv` before every `--setenv` and the `--chdir`, so the
  allowlist is the final environment. The composer returns its findings next to the mount list;
  the caller dedupes them once per process, and only this path reports a missing default cache (the container keeps its
  silent skip, design decision 8). Test first: a token
  variable never appears, a path outside
  the view is not forwarded, the identity survives, `PWD` names the session cwd rather than the
  agent's.
- [x] 2.4 Add the enumeration bound (100,000 directories, design decision 11) with the failure
  naming the walked root, and the exclusion walk over the cwd and every tier (caches and the
  scratch directory not walked,
  per design decision 4; the walk builds its own policy instance, so a rule edit applies from the
  next command rather than from the turn's cached verdicts). Masks get no own bound: they derive
  from the walked entries, and a tree that produces an unusable argv fails on bubblewrap's
  9000-argument cap (or the kernel's argv limit beyond it). Test first with a fixture tree: an
  `.aiignore` rule masks its target, an excluded
  directory is masked once (not each descendant), a `.env*.local` in a subdirectory of the cwd and
  in a tier is masked, a symlink named like an excluded entry stays unmasked (a mask would land on
  its target), a write-excluded policy file stays readable and read-only, a broken rule
  file fails the composition, an unreadable directory fails naming the path, an oversized tree fails
  naming the root and the bound.
- [x] 2.5 Pin the composed argv as a table over fixture facts, in the shape the `docker run` pin
  table uses - rows per mount kind (system roots, `/sys` read-only, `/proc` with the private PID
  namespace, `/dev` with the writable `/dev/shm`, home, the session temp directory, cwd, tiers,
  caches, the private Gradle
  home with its shared
  leaves, masks), one row per namespace flag (`--unshare-pid`, `--unshare-ipc`, the shared network,
  `--new-session`, `--die-with-parent`), one row for the order (shallowest destination first, the
  rank that decides equal destinations, masks after all of them) and one negative closure row for
  "no environment variable selects a mode".

## 3. Running commands inside the view

- [x] 3.1 Add `--no-inner-sandbox` and `--consume-api-key` to the strict argument parser (both
  repeatable, `--profile` still at most once, unknown arguments still exit 2) and pin them in
  `AgentArgumentsTest` and in `E2eStartupArgumentsTest`; the error-text assertion naming
  `--profile <name>` changes in `AgentArgumentsTest`, `E2eStartupArgumentsTest` and (for the
  supervisor's own line) `SandboxMain`, in the same commit. The pairing rule (`--consume-api-key` needs
  `--no-inner-sandbox`, exit 2 otherwise, nothing deleted) is checked
  before the config is read.
- [x] 3.2 Compose the view per `bash`/`run` invocation (not once per turn), so a secret that
  appeared while a command ran is masked for the next one; test with a scripted turn: two commands
  compose twice, and an `.env*.local` created by the first is masked for the second. No host writes
  during composition (a test asserts the host tree is unchanged, including a missing default cache
  directory). The composition lives behind design decision 20's seam: one process-scoped
  `CommandSandbox` (probe result, mask path, finding dedupe) constructed in `runAgent`, and a
  `CommandRunner` on the `ToolContext` - required like `fileExclusions`, so a construction path
  cannot fall back to an unsandboxed spawn (`DirectCommandRunner` when disabled, a session-bound
  `SandboxedCommandRunner` otherwise).
- [x] 3.3 Spawn `bash` and `run` through the sandbox when enabled: `ProcessRunner` takes the argv
  and the environment (one shared `sh -c <command> sh <args...>` builder feeds both runners), the
  timeout/cancellation kill reaches the sandbox process (the private PID
  namespace and `--die-with-parent` end the tree), the `run` arguments still arrive as positional
  parameters (the shared `sh -c <command> sh <args...>` builder after the prefix, `"$@"` literal,
  nothing re-quoted),
  and the captured output of a sandboxed command is unchanged. Test first (unit: a command runs in
  its cwd under the wrapper; an argument with a space and a `$` reaches the command verbatim; kill
  leaves no sandbox process). Then run one real `compile` through the `run` configuration under the
  sandbox and record the cold-daemon cost in the change's notes.

## 4. Unavailability

- [x] 4.1 Probe the helper lazily - on the first `bash`/`run` or the first `/info`, whichever comes
  first - bounded (present, version floor 0.7.0 via `--version`, one real sandbox start with a
  minimal view; two bounded invocations, 5 s each and 10 s in total, design decisions 9 and 20), and
  memoize the result behind a lock, failure included, on the process-scoped `CommandSandbox`. Test with a fake helper on
  a private `PATH`:
  missing binary, too old, refusing namespaces, hanging past the budget - each produces a distinct
  message naming cause,
  remedy and `--no-inner-sandbox`, and no command runs unsandboxed; a concurrent `/info` and
  command see the same result.
- [x] 4.2 Convert an unavailable sandbox into a tool error (not a failed turn) naming the escape,
  and report the state in `/info` (active with version, disabled, or unavailable with cause; the
  `CommandSandbox` of design decision 20 is the single source for both).
  Test the three states through the session, including `/info` answered before any command: it
  carries a definite state, starts no model call and, with `--no-inner-sandbox`, probes nothing.
- [x] 4.3 Recognize a helper that fails at spawn time: a non-zero exit whose stderr is the helper's
  own `bwrap:`-prefixed diagnostics becomes the same named failure (original lines kept, cause,
  remedy and escape appended), so a host that changed after the check or one un-creatable mount
  still reports the remedy instead of a bare exit code. Test with a fake helper printing a
  `bwrap:` line and exiting non-zero, and with a command that writes `bwrap:` itself and fails (the original output
  stays visible).

## 5. The prompt

- [x] 5.1 Render one line stating that shell commands reach the working directory, the trusted
  paths and the tool caches but no host-private files when the inner sandbox is active, and nothing
  when it is disabled. It is its own section, because the trusted-paths section renders nothing
  without a configured tier. Test first (`SystemPromptTest` or the pool test): the line appears
  only when active, names no mechanism and no hidden path, and stays byte-identical across an
  `.aiignore` edit.

## 6. The container side

- [x] 6.1 Compose `--no-inner-sandbox` into the container argv; add its row to the `docker run` pin
  table, extend the `--env` negative-closure row with the mode (no environment variable selects
  it) and cover it in the composition test. The wrapper stays argument-blind: a
  `--no-inner-sandbox` the user passes reaches the supervisor, which forwards it on top of its own
    - the repeated occurrence must compose without failing (`parseAgentArguments` is idempotent for
      it), so add that as a supervisor test case. Verify `SandboxCompositionPinTest` and the
      supervisor tests.
- [x] 6.2 Compose the masks from the same exclusion walk (design decision 18): the supervisor walks
  the project and the tiers with `FileAccessExclusions`, read-axis entries become an empty
  read-only file or directory over the entry, write-axis entries a read-only bind of themselves,
  caches and the scratch directory are skipped and only entries existing at start are masked;
  replace the `.env.local` special case and its single temp file with the two supervisor-owned
  artifacts, removed in the same `finally`. Test first: a `.env*.local` in a cwd subdirectory and in
  a tier is masked, an `.aiignore`-excluded directory is masked once, `.aiignore`, `.ai/run.json`
  and `.ai/ddr-acp-agent.json`
  stay readable but read-only, a missing entry is not masked, and the artifacts are gone after
  exit.
- [x] 6.3 Mount a private config copy instead of the host config directory (design decision 19):
  `config.json`, the selected profile file and the key file (at its relative location, only when it
  lies inside the config directory), `0600`, in the supervisor's temp area; mount it read-write at
  the container config path, delete it on exit. Start the agent with `--consume-api-key`: the agent
  removes the resolved key file right after `Config.load` and fails loudly when it cannot;
  consumption is valid only together with `--no-inner-sandbox` (without it, startup exits 2 naming
  both flags and deletes nothing) and is logged once by path. Test
  first: the copy carries exactly those files, a key outside the config directory is not carried (the existing startup
  error stands), the agent leaves no key file behind, an unlinkable key
  file fails startup naming it, and `--consume-api-key` without `--no-inner-sandbox` exits 2
  without touching the file.
- [x] 6.4 Pin the replaced requirement: `SandboxCompositionPinTest` and `SandboxPlanTest` still
  annotate "Session state and configuration are shared the same way the agent reads them", which the
  delta removes. Repoint them to "Session state is shared read-write" and "The configuration reaches
  the container as a private copy" (after archive, since a pin only resolves against
  `openspec/specs/`); record the intent here now.

## 7. Tests and documentation

- [x] 7.1 Pass `--no-inner-sandbox` in the e2e harness and keep every existing e2e test green.
- [x] 7.2 Add one e2e class that runs with the sandbox enabled and pins the observable contract:
  the API key file is unreachable from a command (also with a tier that contains the config
  directory, and with a custom `openRouter.apiKeyFile` inside a tier), a `.env*.local` in a cwd
  subdirectory reads empty and refuses a write, an `.aiignore` target cannot be read, a write
  outside cwd/tiers fails, and the command's `/proc` does not expose the agent's root. It skips
  when the helper is unusable or when the test already runs inside a namespace, and says which
  reason applies.
- [x] 7.3 Document the layer in `README.md` (default, the flag, the failure behavior, what is not
  visible inside - including the accepted remainder that a command may create a `.env*.local` it
  did not have, the shared session `/tmp` with its no-size-cap cost, and the host prerequisites: the
  helper and, on Ubuntu 24.04, the AppArmor
  profile; `sandbox.mountCaches` is no longer container-only - it gates the command view's cache
  mounts too, so `false` means no cross-command cache reuse in host mode either, while
  `stateDir`, `homeVolume`, `extraArgs`, `capAdd` and `rwRootfs` stay container-only knobs) and
  update `AGENTS.md` (the package move, the behaviour-map entry for the new
  capability, the boundary "the inner sandbox is not a permission mechanism", the private Gradle
  home, the e2e rule, the configured sandbox mode as a durable prompt input in the
  cached-prefix boundary, and the launch paths' "only argument is `--profile`" sentence, which
  gains `--no-inner-sandbox`). Rewrite the README's container section: the key no longer has to sit
  in the mounted host config directory (the supervisor copies what the agent needs), the container
  now masks by the exclusion walk, and `--consume-api-key` is documented as supervisor-internal and
  valid only with `--no-inner-sandbox` (a lone use exits 2 instead of deleting the key). Verify
  every documented path and flag
  against the code.
- [x] 7.4 Run `build` (and `test_fresh` if the run looked up-to-date), then re-read every changed
  spec against the code.

## Follow-up (not this change)

- Cache-derived credentials (`~/.m2/settings.xml`, `~/.cargo/credentials.toml`) are shared
  read-write into both modes - the inner layer keeps the Gradle home private but not these. A
  separate exposure; file on its own.
- The container's state directory stays mounted read-write, so a command can read the session
  records (the inner view masks it). A separate exposure; file on its own.
- Kernel hardening is out of scope: the view does not set `--disable-userns`, so a command may
  create its own user namespaces and reach user-namespace kernel code. A follow-up if the layer is
  ever meant to contain a *hostile* command rather than a mistaken one.

## Workflow follow-up

- Archive the change, then annotate the new tests with `@Pins("inner-sandbox", ...)` for every
  requirement of the new capability - `SpecPinsTest` reads `openspec/specs/` only, so a pin cannot
  land before the archive - and rerun `build`. The docker-sandbox delta also replaces a requirement
  name, so repoint the two classes that still pin "Session state and configuration are shared the
  same way the agent reads them" (task 6.4) in the same pass.
