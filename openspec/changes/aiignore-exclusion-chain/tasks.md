# Tasks

## 1. Rule grammar: a verdict taking the entry kind

- [ ] 1.1 Add the rule verdict (naming / re-admission / no match, per entry kind) next to the
  existing selection test, and pin it: a positive branch naming a file, a content spelling naming
  the directory entry itself, a negation-only rule re-admitting, a mixed line cancelling its own
  positives. Verify with `test_class` on the grammar test class.
- [ ] 1.2 Prove the grammar refactor changed no tool behaviour: `test_class` on `GlobToolTest` and
  `GrepToolTest` stays green, schema pins included.

## 2. The code floor as its own layer

- [ ] 2.1 Extract the floor: entries naming the axes they cover and keeping today's reach (cwd-relative path, basename
  outside), evaluated before the chain - `.env*.local` denied to
  read and write, `.aiignore` denied to write, both `.ai` policy files denied to write.
- [ ] 2.2 Pin the floor without any rule file: the entries it must not overmatch still miss (`.env.example`,
  `.envlocal`, `.ai/run.json.bak`, a nested `.ai/run.json`), and a bare name
  reaches any depth while `.ai/run.json` guards only the session project's own file. The two
  pins that need the composition - a floor-named directory excludes its content like a project
  rule, a project rule cannot lift `.env*.local` - belong to 4.1, where the layer is composed.

## 3. The .aiignore chain

- [ ] 3.1 Implement the rule-file reader and pin its line format: comment, blank line, leading BOM,
  surrounding whitespace, CRLF, no inline comment, no escape, a `..` segment refused, a parse error
  naming file, line and pattern, a non-regular file and a symlink out of the trusted set failing
  the call, a large file read in full.
- [ ] 3.2 Assemble and evaluate the chain and pin it: the chain root is the outermost trusted
  directory, a rule anchors at its own file's directory, the last deciding rule wins, `!` re-admits,
  ancestors are judged as directories (existing or not), an excluded ancestor excludes its subtree,
  and a rule file below an excluded ancestor is never read.
- [ ] 3.3 Add the per-turn lazy cache with cached failures and pin that two calls of one turn share
  one reading of a directory while a second hit on a broken file repeats the identical message.

## 4. One policy seam

- [ ] 4.1 Make the policy own the cwd and compose floor plus chain behind one verdict entry point;
  remove the old factory functions and the `ToolContext` default, and build one instance per turn
  next to the `AGENTS.md` load. Pin the composition order here: a floor-named directory excludes
  its content like a project rule (the entry kind is judged), and no project rule lifts
  `.env*.local`. The test-side injection seam goes with them: `ToolTestSupport`'s
  `fileExclusions` argument disappears and the two cases that feed it a custom rule set (`ReadFileToolTest`,
  `ListDirToolTest`) plant a `.aiignore` in their fixture directory instead,
  so no test builds a policy the production code cannot build. Verify with `compileKotlin`.
- [ ] 4.2 Keep the refusal prefix and append the origin, and pin the origin rendering inside and
  outside the session cwd (relative inside, absolute outside).

## 5. Direct targets and tree mutations

- [ ] 5.1 Gate every named path on both axes (read for read/list/glob/grep, write for
  write/edit/delete/delete_directory and both move directions) and enforce the shared order (arguments, exclusion,
  usability, syntax, I/O). Pin that an excluded missing path reports the
  exclusion and that a malformed argument reports before it, including `read_file`'s invalid
  `limit` on an excluded path, and that `grep`'s single-file symlink refusal now follows the
  exclusion and precedes the regex parse - the three relative orders the new sequence turns around (`read_file`'s
  window, `grep`'s exclusion, `grep`'s regex).
- [ ] 5.2 Gate tree mutations on the write axis over the entries of one shared walk, directory
  entries included: `delete_directory` and `move_directory` refuse a tree holding an entry the write
  axis excludes - a policy file and an excluded empty directory included - name it and mutate
  nothing, which means the move creates the destination's missing parents only after the gate
  passed (creating them is a mutation too); the evidence filters the same list down to regular
  files. Pin the refusal, the untouched tree, an excluded empty directory blocking its parent, a
  tree without excluded content still mutating with full evidence, and a broken chain file failing
  the delete and the move before anything changes.

## 6. Search and list

- [ ] 6.1 Refuse an excluded search root in `list_dir`, `glob` and a single-file `grep` before the
  usability probe and before the regex or pattern, and pin all three orders. `grep`'s root is judged
  as both entry kinds, the directory verdict first, so a root matched only by a directory rule is
  refused although it is a file; pin that case. Resolve a directory root once per call and judge
  every entry at the resolved location too when the two spellings differ; pin a symlinked root whose
  target sits under a tier rule, with the named spelling in the result.
- [ ] 6.2 Prune excluded directories in the walk - after the symlink and `.git` skips, before the
  pattern prune, so a directory both rules prune counts once - add the `N directories excluded`
  counter, give the file bucket its noun and pin both note orders.
- [ ] 6.3 Give `list_dir` its withheld note and pin it: the note appears when entries were withheld,
  a listing whose whole content is withheld says so instead of reading like an empty directory, and
  a clean or empty listing stays note-free. Rewrite the two comments that state the opposite:
  `formatCappedListing`'s "list_dir uses it without any walk note" and `GlobTool`'s "a listing
  shares its renderer with list_dir, which stays note-free".
- [ ] 6.4 Reword the shared note hint and the tool descriptions, and update the schema pins they
  feed. Verify with `test_class` on the tool schema test.

## 7. Prompt and documentation

- [ ] 7.1 Replace the announced rule list with the mechanism section plus one escape hatch per
  policy file, remove the constructor argument and the dump's example list, and render it
  unconditionally. Pin the section, its byte-identical stability across a rule edit and its render
  without any rule file; flip the two prompt cases that enumerate the defaults, and drop
  `SystemPromptDumpTest`'s example-rule assertion with the dump's example list. Keep the section's
  heading: `SystemPromptTest` uses `substringBefore("## Excluded files")` as the marker for the
  path-free operating rules.
- [ ] 7.2 Update `AGENTS.md` (chain root, per-turn snapshot, `.aiignore` as the only rule source,
  an exclusion rule anchoring at its own file's directory instead of the cwd, no caps, the tree
  gate) and `README.md` (`.aiignore`, chain root, a configured tier extending the
  chain, the pre-existing-`.aiignore` warning, and the project-overlay section's write-only
  wording), and verify the documented statements against the code.

## 8. The policy files become readable

- [ ] 8.1 Allow the read axis on every policy file while keeping it unwritable, and flip the cases
  that asserted the policy files were hidden - the e2e listing `.ai/run.json` and the unit cases
  that refuse to *read* it (`ReadFileToolTest`, `ToolTargetTest`). Pin that a run-configuration
  tool still works while a project rule hides the file from the generic tools.

## 9. Black-box e2e

- [ ] 9.1 Pin on the wire: a rule file in a configured tier above the project governs it, a stray
  `.aiignore` in the project's parent is inert (create a dedicated parent directory for that
  scenario - the harness project itself sits directly in `/tmp`, and a file planted there would be
  a global side effect), a tier inside the cwd does not move the chain root,
  a tree mutation holding an excluded entry is refused, and the policy files appear in results but
  refuse every mutation.

## 10. Integration

- [ ] 10.1 Run the whole suite with `build` and clear the remaining warnings or failures in one
  pass; then re-read `openspec/specs/file-tools/spec.md` against the code and confirm every
  scenario is either pinned or says why it cannot be.

## Workflow follow-up

- Add `@Pins` annotations for the six new `file-tools` requirements in the same commit as the
  archive, because a pin naming a requirement that is not yet in `openspec/specs` fails
  `SpecPinsTest`. The modified requirements keep their names, so their existing pins still resolve.
- Keep the scenario name "A negated exclusion rule is refused at load" as it is: a MODIFIED block
  must not drop a scenario by name (`spec_validate` refuses it), so its body narrows to the bare
  `!` instead of the scenario being renamed. The misleading name is the tool's constraint, not an
  oversight - do not "fix" it back.
- Archive the change once the review is satisfied, then verify the merged specs and close the issue
  with a comment on the chosen approach.
