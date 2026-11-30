# Proposal

## Why

Every `glob`/`grep` call traverses the whole project: the only name-based skips are `.git` and
symlinks, so `glob` lists and `grep` reads every file below `build/`, `node_modules/`, `target/`,
`.gradle/` and `vendor/`. The only exclusion rules are three hardcoded defaults (`.env*.local`,
`.ai/run.json`, `.ai/ddr-acp-agent.json`), and there is no project-level way to say which trees
are out of bounds. A hardcoded skip list is explicitly not the answer (issue #77, split off from
#2); the project itself must be able to declare it.

The same policy also conflates two different boundaries: it refuses `read_file` on
`.ai/run.json` exactly like `write_file`, although only writing risks bypassing the dedicated
tools' permission prompt. Reading it is harmless, and today the model cannot even look at the
file that section of the prompt is about.

## What Changes

- **A `.aiignore` chain is the project rule source.** A gitignore-shaped `.aiignore` supplies
  exclusion rules on the shared file-selection grammar. Rules are collected from every
  `.aiignore` from the filesystem root down to the directory of the judged path, each anchored at
  its own directory; the last matching rule wins, so `!` re-admits. Rules are read once per
  directory on first use and stay fixed for the session, so the cached prompt prefix cannot be
  invalidated by a mid-session edit. A rule file that cannot be parsed fails the tool call naming
  file and line, and that failure is cached too, instead of silently un-ignoring anything.
- **Code defaults are the non-negotiable floor.** `.env*.local` stays a global read and write
  denial that no project rule can lift, and the three policy files stay protected against
  writing. Among themselves, project rules follow the chain: last match wins, `!` re-admits.
- **Rule files are read regardless of the permission tiers.** Resolving the chain opens an
  `.aiignore` in an ancestor directory that lies outside every tier, because the permission
  tiers govern project content, not the rule resolution. Only that one file is opened, on local
  disk, never through the client's filesystem proxy, and its content never reaches a tool result.
  In the container this is moot: the chain only sees what is mounted.
- **The policy files become read-only instead of invisible.** `.aiignore`, `.ai/run.json` and
  `.ai/ddr-acp-agent.json` remain refused to `write_file`, `edit_file`, `delete_file` and as a
  move source or destination, but become readable, listable and searchable. **BREAKING**: they
  appear in `list_dir`/`glob`/`grep` results where they were omitted before. A project rule may
  narrow this further and hide one of them; the dedicated run-configuration tools keep working
  either way, because they touch the file directly instead of going through the policy.
- **An excluded ancestor excludes the path.** A path is excluded as soon as any of its ancestor
  directories is excluded; a rule below that directory cannot lift it, it must re-admit the
  directory itself, as in git. `build/` plus `!build/lib/` therefore does nothing, while `build/*`
  plus `!build/lib/` works, because `build/*` never matches the directory `build` itself. This is
  the one place where the last-match rule does not decide, so the walk and the direct-target
  refusal cannot disagree. It also means an `.aiignore` inside an excluded directory is never
  read: it could not lift the exclusion above it.
- **The refusal names the strongest matching rule and its origin.** A rule that a project can
  change is quoted with the file it comes from, so the model can tell the user what to edit; a
  code default is quoted as it is, because it is not the user's to change.
- **A named search root is validated.** `list_dir`, `glob` and `grep` refuse an excluded
  directory named as `path` with the same refusal text the direct-target tools use, instead of
  walking it; a `grep` on a single file inside an excluded tree is refused the same way. The
  question is whether that path itself is excluded, never whether its content is partly
  excluded - so a directory that only has excluded children stays listable and searchable, and
  its note reports what the walk pruned. `delete_directory` is not gated that way: it removes
  the whole tree, and only its change evidence omits the excluded content.
- **Walks prune excluded directories.** A pruned directory is not entered, so the rule costs
  nothing on a large tree - this is the performance point of the change.
- **The result note counts excluded directories and excluded files apart.** A pruned directory
  is invisible to the file counters, so without its own count an empty search would read as
  "everything was searched" - the confusion issue #88 removed.
- **The system prompt renders the chain that applies to the session cwd**, naming the origin of
  each rule and stating that other visible trees carry their own rules and that the rules were
  read once, on first use.
- **BREAKING**: `.gitignore`, `.ignore` and `.rgignore` still never act as rules, but
  `.aiignore` now does; `[abc]` and backslash escapes stay a loud syntax error, because a
  project rule that silently excludes too little is worse than a failed call.
- **BREAKING**: a search or list call that used to descend into a project-excluded tree now
  refuses it as a root or omits it from the walk, and a `grep` that used to search a file inside
  such a tree now refuses the file.

## Capabilities

### New Capabilities

None: the behavior belongs to the existing `file-tools`, `system-prompt`, `configuration` and
`run-configurations` capabilities.

### Modified Capabilities

- `file-tools`: four new requirements (the `.aiignore` chain as rule source, directory coverage,
  the readable-but-unwritable policy files, the refused search root); three modified ones (the
  exclusion refusal, the walk closure that stops claiming no ignore file is a rule, and the result
  note gaining an excluded-directory counter).
- `system-prompt`: "Excluded files are announced with their escape hatch" renders the cwd chain
  with rule origins instead of a static list.
- `configuration`: "The project overlay may only extend permissions" - the overlay file becomes
  readable and stays unwritable.
- `run-configurations`: "The generic file tools cannot write the configuration file" - the file
  becomes readable and stays unwritable; the dedicated tools keep working regardless, because
  they bypass the policy.

## Impact

- **Tools:** `FileAccessExclusions` (rule chain, directory coverage, read/write split,
  per-directory caching), `ToolTarget`/`resolveToolTarget` and `ToolContext` (the refused-target
  seam gains the write axis), `DirectoryWalk` (excluded-directory prune),
  `GlobTool`/`GrepTool`/`ListDirTool` (root validation, counters, schema text),
  `MoveFileTool`/`MoveDirectoryTool` (write axis on both sides), `SearchCounters` (a new
  excluded-directory bucket), `SystemPromptBuilder` + `AgentSessionImpl` (the cwd chain instead
  of `FileAccessExclusions.DEFAULT.globs()`).
- **Evidence:** `TreeDiffCollector` keeps reading the policy, so the change evidence below an
  excluded tree shrinks even though the call still moves or deletes it. The evidence walk itself
  keeps traversing those trees, because the "M of N" count reports the whole tree.
- **Repository:** this repository gains its own `.aiignore` as the first consumer, using
  `build/*` + `!build/library-sources-unpacked/` so the documented `sources` workflow stays
  readable.
- **Tests:** new chain/semantics cases in `FileAccessExclusionsTest`, walk and root cases in
  `ListDirToolTest`/`GlobToolTest`/`GrepToolTest`, the read/write split in
  `E2eExcludedFilesTest` and `E2eRunConfigCrudTest` (including a run-config tool still working
  while a project rule hides the file from the generic tools), the prompt section in
  `SystemPromptTest`, and the tool-schema pins of the reworded descriptions.
- **Docs:** `AGENTS.md` loses the "no ignore file is a rule" claim and gains the chain rule;
  `README.md` documents `.aiignore`.

## Accepted trade-offs

- **Not hermetic across project boundaries.** A `.aiignore` above the project (even in `/tmp`)
  affects the session by design: a session tracing the whole chain means the same rules apply
  from any cwd, and visibility of other projects brings their rules along.
- **No absolute rules.** A rule only reaches below its own directory; a project cannot exclude
  `/usr/local/bin` from its own file. Keeping a tree out of reach stays a matter of the
  permission tiers.
- **No global user-level ignore file** (the `core.excludesFile` counterpart): rules come from
  the project or from code, never from the environment.
- **The model cannot write `.aiignore`.** Whoever can write the exclusion list can lift an
  exclusion and read the file afterwards; the same reasoning that protects `.ai/run.json`. A
  project may hide the policy files from the model, but never make them writable.
- **A rule change needs a new session.** Rules are read once so the prompt prefix stays stable.
- **Hiding the run-config file degrades the model's view, not the tools.** Once a project rule
  hides `.ai/run.json`, the model no longer sees its content or path, while the prompt still
  lists the configurations and all four tools keep working. That is intended: the tools are the
  supported way to touch the file.
- **A restored session reads the rules again.** `session/load` runs in a new process, so the
  chain is read at its first use there and may differ from what the original process saw.
