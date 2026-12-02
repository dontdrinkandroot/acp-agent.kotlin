# Design

## Context

See `proposal.md` - Why. The constraints that shape the implementation:

- **One seam today.** `FileAccessExclusions` is a flat list of parsed globs with no file I/O; every
  caller passes the cwd as an argument (`ToolTarget.kt`, `GlobTool`, `GrepTool`, `ListDirTool`,
  `TreeDiffCollector`). `ToolContext.fileExclusions` defaults to `FileAccessExclusions.DEFAULT`,
  so a construction path that forgets the policy silently falls back to the code floor.
- **Two walkers, two abort channels.** `walk` recurses with a prune callback and has no way to stop
  other than an exception; `treeFilesSorted` returns a full list before the mutation runs and drops
  everything that is not a regular file - the tree gate needs that list with the directory entries
  kept (D6).
- **Tool failures are values, tool crashes are exceptions.** `executeSafely` (`Tool.kt`) turns
  every non-cancellation exception into an error `ToolResult`; `ToolCallExecutor` wraps the whole
  `tool.execute` call in the same helper.
- **The prompt is a cached prefix.** It must not read a rule file, and an `.aiignore` edit must not
  change a byte of it (`system-prompt`).
- `sessionCwdProblem` gates a session on cwd shape only and knows nothing about policy.

## Goals / Non-Goals

**Goals:**

- One policy object per turn that answers a single question - "is this path excluded on this axis
  for this entry kind?" - for every file tool, with the code floor and the `.aiignore` chain behind
  one seam.
- A rule file failure that aborts the call *before any mutation*, uniformly, with no degraded mode.
- A validation order every path tool shares, so a call with several mistakes always reports the
  same one first.
- Tree mutations that cannot touch excluded content, directly or as part of a tree.

**Non-Goals:**

- No new configuration key, no user-level rule file, no off switch (proposal).
- No cache or diagnostic surface outside the policy (`/info`, the prompt and the session start stay
  policy-free).
- No rule-file content limits (see D8).
- No change to the permission tiers: the chain consumes the tier lists and decides nothing about
  what runs prompt-free.

## Decisions

### D1 - A verdict is (path, entry kind, access) and carries the deciding rule

The policy answers with a value, not a boolean: `Allowed` or `Excluded(rule, origin)`. The origin is
the path of the `.aiignore` carrying the rule (null for a floor entry, which has no file), rendered
relative to the cwd when it lies inside it and absolute otherwise. The refusal text keeps its
`'<path>' is excluded from tool access` prefix and appends the origin, so the model learns *which*
rule applied and *who* can change it - the only place it learns either, since the prompt names no
rule.

*Why:* a boolean would force the two call sites that must explain the decision (the refusal and the
tree gate) to re-derive the rule, and a returned string would leave the entry kind and the axis
untyped. *Alternative rejected:* an exception for a decision - it turns an ordinary outcome (a
pruned directory) into a crash path.

### D2 - The floor decides first, per axis; the chain fills only open axes

The floor is a list of entries, each naming the axes it covers (read/write) and evaluated before the
chain. A matching entry is the decision for its axis; an axis the floor leaves open is decided by
the chain. Entries keep exactly today's reach (cwd-relative path, basename outside the cwd) and are
otherwise judged like a project rule - same candidates, same entry kind, same ancestor rule - so the
policy has one verdict function, not two kinds of it.

Precedence, in one place because three layers compete: a floor entry that *denies* the axis, then an
ancestor directory either layer excluded (it outranks the floor's read allowance, which is why a
`.aiignore` inside an excluded tree is out of reach although the floor allows reading it), then a
floor entry that *allows* the axis, then the chain's own verdict for the path.

*Why:* "the floor is a complete layer above the chain" is only true if it is evaluated
independently of the chain's result; folding it into the rule list would let a project rule outrank
`.env*.local` depending on spelling. `!`-re-admission is a chain concept and is refused for floor
entries by construction.

*Consequence for the read allowance:* the chain is only consulted where the floor left the axis
open, so `read_file` on a broken `.aiignore` returns its content - the floor decides that call
before any rule file is parsed - as long as no other `.aiignore` of its chain is broken. A rule
file is part of its own directory's chain (it governs that directory's contents), so without the
floor short-circuit the one call that should quote a broken line would fail on it. Every call
judging a path *under* the broken file's directory still fails on it, and so does the ancestor test
that walks through that directory.

### D3 - One facade, two implementation units

`FileAccessExclusions` stays the single type the five call sites see; it holds the cwd and composes
an IO-free `ExclusionFloor` (code rules, no file access) with an `AiIgnoreChain` (rule files, cache,
symlink and parse failures). One `verdict(path, kind, access)` entry point.

*Why:* floor and chain change for different reasons (code policy vs. file format) and test
differently (pure fixtures vs. `.aiignore` fixture trees); the facade keeps "one path is judged by
one chain, whoever asks" structural instead of a convention. It also lets the policy own the cwd -
the five `cwd` parameters disappear, and `TreeDiffCollector` loses its own. Chain-root containment
is decided over resolved paths, the way `isWithinAnyRoot` resolves root and path, so a tier reached
through a link still roots the chain.

*Alternative rejected:* two independent services at the call sites - every new tool would have to
remember the composition order, which is exactly the drift issue #88 was about.

### D4 - A broken rule file is an exception; an exclusion is a value

`Excluded`/`Allowed` are values; a rule file that cannot be read, is not a regular file, is a
symlink out of the trusted set, or fails to parse raises `ExclusionRuleFileException` naming the
file (plus line and pattern for a parse error). The message is cached with the failure, so a second
hit within the turn raises a fresh exception with the identical text and states that the failure is
cached for the turn.

*Why:* "a broken chain file fails the call" must hold inside the walk and before the mutation, and
neither walker has another abort channel; `executeSafely` already turns the exception into the error
result, and `GlobSyntaxException` is the established precedent for a user-authored syntax artefact.
A third verdict case (`Broken`) would force four of five call sites to write a branch that must do
nothing and would leave the two walkers to hand-roll an abort.

*Accepted:* a target resolved before a tool's own `executeSafely` reports the failure as
`Tool <name> failed: ...` instead of `<Tool label> failed: ...`.

### D5 - One validation order for every path tool

`argument decoding and value validation → exclusion → existence, kind, readability → syntax
(regex / glob filter) → I/O`.

*Why:* a policy answer is never wrong for a path that does not exist, so the exclusion may run
before any probe of the target. It is not free of I/O - it reads the `.aiignore` files of the
path's ancestry - but those are the policy's own input and tell nothing about the target. A missing
path therefore no longer outranks an exclusion. The rule also makes "an excluded root outranks the
regex" fall out of the order instead of being an exception, and the single-file `grep` follows it
like every other tool.

*Consequence for `grep`'s root:* it is the one judged path whose kind is unknown before the probe -
the root may be a file or a directory. Judging it as both, the directory verdict first, keeps the
order intact: a root that only a directory rule names (`build/`) is refused although it turns out to
be a file, and a rule naming both kinds still yields one deciding rule instead of an ambiguity. The
alternative - probe the kind, then judge - would put the policy back after a probe for exactly this
one tool, which is what the order removes.

*Consequence:* argument *decoding* (presence, null, type, range - e.g. `read_file`'s `limit`) runs
before the exclusion; *syntax parsing* (regex, glob) runs after the usability checks, so "an
unusable root wins over a syntax error" keeps holding. Three relative orders turn around and are
named rather than left to be discovered: `read_file` validates its window *after* the exclusion
today (the exclusion runs first); `grep` refuses a symlink root after parsing the regex and after
the exclusion; the window is therefore validated first, and the symlink refusal moves behind the
exclusion and ahead of the regex parse. Every other relative order stays as today. No existing case
combines an exclusion with a window, existence or syntax error, so the turned orders are pinned by
new cases instead of flipped lines; the cases that do flip (`ReadFileToolTest`, `ListDirToolTest`)
flip because a policy file stops being unreadable, not because of the order.

### D6 - A named path and a mutated tree are both gated on the write axis

`delete_file`, `write_file`, `edit_file`, `delete_directory` and both move directions gate every
named path, a directory target as a directory entry. In addition `delete_directory` and
`move_directory` refuse the whole call when the tree contains an entry the *write* axis excludes,
naming the first one in sorted path order - the mutation must not delete or relocate content the
model may not even read, and must not remove what it may not write.

*Why:* otherwise the write axis has its hole exactly where the damage is largest (`delete_file
vendor/x` refused, `delete_directory vendor` removes the same bytes) and would defeat its own
write-only protections (`delete_directory .ai` would remove `.ai/run.json`).

*The gate scans entries, not only files.* An excluded directory is an entry in its own right - an
empty `cache/` that a rule names must block `delete_directory .` just as `cache/x` does, or the same
state is reachable through the parent. So the one tree walk yields entries with their kind and every
entry is judged; the evidence then filters that list down to regular files and keeps its "M of N
files" count unchanged. `.git` stays the only skip by name (below).

*Implementation note:* the gate and the evidence share one walk - the collector records the first *write*-excluded entry
instead of silently omitting it, and the two tools check it after collection
and before mutating. Its own diff still follows the read axis, so an entry the write axis refuses
but the read axis allows keeps its content; that branch is defence in depth only, because the gate
refuses the call first. The same order pushes the gate ahead of `executeMove`'s destination-parent
creation: creating the destination's missing parents is a mutation too, so a refused call must
leave the filesystem as it found it.

### D7 - The chain is read lazily, once per turn, cached per directory - errors included

One policy instance per turn, created next to `loadAgentsInstructions` and shared by every
`ToolContext` of the turn. The chain reads a directory's `.aiignore` on first need and caches the
parsed rules (or the failure); the cache dies with the turn.

*Why:* tool calls of one turn cannot disagree about a directory, and a rule edit applies from the
next turn, like `AGENTS.md` - but without re-billing the prompt prefix, since the prompt names no
rule. Reading rule files eagerly at turn start would make the prompt's cadence depend on the tool
set and would read files no call judges.

*Accepted:* an edit during a turn reaches only directories the turn has not judged yet.

### D8 - No size or rule-count cap

A `.aiignore` is read in full; there is no byte or rule limit.

*Why:* the user reports a genuine cost (memory, work per visited path) - not a silent
under-exclusion. A cap would have to either fail (a tool call that a normal project never triggers)
or truncate (the exact silent narrowing this format refuses elsewhere). Choosing no cap is honest
and leaves the decision with the file's owner.

*Risk:* a pathological file slows a walk. Mitigation: the read is once per directory per turn, and
the cost is visible to the user who created the file.

### D9 - `list_dir` states what it withheld, but only when it did

`list_dir` keeps its note-free renderer for a clean listing and for an empty directory (`No
matches`); it appends `...(N entries excluded)` - the existing `\n...(...)` suffix shape, after the
cap's own omission suffix - only when entries were withheld.

*Why:* a directory whose entire content is excluded would otherwise answer `No matches` - exactly
the reading issue #88 removed. The conditional form keeps the negative pin (no walk note without a
walk) alive: there are no walk counters to report, only one withheld count.

### D10 - The prompt, `/info` and the session start stay policy-free

No rule file is read by the prompt, `/info` gains no exclusion section, and `sessionCwdProblem`
gains no exclusion check. A cwd excluded by a tier's rule surfaces in the first tool call's refusal.

*Why:* all three would have to read rule files outside a turn and would need their own degraded mode
for a broken file - which the proposal forbids. The refusal per call names rule and origin, and
`bash`/`run` stay usable, so an excluded cwd degrades the file tools, not the session.

### D11 - A walk root that resolves elsewhere is judged in both spellings

A `list_dir`/`glob`/`grep` root is resolved once per call. When the real location differs from the
named path, every entry it yields gets a second verdict on the path it occupies at the resolved
location; pruning consults the same pair. Reported paths keep the named spelling. A root that
resolves nowhere contributes no resolved chain, as for a direct target.

*Why:* the same bytes must not be refused by `read_file` and searched by `grep`. Only the root can
be linked - a symlink discovered inside a walk is never followed - so the mapping `root/X →
realRoot/X` covers the whole tree, and one resolution per call is the entire cost. A directory rule
above the link's target (a `.aiignore` in the tier that holds the target) would otherwise reach the
direct target but not the walk.

*Alternative rejected:* judging the spelled chain only and documenting the gap - `read_file` and
`grep` would disagree about the same file, the silent under-exclusion this format refuses
everywhere else. *Alternative rejected:* resolving each visited entry - the walk skips discovered
links, so it would buy nothing and cost a resolution per file.

## Risks / Trade-offs

- **The tree gate blocks recursive cleanup.** A directory containing an excluded subtree, a secret
  file or a policy file cannot be deleted or moved as a whole. Mitigation: the refusal names the
  offending entry; the agent deletes the visible siblings individually, and the user can lift the
  rule.
- **The gate scans the shared walk's entry list, which skips `.git`.** A rule matching a path *inside* `.git` does not
  block a tree mutation (the content is never read either).
  Mitigation: documented; `.git` is a name-based skip with its own counter.
- **`TreeDiffCollector`'s excluded-file branch becomes unreachable under the gate.** Kept as a
  defence-in-depth check with a KDoc line, because a future caller may collect evidence without the
  gate.
- **A cached failure cannot be fixed within the turn.** Mitigation: the message says so, names the
  file and line, and the user edits between turns.
- **`Excluded(rule, origin)` allocates per visited path.** Mitigation: `Allowed` is a singleton
  object, and the chain is consulted only after the floor left the axis open.
- **A rule file outside the trusted set fails the call.** Mitigation: the error names link and
  target; the fix is a tier entry or an in-tree file.
- **No cap means unbounded work per visited path.** Mitigation: see D8; the cost is per directory
  per turn, not per file.
- **A symlinked walk root is judged twice per entry.** Mitigation: see D11 - one resolution per
  call, and an unlinked root costs nothing.

## Migration Plan

No persistent state changes and no session-record migration (`session-lifecycle` forbids a compat
shim). The change is breaking at three surfaces - `.aiignore` becomes a rule source and unwritable,
policy files become visible, excluded trees refuse tree mutations and search roots. Rollout order:
specs delta, then implementation (floor + chain, then the tool seam, then the prompt and docs);
rollback is a revert, since no stored artifact carries the new semantics.
