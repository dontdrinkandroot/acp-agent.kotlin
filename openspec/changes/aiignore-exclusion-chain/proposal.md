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
  agent's scratch directory, which is merged into the readable tier. Containment is decided over
  resolved paths, exactly as the permission check resolves them, so a tier reached through a link
  still roots the chain. The chain root is formed from the union of both tiers for every tool, so a
  directory tier that permits a write can never lift the exclusion covering the same path for a
  read, and one path is judged by one chain whoever asks.
  The permission decision itself is untouched: the chain consumes the tier lists and changes nothing
  about what runs prompt-free.
  Rules are collected from every `.aiignore` from the chain root down to the parent directory of the
  judged path - a rule file governs its own directory's contents, never the directory itself - and
  each rule is tested against the judged path relative to the rule file's own directory plus, for a
  branch without `/`, the basename.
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
  the calls that must read it - every call judging a path under its directory - and nothing else;
  the read floor decides that call before the chain is consulted, so `read_file` on the broken file
  still returns its content and the model can quote the line to the user.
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
  guards only the session project's own file. Beyond that reach, a floor entry is judged like any
  project rule: same candidates, same entry kind, same ancestor rule, so a directory a floor entry
  names takes its content out of reach instead of being a second, weaker kind of verdict.
  The floor stays scoped to the session project on purpose: root-scoping it would guard
  `<tier>/.ai/run.json` while leaving `<tier>/other/.ai/run.json` writable, an asymmetry that reads
  like a bug; a tree-wide guard is a change of its own, not this one. A project rule reaches only
  below its own file's directory.
  Among themselves, project rules follow the chain: last match wins, `!` re-admits.
- **Rule files are read outside the permission flow.** The resolution opens each `.aiignore`
  itself, on local disk, never through the client's filesystem proxy, and the policy's own read of
  it never surfaces in a tool result - a rule file is a policy input, not a tool target. (The
  content of a diff is a different thing: it follows the evidence rule in Impact, never this one.)
  The saved file is what governs, so an unsaved editor buffer changes nothing (while a `read_file`
  on the same `.aiignore` may show it through the proxy). A `.aiignore` is opened only when it is a
  regular file; anything else (a directory, a FIFO, a device) fails the tool call naming it, so a
  FIFO cannot hang a turn. A symlink is followed only when its resolved target lies inside one of the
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
  directories is excluded on the judged axis - by a project rule or by a code default. A chain
  exclusion of such a directory cannot be lifted from below; only a rule re-admitting that directory
  itself can lift it,
  as in git. `build/` plus `!build/lib/` therefore does nothing, while `build/*` plus
  `!build/lib/` works, because `build/*` never matches the directory `build` itself. This overrides
  the last-match rule - as does a code default - so the walk and the direct-target refusal cannot
  disagree. Ancestors are tested as directory paths - existing or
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
  still applies; its I/O fails anyway, and this is a block, not a gate. A named walk root follows
  the same rule for its whole content (see below).
- **The refusal names the deciding rule and its origin.** Exactly one rule decided - a floor entry
  or the chain's last matching rule. Since the prompt names no rule, this is the one place the model
  learns *which* rule applied. A rule the project can change is quoted with the file it comes from,
  so the model can tell the user what to edit; a floor entry is quoted as it is, because it is not
  the user's to change and has no file. The origin is named relative to the session cwd when it
  lies inside it and absolute otherwise. A tree mutation's refusal additionally names the offending
  entry and the path that was asked for, and a broken rule file's failure names the file plus line
  and pattern, or the file alone when it cannot be read.
- **A named search root is validated.** `list_dir`, `glob` and `grep` refuse an excluded
  directory named as `path` with the same refusal text the direct-target tools use, instead of
  walking it; a `grep` on a single file inside an excluded tree is refused the same way. `grep`'s
  root is the one path whose entry kind is unknown before the usability probe, so it is judged as
  a directory and as a file - the directory verdict first, so a path both kinds match names one
  rule - and either kind's exclusion refuses the call: refusing the narrower reading is the cheap
  direction, and probing the kind first would reintroduce exactly the order this change removes. A
  named root whose real location differs from its spelling - the root or one of its parents is a
  symlink, and the permission layer approved the target - is judged in both spellings, for its
  whole content: every entry gets a second verdict on the path it occupies at the resolved
  location, so a directory rule above the link's target reaches the content, and the walk, the
  prune and the direct-target refusal agree. The reported paths stay the ones the caller named, and
  only the root can differ, because a symlink discovered inside the walk is never followed. A root
  that resolves nowhere contributes no resolved chain, like a direct target. The question is
  whether that path itself is excluded, never whether its content is partly excluded - so a
  directory that only has excluded children stays listable and searchable: the `glob`/`grep` walk
  note reports the pruned children under the note's usual rules, and `list_dir` - which has no walk
  to count them - states its withheld entries in a note of its own, and stays note-free when
  nothing was withheld. One validation order holds for every path tool: argument decoding and value
  validation first (a malformed call is fixed first), then the exclusion, then existence, kind and
  readability, then syntax (the `grep` regex, the glob pattern), then I/O. Three relative orders
  change with it, and they are named rather than implied: `read_file`'s `limit` and `line`
  validation moves ahead of the exclusion, which today precedes it; `grep`'s single-file symlink
  refusal moves behind the exclusion and ahead of its regex parse, because the kind check now
  follows the policy and precedes the syntax; every other relative order stays as today. A missing
  path therefore no longer outranks an exclusion, while an unusable root still outranks a syntax
  error, and an excluded single-file `grep` root is refused before its regex is parsed. Because the
  exclusion precedes every probe of the target path itself, a refusal says nothing about whether
  that path exists - only the `.aiignore` files of its ancestry are read, and those are the
  policy's own input.
- **A tree mutation is gated on its content.** `delete_directory` and `move_directory` refuse the
  whole call when the tree holds an entry the *write* axis excludes - naming the first one in
  sorted path order, so the refusal does not depend on the filesystem's order - and
  mutate nothing, so the write axis has no hole where the damage is largest: `delete_file` on an
  excluded file, `delete_directory` on an excluded directory and `delete_directory` on its parent
  are refused alike, and a policy file cannot be removed with the tree around it. The gate asks
  the write axis, not the read axis the evidence uses, because a write-only protection (the policy
  files) must block the mutation although the content is readable. Both run in one pass: the
  collector records the first write-excluded entry in sorted path order instead of silently
  omitting it, and the check runs before anything is removed or renamed. The consequence is
  deliberate - the parent of an excluded subtree can only be emptied file by file, and the
  excluded subtree stays until the user lifts the rule or uses `bash`.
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
  outermost trusted directory that contains the path down to its parent directory, the rules are
  read in that order so the nearest deciding rule wins and within one file the last matching line
  does, `!pattern` re-admits, no rule below an excluded directory can lift it, a
  rule never applies to its own directory, a directory reached through a permission prompt rather
  than a trusted tier has no project rules at all, a rule edit applies from the next turn - and
  gives one escape hatch per policy file: `.aiignore` is never writable and is edited by the user,
  `.ai/run.json` is managed by the run-configuration tools, `.ai/ddr-acp-agent.json` is edited by
  hand. It names no rule at all - not a project pattern and not a floor entry either, so
  `.env*.local` is no longer announced and only the tool call's refusal names it. The section stays
  purely mechanical on purpose: one stable block that describes the rule set without quoting it, so
  an `.aiignore` edit leaves the cached prefix byte-identical. It names no chain file's *location*
  either - no chain root and no list of the files in force, though the escape hatches name the
  files themselves - and a broken rule file surfaces in the tool call that hits it, never in the
  prompt.
  The section therefore keeps rendering unconditionally, and the `system-prompt` requirement loses
  its "list the rules" core - it announces the mechanism and the escape hatches, never a rule.
- **BREAKING**: `.aiignore` now acts as a rule source, while `.gitignore`, `.ignore` and
  `.rgignore` still do not; `[abc]` and backslash escapes stay a loud syntax error, because a
  project rule that silently excludes too little is worse than a failed call.
- **BREAKING**: a search or list call that used to descend into a project-excluded tree now
  refuses it as a root or omits it from the walk - also when the root reaches the tree through a
  symlink - and a `grep` that used to search a file inside such a tree now refuses the file.

## Capabilities

### New Capabilities

None: the behavior belongs to the existing `file-tools`, `system-prompt`, `configuration` and
`run-configurations` capabilities.

### Modified Capabilities

- `file-tools`: six new requirements (the `.aiignore` chain as rule source, its line format,
  negation and last-match semantics, the ancestor rule, the readable-but-unwritable policy files,
  the refused search root); six modified ones ("Excluded files are unreachable through the file
  tools" gains the write axis and the tree gate, "Listing and searching bound their results and
  hide excluded files" gains the `list_dir` withheld note, the walk closure stops claiming no
  ignore file is a rule, the result note gains an excluded-directory counter, the anchor sentence
  of "Glob patterns anchor by path separator" - an exclusion rule is anchored at its own file's
  directory, not at the session cwd - and the ordered validation of "Unsupported glob syntax fails
  loudly", which gains the excluded root before the regex and the pattern).
- `system-prompt`: "Excluded files are announced with their escape hatch" loses its "list the
  rules" core and states the chain mechanism plus one escape hatch per policy file - naming no rule
  at all, not even the floor's `.env*.local`; the section therefore renders unconditionally and
  stays byte-identical across rule edits.
- `configuration`: "The project overlay may only extend permissions" - the overlay file becomes
  readable and stays unwritable, so its "read or write" scenario narrows to the write; a new
  scenario states the chain consequence from the overlay's side (a tier added above the cwd pulls
  its `.aiignore` into the cwd's chain), which is the `file-tools` "A tier above the project moves
  the chain root up" seen from the grant that causes it.
- `run-configurations`: "The generic file tools cannot write the configuration file" - the file
  becomes readable and stays unwritable (the requirement text no longer claims the reads are
  refused or the file is hidden); the dedicated tools keep working regardless, because they
  bypass the policy.

## Impact

- **Tools:** `FileAccessExclusions` (rule chain with the chain root derived from the cwd and the
  tier lists, directory coverage, read/write split, per-turn directory cache), `GlobGrammar` (a
  rule verdict taking the entry kind - naming, re-admission, no match - next to `selects`, which
  only answers "is a file selected"), `ToolTarget`/`resolveToolTarget` and `ToolContext` (the
  refused-target seam gains the write axis), `DirectoryWalk` (excluded-directory prune, the
  resolved-root prefix each walk entry is additionally judged at - one resolution per call, an
  identity for an unlinked root - and a tree listing that keeps the directory entries the evidence
  filters away), `GlobTool`/`GrepTool`/`ListDirTool` (root validation, counters,
  the `list_dir` withheld note, parameter text, the shared validation order),
  `MoveFileTool`/`MoveDirectoryTool`/
  `DeleteDirectoryTool` (write axis on every named path - a check it lacks entirely today, alone
  among the mutating path tools - and the tree gate on the content),
  `SearchCounters` (a new
  excluded-directory bucket), `AgentSessionImpl` (one policy instance per turn, created next to
  `loadAgentsInstructions` and shared by every `ToolContext` of that turn), `SystemPromptBuilder`
    + `SystemPromptDump` (the `excludedFileGlobs` constructor argument goes away with its "static for
      the process lifetime" KDoc, and the dump loses its example rule list, because the section states
      the mechanism instead of a rule list). `FileAccessExclusions.DEFAULT`/`EMPTY`/`of(globs)` are
      replaced by the code floor plus a chain-reading policy built from the cwd and the tier lists, and
      the `ToolContext` default argument goes away so no call path can silently fall back to the floor
      alone.
- **Evidence:** `TreeDiffCollector` keeps reading the policy and now records the first
  write-excluded entry instead of silently omitting it - that entry is the tree gate's refusal, and
  the collector runs before the mutation, so an excluded entry or a broken chain file fails
  `delete_directory` and `move_directory` before anything is removed or renamed. Its omission
  branch stays as a defence-in-depth check with a KDoc line, because the gate makes it unreachable
  for the two current callers. The evidence *content* follows the read axis, because reading the
  old content is exactly what it does: a write-only protection is not an evidence reason, so a
  readable policy file keeps its diff - in a tree the gate refuses anyway, since removing it is a
  write. The gate scans the entries of one shared walk - a directory entry included, so an excluded
  `cache/` blocks its parent's deletion even when it is empty - and, like the evidence, skips
  `.git`; a rule matching a path *inside* `.git` neither blocks a tree mutation nor exposes content.
  The evidence filters that list down to regular files, because the "M of N" count reports the
  tree's files.
- **Tests:** new chain/semantics cases in `FileAccessExclusionsTest` (including the line format:
  comment, blank line, leading and trailing whitespace, CRLF and BOM - each proving that the rule
  still names what the author meant - the loud `..` segment, the floor's reach (a floor-named
  directory excludes its content like a project rule does), a non-regular file and a symlink whose
  target lies outside every tier failing the call, a symlink inside the tiers anchoring its content
  at the link's directory, and the chain root: outermost containing root, a tier inside the cwd, a
  path outside every root), walk and root cases in `ListDirToolTest`/`GlobToolTest`/`GrepToolTest`
  (including a symlinked root resolving into a tier whose rule above the target excludes a child,
  while the reported paths keep the named spelling), the read/write split in `E2eExcludedFilesTest`
  and `E2eRunConfigCrudTest` (including a
  run-config tool still working while a project rule hides the file from the generic tools), the
  mechanism section in `SystemPromptTest` (including its stability: a rule-file edit leaves the
  prompt byte-identical, and its unconditional render - the section no longer vanishes with an empty
  rule list), a delete/move case for the broken chain file, and the schema pins of the parameter
  text the change rewords. The tool `description`s are not part of a schema pin, so their reword is
  pinned by nothing. The existing rule-semantics cases of `FileAccessExclusionsTest` move onto
  fixture `.aiignore` files, because `of(globs)` (rules anchored at the cwd) no longer exists, and
  the dropped `ToolContext` default reaches every direct `ToolContext(...)` construction in the tool
  tests. The chain root derives from the cwd and the configured tiers, so a unit test builds it from
  its own fixture directories - a `.aiignore` the host carries in `/tmp` can never reach a test,
  because `/tmp` is not one of that test's trusted directories. That removes the test-side injection
  seam too: `testContext(fileExclusions = ...)` (`ToolTestSupport`) and the two cases that feed it a
  custom rule set (`ReadFileToolTest`, `ListDirToolTest`) are rewritten to plant a `.aiignore` in the
  fixture directory, so no test constructs a policy the production code cannot build.
  The refusal text keeps its `'<path>' is excluded from tool access` prefix and gains the origin for
  a project rule, so the existing e2e assertions on that phrase survive and the one exact-match
  assertion (`GrepToolTest`, the `.env*.local` refusal) survives unchanged - a floor entry has no
  origin to name. Existing cases flip and are replaced in the same commit with a one-line comment:
  "A negated exclusion rule is refused at load", the e2e that lists `.ai/run.json` as hidden, the
  e2e that refuses to *read* the overlay (`E2eProjectConfigTest`, which becomes a write refusal
  plus a readability case), the unit cases that refuse to *read* a policy file (`ReadFileToolTest`
  and the `.ai/run.json` arm of `ToolTargetTest`, whose seam now takes the axis) and the two that
  hide it from `grep` and `list_dir` (`GrepToolTest`, `ListDirToolTest`), the prompt cases that
  enumerate the default rules and omit the section when there are none, `SystemPromptDumpTest`'s
  example-rule assertion, the "delete proceeds but the file is not reported" tree-evidence case (the delete is now
  refused),
  `ListDirToolTest`'s negative "no walk note" pin, and the note assertions that pin the bare
  `1 excluded` bucket and the counter order (`GrepToolTest`; now `1 file excluded`, next to the new
  directory bucket). No existing case combines an exclusion with a missing path or a syntax error,
  so the turned validation order is pinned by new cases only.
  New pins cover the `list_dir` withheld
  note, the tree gate (an excluded child blocks the delete and the move, the named entry appears in
  the refusal), a directory both an exclusion and the pattern prune (counted once), and a tree that
  stays mutable when nothing below it is excluded. Two comments that state the old behaviour are
  rewritten with the code they describe: `formatCappedListing`'s "list_dir uses it without any walk
  note" and `GlobTool`'s "a listing shares its renderer with list_dir, which stays note-free".
  `SystemPromptTest`'s `substringBefore("## Excluded files")` marker keeps working because the
  section keeps its heading - only its content is replaced.
- **Harness:** no ancestor guard is needed. The e2e project directory is a fresh temp directory and
  the harness configures no tier above it, so the project is its own chain root and a stray
  `.aiignore` in its parent is inert - a scenario that plants one in a dedicated parent directory
  proves it (planting it in `/tmp` itself would be a global side effect). Three guarantees become
  e2e pins: a rule file in a configured tier above the project governs it (via `configJson` with a
  `permissions` entry), a tier inside the cwd does not move the chain root, and a rule file above
  the outermost root is never read.
- **Docs:** `AGENTS.md` loses the "no ignore file is a rule" claim and the grammar bullet's "the
  exclusion rules, which must be positive (a negating rule is refused at load)" (a `.aiignore`
  re-admits through `!`, so only the rules are positive, not the syntax), and gains the chain rule (chain root =
  outermost trusted directory, no chain outside one) plus its per-turn snapshot;
  `README.md` documents `.aiignore`, the chain root, and that a configured tier above the project
  extends the chain, warns that a pre-existing `.aiignore` becomes active, and corrects the
  project-overlay section, whose "read_file ... refuse it, list_dir/glob/grep hide it" wording
  becomes false once reads are allowed. The repository's own
  `.aiignore` is deliberately **not** part of this change: the change delivers the mechanism, and a
  project rule set for this checkout (with `build/*` + `!build/library-sources-unpacked/`, so the
  `sources` trees stay reachable) is a follow-up of its own.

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
- **The tree gate blocks recursive cleanup.** A directory holding an excluded entry - an excluded
  subtree (empty or not), a secret file or a policy file - cannot be deleted or moved as a whole;
  the refusal names the offending entry, the visible siblings are
  removed file by file, and the subtree stays until the user lifts the rule or uses `bash`. A tree
  holding a policy file is blocked the same way, because those files are never writable - also not
  as part of a tree. That cost is the point: a tool that would destroy content it may not read, or
  write over what it may never write, is worse than one that refuses. Judging directory entries is
  what keeps `delete_directory .` from removing an excluded empty directory that
  `delete_directory cache` refuses.
- **A rule file has no size limit.** A `.aiignore` is read in full, with no byte or rule-count cap,
  so a pathological file costs memory and work per visited path. The cost is the file owner's to
  control and it is visible in a slow call; a cap would either fail a call a normal project never
  triggers or truncate the rules - the silent under-exclusion this format refuses everywhere else.
- **The refusal is the only exclusion surface.** No `/info` section lists the chain's roots or
  rule files, and the session start does not check whether the cwd itself is excluded: both would
  read rule files outside a turn and would need a degraded mode for a broken one. A cwd excluded by
  a tier's rule surfaces in the first file-tool refusal, which names rule and origin, while
  `bash` and `run` keep working.
- **No absolute rules.** A rule only reaches below its own directory; a project cannot exclude
  `/usr/local/bin` from its own file, and a `..` segment in a rule line is refused loudly rather
  than staying a silently inert rule. Keeping a tree out of reach stays a matter of the permission
  tiers.
- **No file-only rule spelling.** As in gitignore, a rule that names a path matches a file and a
  directory alike; only the trailing `/` restricts a rule to directories. The lane that is missing
  is the opposite one, and it costs nothing: the code floor needs it no more than a project rule
  does, because both are evaluated with the entry kind being judged.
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
