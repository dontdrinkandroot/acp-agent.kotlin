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
  exclusion rules, each line a pattern of the shared file-selection grammar (`{a,b}` alternates,
  while `[abc]` and backslash escapes stay a loud syntax error). Rules are collected from every
  `.aiignore` from the filesystem root down to the parent directory of the judged path - a rule
  file governs its own directory's contents, never the directory itself - and each rule is tested
  against the path relative to its own directory plus, for a branch without `/`, the basename.
  A rule *names* a path when a positive branch matches and no negative branch does; a rule of only
  negations *re-admits* the path when one of those branches matches it. A line that mixes both
  signs keeps the grammar's meaning, so its negative branches cancel its own positive ones. The
  last rule deciding for the path wins, so a lone `!` re-admits. Every verdict is taken for the
  entry kind being judged - a file, or a directory for a directory target, a listed entry or an
  ancestor. Because the chain follows the *judged* path's ancestry, a file outside the session cwd
  is governed by its own chain - a trusted path's project `.aiignore` protects that project's
  files, and the cwd's rules neither reach it nor replace it. Rules are read once per turn: a
  per-turn cache is filled lazily on first use and discarded when the turn ends, so the prompt
  chain and every tool call of the turn share one reading of a directory and cannot disagree,
  while an edit applies from the next turn to everything already resolved - the same cadence as
  `AGENTS.md`, which a turn also reads once (a directory the turn never judged reads its file when
  it is first needed). A rule file that cannot be read or parsed fails the tool call naming the
  file - plus the line and the pattern for a parse error - and that failure is cached for the turn
  too, instead of silently un-ignoring anything. The prompt is the one place that does not fail: a
  broken `.aiignore` on the cwd chain renders a warning line naming the file (and the offending
  line), because a typo in a file the model may not write must not block a turn that touches no
  file. The tool calls stay loud - the prompt is a view, not the gate - and the read floor keeps
  `.aiignore` readable, so the model can quote the broken line to the user.
- **A rule file is a line list, not a glob wall.** A `#` at the line start makes a comment, a blank
  line carries no rule, and a leading BOM, a trailing `\r` and trailing whitespace are stripped, so
  a CRLF-authored or copy-pasted file cannot turn a rule into a literal through an invisible
  character. There are no inline comments and no escapes: `build/ # generated` is one literal
  pattern that names only a file called ` # generated` inside `build`, and a name starting with
  `#` needs a spelling that does not lead with it (`/#generated`), exactly as a `!`-leading name
  needs one. A comment line is never parsed, so `[abc]` in a comment is not a syntax error.
- **Code defaults are the non-negotiable floor.** `.env*.local` stays a global read and write
  denial that no project rule can lift. `.aiignore` is write-denied at any depth and no project
  rule may exclude it from reading or hide it: it is the rule source, so a refusal naming it and a
  broken line in it must stay quotable. `.ai/run.json` and `.ai/ddr-acp-agent.json` are write-denied
  but a project rule may narrow them further and hide them. A floor entry names the axis it covers
  and is evaluated first, and it keeps the global reach it has today - matched against the
  cwd-relative path, or the basename for a path outside the cwd, so a bare name reaches any depth
  while `.ai/run.json` still guards only the session project's own file - so the defaults are not
  part of the chain: a floor entry matching on that axis is the decision, and only otherwise does
  the chain's last matching project rule decide. A project rule reaches only below its own file's
  directory. Among themselves, project rules follow the chain: last match wins, `!` re-admits.
- **Rule files are read regardless of the permission tiers.** The
  resolution opens an `.aiignore` in an ancestor directory that lies outside every tier, because
  the permission tiers govern tool targets, not the rule resolution. Only that one file is
  opened, on local disk, never through the client's filesystem proxy, and the resolution's own
  read never surfaces in a tool result; the saved file is what governs, so an unsaved editor
  buffer changes nothing (while a `read_file` on the same `.aiignore` may show it through the
  proxy). In the container this is moot: the chain only sees what is mounted.
- **The policy files become read-only instead of invisible.** `.aiignore`, `.ai/run.json` and
  `.ai/ddr-acp-agent.json` are refused to `write_file`, `edit_file`, `delete_file` and as a
  move source or destination, but become readable, listable and searchable. `.aiignore` joins the
  code defaults for this (at any depth, so every rule file of a chain is protected); it was never
  excluded before, so it was writable until now. **BREAKING**: `.aiignore` becomes unwritable for
  the model, and the two previously hidden files appear in `list_dir`/`glob`/`grep` results. A
  project rule may hide `.ai/run.json` or `.ai/ddr-acp-agent.json`, but never exclude or hide
  `.aiignore` itself - the rule source stays readable, so a refusal and a broken line can always be
  quoted back. The dedicated run-configuration tools keep working either way, because they touch
  the file directly instead of going through the policy.
- **An excluded ancestor excludes the path.** A path is excluded as soon as any of its ancestor
  directories is excluded; a rule below that directory cannot lift it, only one that re-admits the
  excluded ancestor directory itself can, as in git. `build/` plus `!build/lib/` therefore does
  nothing, while `build/*` plus `!build/lib/` works, because `build/*` never matches the directory
  `build` itself. This overrides the last-match rule - as does a code default - so the walk and the
  direct-target refusal cannot disagree. Ancestors are tested as directory paths - existing or
  not, so a destination tree about to be created is judged too - and a directory target is judged
  as a directory entry, which is what lets the content spelling `build/` name the directory
  `build`. It also means an `.aiignore` inside an excluded directory is never read: it could not
  lift the exclusion above it.
- **A direct target is judged at its real location too.** The existing symlink guard - an alias
  link to an excluded file is refused - now runs the whole chain against the resolved path, not
  just the basename, because a basename test cannot see a directory rule.
- **The refusal names the deciding rule and its origin.** Exactly one rule decided - a code
  default or the chain's last matching rule. A rule the project can change is quoted with the file
  it comes from, so the model can tell the user what to edit; a code default is quoted as it is,
  because it is not the user's to change. The file is named relative to the session cwd when it
  lies inside it and absolute otherwise - the same shape the target path is named in.
- **A named search root is validated.** `list_dir`, `glob` and `grep` refuse an excluded
  directory named as `path` with the same refusal text the direct-target tools use, instead of
  walking it; a `grep` on a single file inside an excluded tree is refused the same way. The
  question is whether that path itself is excluded, never whether its content is partly excluded -
  so a directory that only has excluded children stays listable and searchable: the `glob`/`grep`
  walk note reports the pruned children under the note's usual rules, and `list_dir` - which has
  no walk and no note - simply shows its visible entries. The root is validated after defaulting
  to the cwd, and the exclusion check belongs to that validation: a missing path is reported
  before the exclusion, and for a directory root an excluded root outranks a syntax error in
  `grep`'s regex or the pattern. A single-file `grep` keeps its current order - argument
  decoding, existence, regex, then the exclusion gate - because its filter is never parsed.
  `delete_directory` is not gated that way: it removes the whole tree, and only its change
  evidence omits the excluded content.
- **Walks prune excluded directories.** A pruned directory is not entered, so the rule costs
  nothing on a large tree - this is the performance point of the change.
- **The result note counts excluded directories and excluded files apart.** A pruned directory
  is invisible to the file counters, so without its own count an empty search would read as
  "everything was searched" - the confusion issue #88 removed. The new `N directories excluded`
  counter follows the pattern's directory counter in the empty-result note and leads the withheld
  counters of a `grep` result with matches, because the tool hid content that could have matched.
  The existing file bucket gains its noun (`N files excluded`) so a note carrying both cannot read
  as one counter stated twice.
- **The system prompt renders the chain that applies to the session cwd**, naming the origin of
  each rule, keeping the code defaults apart from it and separating the read refusals (chain,
  `.env*.local`) from the write-only policy-file protections; it states that other visible trees
  carry their own rules and that a rule change applies from the next turn. A broken rule file on
  the cwd chain is announced in place of its rules (a warning line naming the file, and the line
  for a parse error) instead of failing the turn.
- **BREAKING**: `.aiignore` now acts as a rule source, while `.gitignore`, `.ignore` and
  `.rgignore` still do not; `[abc]` and backslash escapes stay a loud syntax error, because a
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
  the readable-but-unwritable policy files, the refused search root); five modified ones (the
  exclusion refusal gaining the write axis and `!`, the walk closure that stops claiming no ignore
  file is a rule, the result note gaining an excluded-directory counter, the anchor sentence of
  "Glob patterns anchor by path separator" - an exclusion rule is anchored at its own file's
  directory, not at the session cwd - and the ordered validation of "Unsupported glob syntax fails
  loudly", which gains the excluded root before the regex and the pattern).
- `system-prompt`: "Excluded files are announced with their escape hatch" renders the cwd chain
  with rule origins instead of a static list, states the read/write split of the policy files and
  that a rule change applies from the next turn.
- `configuration`: "The project overlay may only extend permissions" - the overlay file becomes
  readable and stays unwritable, so its "read or write" scenario narrows to the write.
- `run-configurations`: "The generic file tools cannot write the configuration file" - the file
  becomes readable and stays unwritable (the requirement text no longer claims the reads are
  refused or the file is hidden); the dedicated tools keep working regardless, because they
  bypass the policy.

## Impact

- **Tools:** `FileAccessExclusions` (rule chain with an injected chain start, directory coverage,
  read/write split, per-turn directory cache), `GlobGrammar` (a rule verdict taking the entry kind -
  naming, re-admission, no match - next to `selects`, which only answers "is a file selected"),
  `ToolTarget`/`resolveToolTarget` and `ToolContext` (the refused-target seam gains the write
  axis), `DirectoryWalk` (excluded-directory prune), `GlobTool`/`GrepTool`/`ListDirTool` (root
  validation, counters, parameter text), `MoveFileTool`/`MoveDirectoryTool` (write axis on both
  sides), `SearchCounters` (a new excluded-directory bucket), `SystemPromptBuilder` +
  `SystemPromptDump` (the example policy of the `system_prompt` dump) + `AgentSessionImpl` (one
  policy instance per turn, created next to `loadAgentsInstructions` and shared by the prompt and
  every `ToolContext` of that turn). The prompt cannot keep taking a rule list: the builder and the
  `PromptRunner` are session-scoped, so the turn's policy must reach the builder per turn the way
  `runConfigsProvider` already re-reads the run configurations, and the `excludedFileGlobs`
  constructor argument with its "static for the process lifetime" KDoc goes away.
  `FileAccessExclusions.DEFAULT`/`EMPTY`/`of(globs)` are replaced by the code floor plus a
  chain-reading policy built from the injected chain start, and the `ToolContext` default argument
  goes away so no call path can silently fall back to the floor alone.
- **Evidence:** `TreeDiffCollector` keeps reading the policy, so the change evidence below an
  excluded tree shrinks even though the call still moves or deletes it. It follows the read axis,
  because reading the old content is exactly what it does: a write-only protection is not an
  evidence reason, so the policy files reappear in the evidence now that they are readable. The
  evidence walk itself keeps traversing those trees, because the "M of N" count reports the whole
  tree.
- **Tests:** new chain/semantics cases in `FileAccessExclusionsTest` (including the line format:
  comment, blank line, trailing whitespace, CRLF and BOM - each proving that the rule still names
  what the author meant), walk and root cases in
  `ListDirToolTest`/`GlobToolTest`/`GrepToolTest`, the read/write split in
  `E2eExcludedFilesTest` and `E2eRunConfigCrudTest` (including a run-config tool still working
  while a project rule hides the file from the generic tools), the prompt section in
  `SystemPromptTest` (including the warning line of a broken cwd-chain rule file, which must not
  fail the prompt), and the schema pins of the parameter text the change rewords. The tool
  `description`s are not part of a schema pin, so their reword is pinned by nothing. The existing
  rule-semantics cases of `FileAccessExclusionsTest` move onto fixture `.aiignore` files, because
  `of(globs)` (rules anchored at the cwd) no longer exists, and the dropped `ToolContext` default
  reaches every direct `ToolContext(...)` construction in the tool tests. The refusal text keeps
  its `'<path>' is excluded from tool access` prefix and gains the origin, so the existing e2e
  assertions on that phrase survive. Two existing pins flip and are replaced in the same commit
  with a one-line comment: "A negated exclusion rule is refused at load" and the e2e that lists
  `.ai/run.json` as hidden. A root-anchored chain reads whatever `.aiignore` files the host
  carries above the checkout, so the chain start is an injected value: production passes `/`, the
  unit tests pass their fixture directory, so no host file can make a unit test depend on where it
  runs. The e2e harness runs the real root and cannot control the chain above its project
  directory, so it fails loudly instead of faking it (see Harness).
- **Harness:** the e2e suite runs the production chain start, so a rule file anywhere above its
  project directory governs every scenario. `withE2eAgent` therefore checks the ancestors from the
  project directory's parent up to `/` before each scenario - once per JVM, cached, reading each
  file through the production line reader so the guard agrees with the chain by construction - and
  fails loudly when one holds a rule, naming every file and the rules it carries plus the remedy (the agent has no off
  switch by design: empty or rename the file). A file that supplies no rule -
  empty, blank lines, comments only - passes, because it governs nothing. The same condition
  catches the wholesale case, a rule excluding the tmpdir itself, which no scenario could survive
  anyway. Consequence, accepted: "a rule file above the project applies" is pinned by the unit
  test over the injected chain start, never by an e2e scenario, because writing that file is
  exactly what the guard forbids. A small fixture test pins the guard's own decision (no file, an
  empty file, a comment-only file and a file with one rule) without depending on `/tmp`.
- **Docs:** `AGENTS.md` loses the "no ignore file is a rule" claim and the grammar bullet's "a
  negating rule is refused at load" (the chain's `!` re-admits), gains the chain rule and its
  per-turn snapshot, and the e2e operational condition (the ancestor guard and where it lives);
  `README.md` documents `.aiignore` and that a rule file above the project applies too.

## Accepted trade-offs

- **The chain is anchored at the judged path, not at the session.** Every path is judged by the
  `.aiignore` files that actually govern it, so a trusted path outside the project is protected by
  its own project's rules instead of falling back to a basename check. Cost, accepted: the chain
  spans the filesystem root, so a rule above the project (even in `/tmp`) applies, and a rule can
  exclude the session cwd itself - every file tool then refuses its content, and the prompt names
  the rule that did it.
- **`bash` and `run` are not gated.** They execute with the permission tiers' authority, so
  `.aiignore` does not stop a command from reading an excluded tree - the policy covers the file
  tools only, as before.
- **No absolute rules.** A rule only reaches below its own directory; a project cannot exclude
  `/usr/local/bin` from its own file. Keeping a tree out of reach stays a matter of the
  permission tiers.
- **No configured user-level ignore file and no off switch** (no `core.excludesFile`
  counterpart): rules come from `.aiignore` files along the judged path's ancestry or from code,
  never from a configuration key or an environment variable. A file in `$HOME` or `/srv` is not a
  special user file - it is a rule of its own directory, and a nearer rule overrides it like any
  other (the root chain's accepted cost), except that a rule excluding an ancestor directory cannot
  be lifted from below, as in git. A `tools.aiignore`-style switch is
  deliberately absent: it would make the environment decide whether project rules apply, and it
  could only ever be global, since the project overlay may set `permissions.*` only - the one
  source that is excluded. Who wants no rules deletes the files; a broken one is named with file
  and line (the file alone when it cannot be read), and a too-broad one is named in the refusal.
- **The model cannot write or hide `.aiignore`.** Whoever can write the exclusion list can lift an
  exclusion and read the file afterwards; the same reasoning that protects `.ai/run.json`. The floor
  covers every `.aiignore` at any depth, not only the ones governing the target, so a rule file is
  the user's to edit by hand - which is also why the floor needs no chain of its own. Like every
  file gate this is a tool boundary, not a security boundary: `bash` and `run` are not inspected and
  can still write the file, exactly as they can read an excluded tree. The read floor keeps the rule
  source visible, so neither a refusal nor a broken line can be hidden from the model. A project may
  hide the two `.ai/` policy files, but never make any of them writable.
- **A rule edit applies from the next turn to what a turn already resolved.** Within a turn the
  per-directory cache is authoritative once filled, so prompt and tool calls of the same turn
  cannot disagree; an edit while the turn runs reaches a directory the turn had not judged yet and
  otherwise the next turn. A changed chain re-bills the prompt prefix like a changed `AGENTS.md`.
- **Hiding the run-config file degrades the model's view, not the tools.** Once a project rule
  hides `.ai/run.json`, the model no longer sees its content or path, while the prompt still
  lists the configurations and all four tools keep working. That is intended: the tools are the
  supported way to touch the file. The prompt's own inputs - `AGENTS.md`, the run configurations
  and the rule files - are read outside the policy, so no project rule changes what the prompt
  carries.
