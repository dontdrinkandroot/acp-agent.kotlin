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
file its own configuration tools manage.

## What Changes

- **A `.aiignore` chain is the project rule source.** A gitignore-shaped `.aiignore` supplies
  exclusion rules, each line a pattern of the shared file-selection grammar (`{a,b}` alternates,
  while `[abc]` and backslash escapes stay a loud syntax error). The chain of a judged path begins
  at its **chain root** - the outermost trusted directory that contains it: the session cwd, a
  configured `permissions.readableDirectories` or `permissions.writableDirectories` entry, or the
  agent's scratch directory, which is merged into the readable tier. The chain root is formed from
  the union of both tiers for every tool, so a directory tier that permits a write can never lift
  the exclusion covering the same path for a read, and one path is judged by one chain whoever asks.
  The permission decision itself is untouched: the chain consumes the tier lists and changes nothing
  about what runs prompt-free.
  Rules are collected from every `.aiignore` from the chain root down to the parent directory of the
  judged path - a rule file governs its own directory's contents, never the directory itself - and
  each rule is tested against the path relative to its own directory plus, for a branch without
  `/`, the basename.
  A rule *names* a path when a positive branch matches and no negative branch does; a rule of only
  negations *re-admits* the path when one of those branches matches it. A line that mixes both
  signs keeps the grammar's meaning, so its negative branches cancel its own positive ones. The
  last rule deciding for the path wins. A line holding a bare `!` stays a loud error, because the
  grammar refuses a blank pattern - a single character must not be able to lift every rule above
  it. Every verdict is taken for the entry kind being judged - a file, or a directory for a
  directory target, a listed entry or an ancestor. Because the chain follows the *judged* path's
  ancestry, a file outside the session cwd is governed by its own chain - a trusted path's project
  `.aiignore` protects that project's files, and a sibling root's rules neither reach it nor replace
  it. A tier above the project moves
  the chain root up with it: with `readableDirectories = ["/srv/data"]` and cwd `/srv/data/proj`, a
  rule in `/srv/data/.aiignore` governs the project's files and may exclude the cwd itself, and
  every file tool then refuses under that rule. A path inside no trusted directory has no chain at
  all - only the code floor governs it, because a tree reached through a one-off permission prompt
  belongs to no project. Rules are read once per turn: a per-turn cache is filled lazily on first
  use and discarded when the turn ends, so every tool call of the turn shares one reading of a
  directory and they cannot disagree, while an edit applies from the next turn to everything
  already resolved - the same cadence as `AGENTS.md`, which a turn also reads once (a directory the
  turn never judged reads its file when it is first needed). A rule file that cannot be read or
  parsed fails the tool call naming the file - plus the line and the pattern for a parse error - and
  that failure is cached for the turn too, instead of silently un-ignoring anything. There is no
  softer path and no degraded fallback - not even for the tree evidence of `delete_directory` and
  `move_directory`, which is collected before the mutation: a broken chain file fails that call too,
  so nothing is ever half-deleted or half-moved, and the error says the failure is cached for the
  turn so a retry cannot help. The prompt reads no rule file, so a broken `.aiignore` blocks exactly
  the calls whose chain contains it and nothing else. The read floor keeps `.aiignore` readable, so
  the model can quote the broken line to the user.
- **A rule file is a line list, not a glob wall.** A `#` at the line start makes a comment, a blank
  line carries no rule, and a leading BOM, leading and trailing whitespace and a trailing `\r` are
  stripped, so a CRLF-authored, indented or copy-pasted file cannot turn a rule into a literal
  through an invisible character. A `..` segment in a rule line is refused as loudly as `[abc]` and
  the backslash escape are, though in the rule reader rather than in the shared grammar: a rule is
  always tested against the path relative to its own directory, which never contains `..`, so the
  rule could only ever match nothing - a silent under-exclusion in exactly the shape this format
  refuses elsewhere. Keeping the check out of the grammar leaves `glob`'s pattern and `grep`'s
  filter untouched, so their behaviour and schema pins survive; the message names the `.aiignore` of
  the directory that should govern that path instead.
  There are no inline comments and no escapes:
  `build/ # generated` is one literal pattern that names only a file called ` # generated` inside
  `build`, and a name starting with `#` needs a spelling that does not lead with it (`/#generated`),
  exactly as a `!`-leading name needs one. A comment line is never parsed, so `[abc]` in a comment is
  not a syntax error.
- **Code defaults are the non-negotiable floor.** The floor is a complete layer above the chain,
  not a part of it: each entry names the axis it covers and is evaluated first, and a matching entry
  is the decision - only where it leaves an axis open does the chain decide. Three kinds of
  protection across four entries: `.env*.local` is denied to read and write, so no project rule can
  lift the secret rule; `.aiignore` is denied to write at any depth *and allowed to read*, because
  it is the rule source - a rule naming it can neither make it writable nor hide it, so a refusal
  naming it and a broken line in it stay quotable; `.ai/run.json` and `.ai/ddr-acp-agent.json` are
  denied to write, while a project rule may narrow them on the remaining read axis and hide them.
  The one thing that outranks the read allowance is the ancestor rule: a `.aiignore` inside an
  excluded tree goes out of reach with it, which costs nothing, because no rule below an excluded
  ancestor is ever read.
  An entry keeps exactly the reach it has today - matched against the cwd-relative path, or the
  basename for a path outside the cwd, so a bare name reaches any depth while `.ai/run.json` still
  guards only the session project's own file - and it is judged as a *file* verdict: a directory
  named `x.env.local/` stays enterable and its children are judged by their own names, because the
  floor protects file names while trees are the chain's business. The floor stays scoped to the
  session project on purpose: root-scoping it would guard `<tier>/.ai/run.json` while leaving
  `<tier>/other/.ai/run.json` writable, an asymmetry that reads like a bug; a tree-wide guard is a
  change of its own, not this one. A project rule reaches only below its own file's directory.
  Among themselves, project rules follow the chain: last match wins, `!` re-admits.
- **Rule files are read outside the permission flow.** The resolution opens each `.aiignore`
  itself, on local disk, never through the client's filesystem proxy, and its own read never
  surfaces in a tool result - a rule file is a policy input, not a tool target. The saved file is
  what governs, so an unsaved editor buffer changes nothing (while a `read_file` on the same
  `.aiignore` may show it through the proxy). A `.aiignore` is opened only when it is a regular
  file; anything else (a directory, a FIFO, a device) fails the tool call naming it, so a FIFO
  cannot hang a turn. A symlink is followed only when its resolved target lies inside one of the
  trusted directories (cwd, both tiers, the scratch directory) - the same set the permission layer
  would approve; a link out of that set fails the tool call naming both the link and its target,
  because the resolution would otherwise open a path the tiers refuse. The linked *content* is
  treated as if the file lay at the link's own location, so its rules anchor at the link's
  directory, never at the target's. In the container the chain only sees what is mounted.
- **The policy files become read-only instead of invisible.** `.aiignore`, `.ai/run.json` and
  `.ai/ddr-acp-agent.json` are refused to `write_file`, `edit_file`, `delete_file` and as a
  move source or destination, but become readable, listable and searchable. `.aiignore` joins the
  code defaults for this (at any depth); it was never excluded before, so it was writable until
  now. **BREAKING**: `.aiignore` becomes unwritable for the model, and the two previously hidden
  files appear in `list_dir`/`glob`/`grep` results. A project rule may hide `.ai/run.json` or
  `.ai/ddr-acp-agent.json`, but never name `.aiignore` to refuse or hide it - the rule source stays
  readable, so a refusal and a broken line can always be quoted back. Only an excluded ancestor
  takes a `.aiignore` out of reach with its whole tree, and that file is never read as a rule
  either. The dedicated run-configuration tools keep working either way, because they touch the
  file directly instead of going through the policy.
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
  just the basename, because a basename test cannot see a directory rule. Each spelling gets its own
  chain root, with the same resolution the permission check uses: a link inside the cwd pointing at
  a tier is judged by the tier's chain as well as by the cwd's, and the tool's I/O follows the link,
  so a path is refused when *either* spelling is excluded. A spelling that resolves nowhere (a
  symlink loop) contributes no resolved chain - only the spelling itself is judged, and the floor
  still applies; its I/O fails anyway, and this is a block, not a gate.
- **The refusal names the deciding rule and its origin.** Exactly one rule decided - a floor entry
  or the chain's last matching rule. Since the prompt names no rule, this is the one place the model
  learns *which* rule applied. A rule the project can change is quoted with the file it comes from,
  so the model can tell the user what to edit; a floor entry is quoted as it is, because it is not
  the user's to change and has no file. The origin is named relative to the session cwd when it
  lies inside it and absolute otherwise.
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
- **The system prompt states the exclusion mechanism, never a rule.** The section explains how
  rules work - a `.aiignore` governs its own directory's contents, the chain runs from the
  outermost trusted directory that contains the path down to its parent directory, the nearest
  matching rule wins, `!pattern` re-admits, a rule never applies to its own directory, a directory
  reached through a permission prompt rather than a trusted tier has no project rules at all, a rule
  edit applies from the next turn - and gives one escape hatch per policy file: `.aiignore` is never
  writable, `.ai/run.json` is managed by the run-configuration tools, `.ai/ddr-acp-agent.json` is
  edited by hand. It names no rule at all - not a project pattern and not a floor entry either, so
  `.env*.local` is no longer announced and only the tool call's refusal names it. The section stays
  purely mechanical on purpose: one stable block that describes the rule set without quoting it, so
  an `.aiignore` edit leaves the cached prefix byte-identical. It names no chain file's *location*
  either - the escape hatches name the files themselves - and a broken rule file surfaces in the
  tool call that hits it, never in the prompt.
  The section therefore keeps rendering unconditionally, and the `system-prompt` requirement loses
  its "list the rules" core - it announces the mechanism and the escape hatches, never a rule.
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
- `system-prompt`: "Excluded files are announced with their escape hatch" loses its "list the
  rules" core and states the chain mechanism plus one escape hatch per policy file - naming no rule
  at all, not even the floor's `.env*.local`; the section therefore renders unconditionally and
  stays byte-identical across rule edits.
- `configuration`: "The project overlay may only extend permissions" - the overlay file becomes
  readable and stays unwritable, so its "read or write" scenario narrows to the write.
- `run-configurations`: "The generic file tools cannot write the configuration file" - the file
  becomes readable and stays unwritable (the requirement text no longer claims the reads are
  refused or the file is hidden); the dedicated tools keep working regardless, because they
  bypass the policy.

## Impact

- **Tools:** `FileAccessExclusions` (rule chain with the chain root derived from the cwd and the
  tier lists, directory coverage, read/write split, per-turn directory cache), `GlobGrammar` (a
  rule verdict taking the entry kind - naming, re-admission, no match - next to `selects`, which
  only answers "is a file selected"), `ToolTarget`/`resolveToolTarget` and `ToolContext` (the
  refused-target seam gains the write axis), `DirectoryWalk` (excluded-directory prune),
  `GlobTool`/`GrepTool`/`ListDirTool` (root validation, counters, parameter text),
  `MoveFileTool`/`MoveDirectoryTool` (write axis on both sides), `SearchCounters` (a new
  excluded-directory bucket), `AgentSessionImpl` (one policy instance per turn, created next to
  `loadAgentsInstructions` and shared by every `ToolContext` of that turn), `SystemPromptBuilder`
    + `SystemPromptDump` (the `excludedFileGlobs` constructor argument goes away with its "static for
      the process lifetime" KDoc, and the dump loses its example rule list, because the section states
      the mechanism instead of a rule list). `FileAccessExclusions.DEFAULT`/`EMPTY`/`of(globs)` are
      replaced by the code floor plus a chain-reading policy built from the cwd and the tier lists, and
      the `ToolContext` default argument goes away so no call path can silently fall back to the floor
      alone.
- **Evidence:** `TreeDiffCollector` keeps reading the policy, so the change evidence below an
  excluded tree shrinks even though the call still moves or deletes it. It follows the read axis,
  because reading the old content is exactly what it does: a write-only protection is not an
  evidence reason, so the policy files reappear in the evidence now that they are readable. It
  collects before the mutation, so an unreadable or broken chain file fails `delete_directory` and
  `move_directory` before anything is removed or renamed - the fail-loudly rule applies to the
  evidence path too, with no degraded fallback. The evidence walk itself keeps traversing those
  trees, because the "M of N" count reports the whole tree.
- **Tests:** new chain/semantics cases in `FileAccessExclusionsTest` (including the line format:
  comment, blank line, leading and trailing whitespace, CRLF and BOM - each proving that the rule
  still names what the author meant - the loud `..` segment, the floor's file-verdict reach (a
  directory named `x.env.local/` stays enterable), a non-regular file and a symlink whose target
  lies outside every tier failing the call, a symlink inside the tiers anchoring its content at the
  link's directory, and the chain root: outermost containing root, a tier inside the cwd, a path
  outside every root), walk and root cases in `ListDirToolTest`/`GlobToolTest`/`GrepToolTest`,
  the read/write split in `E2eExcludedFilesTest` and `E2eRunConfigCrudTest` (including a
  run-config tool still working while a project rule hides the file from the generic tools), the
  mechanism section in `SystemPromptTest` (including its stability: a rule-file edit leaves the
  prompt byte-identical, and its unconditional render - the section no longer vanishes with an empty
  rule list), a delete/move case for the broken chain file, and the schema pins of the parameter
  text the change rewords. The tool `description`s are not part of a schema pin, so their reword is
  pinned by nothing. The existing
  rule-semantics cases of `FileAccessExclusionsTest` move onto fixture `.aiignore` files, because
  `of(globs)` (rules anchored at the cwd) no longer exists, and the dropped `ToolContext` default
  reaches every direct `ToolContext(...)` construction in the tool tests. The refusal text keeps
  its `'<path>' is excluded from tool access` prefix and gains the origin, so the existing e2e
  assertions on that phrase survive. Three existing cases flip and are replaced in the same commit
  with a one-line comment: "A negated exclusion rule is refused at load", the e2e that lists
  `.ai/run.json` as hidden, and the prompt cases that enumerate the default rules and omit the
  section when there are none. The chain root derives from the cwd and the configured tiers, so a
  unit test builds it from its own fixture directories - a `.aiignore` the host carries in `/tmp`
  can never reach a test, because `/tmp` is not one of that test's trusted directories.
- **Harness:** no ancestor guard is needed. The e2e project directory is a fresh temp directory and
  the harness configures no tier above it, so the project is its own chain root and a stray
  `.aiignore` in `/tmp` is inert - a scenario that plants one proves it. Three guarantees become
  e2e pins: a rule file in a configured tier above the project governs it (via `configJson` with a
  `permissions` entry), a tier inside the cwd does not move the chain root, and a rule file above
  the outermost root is never read.
- **Docs:** `AGENTS.md` loses the "no ignore file is a rule" claim and the grammar bullet's "a
  negating rule is refused at load" (the chain's `!` re-admits), and gains the chain rule (chain
  root = outermost trusted directory, no chain outside one) plus its per-turn snapshot; `README.md`
  documents `.aiignore`, the chain root, and that a configured tier above the project extends the
  chain. The repository's own `.aiignore` is deliberately **not** part of this change: the change
  delivers the mechanism, and a project rule set for this checkout (with `build/*` +
  `!build/library-sources-unpacked/`, so the `sources` trees stay reachable) is a follow-up of its
  own.

## Accepted trade-offs

- **The chain is rooted at the outermost trusted directory, not at the session.** Every path is
  judged by the `.aiignore` files of the project it actually belongs to, so a trusted path outside
  the session cwd is protected by its own project's rules instead of falling back to a basename
  check. Cost, accepted: a configured tier above the project moves the chain root up with it, so a
  rule in `/srv/data/.aiignore` governs `/srv/data/proj` and may exclude the cwd itself - every
  file tool then refuses its content and each refusal names the rule. A path outside every trusted
  directory has no chain at all; a tree reached through a one-off permission prompt is governed by
  the code floor alone.
- **The project overlay can widen the chain root.** `.ai/ddr-acp-agent.json` may add a readable
  directory, and an added parent then pulls its `.aiignore` into the chain. That is the overlay
  doing what it is allowed to do - widening trust - and not a hole: the directory was unreadable
  before the entry existed.
- **`bash` and `run` are not gated.** They execute with the permission tiers' authority, so
  `.aiignore` does not stop a command from reading an excluded tree - the policy covers the file
  tools only, as before.
- **No absolute rules.** A rule only reaches below its own directory; a project cannot exclude
  `/usr/local/bin` from its own file, and a `..` segment in a rule line is refused loudly rather
  than staying a silently inert rule. Keeping a tree out of reach stays a matter of the permission
  tiers.
- **No file-only rule spelling.** As in gitignore, a rule that names a path matches a file and a
  directory alike; only the trailing `/` restricts a rule to directories. The lane that is missing
  is the opposite one, and it costs nothing: the code floor does not need it either, because it is
  code and passes the file entry kind itself.
- **No configured user-level ignore file and no off switch** (no `core.excludesFile`
  counterpart): rules come from `.aiignore` files between the chain root and the judged path, or
  from code - never from a configuration key or an environment variable. A file in `$HOME` or `/srv`
  is not a special user file: it is a rule of its own directory and reaches the session only when
  that directory is a configured tier; the chain then starts there and a nearer rule overrides it
  like any other, except that a rule excluding an ancestor directory cannot be lifted from below,
  as in git. A `tools.aiignore`-style switch is deliberately absent: it would make the environment
  decide whether project rules apply, and it could only ever be global, since the project overlay
  may set `permissions.*` only - the one source that is excluded. Who wants no rules deletes the
  files; a broken one is named with file and line (the file alone when it cannot be read), and a
  too-broad one is named in the refusal.
- **The model cannot write or hide `.aiignore`.** Whoever can write the exclusion list can lift an
  exclusion and read the file afterwards; the same reasoning that protects `.ai/run.json`. The floor
  covers every `.aiignore` at any depth, not only the ones governing the target, so a rule file is
  the user's to edit by hand - which is also why the floor needs no chain of its own. Like every
  file gate this is a tool boundary, not a security boundary: `bash` and `run` are not inspected and
  can still write the file, exactly as they can read an excluded tree. The read floor keeps the rule
  source visible, so neither a refusal nor a broken line can be hidden from the model. A project may
  hide the two `.ai/` policy files, but never make any of them writable.
- **A rule edit applies from the next turn to what a turn already resolved.** Within a turn the
  per-directory cache is authoritative once filled, so the tool calls of one turn cannot disagree;
  an edit while the turn runs reaches a directory the turn had not judged yet and otherwise the
  next turn. Unlike a changed `AGENTS.md`, a changed chain does not re-bill the prompt prefix: the
  prompt states the mechanism and names no rule.
- **The prompt names no rule, so the floor is learned from a refusal.** `.env*.local` no longer
  appears in the prompt, and a project rule may hide the two `.ai/` policy files, so the model can
  meet a floor entry without warning. The trade is deliberate: the section states one mechanism
  instead of a list, so it never depends on the rule set and cannot go stale against it. Naming the
  code floor would be cache-neutral, but it would make the section a second, drifting rule
  announcement beside the refusal, which is the single place that names the deciding entry.
- **Hiding the run-config file degrades the model's view, not the tools.** Once a project rule
  hides `.ai/run.json`, the model no longer sees its content or path, while the prompt still
  lists the configurations and all four tools keep working. That is intended: the tools are the
  supported way to touch the file. The prompt's own inputs - `AGENTS.md` and the run
  configurations - are read outside the policy, so no project rule changes what the prompt
  carries.
