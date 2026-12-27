# file-tools Specification

## Purpose

Defines the tools that read, search and mutate files in the session's working directory and
its trusted paths: path handling, output shape and caps, move and delete semantics, exclusion
enforcement and the change evidence they report.

## Requirements

### Requirement: Relative paths resolve against the session cwd
Every path-scoped tool SHALL resolve a relative path against the session's working directory
before any I/O or permission decision, so the file touched is the file the decision approved.

#### Scenario: A relative read targets the session directory
- **WHEN** `read_file` is called with a relative path
- **THEN** the file inside the session cwd is read

### Requirement: File access uses the client proxy when the client offers it
`read_file`, `write_file` and `edit_file` SHALL use the client's filesystem proxy when the
client advertises read and write filesystem capabilities and `tools.fsProxy` is not disabled,
and SHALL otherwise use local disk. The proxy SHALL NOT be called when it is unavailable.

#### Scenario: Proxy in use
- **WHEN** the client advertises read and write fs capabilities
- **THEN** reads and writes go through the client's filesystem methods, so unsaved editor state is seen

#### Scenario: Proxy disabled in configuration
- **WHEN** `tools.fsProxy` is false
- **THEN** the local filesystem is used even though the client offers the proxy

#### Scenario: Proxy capability absent
- **WHEN** the client advertises no filesystem capabilities
- **THEN** no client filesystem method is called and local disk is used

### Requirement: read_file renders numbered lines and pages explicitly
`read_file` SHALL render content as fixed-width 1-based `number│content` lines with one
stripped trailing line terminator, SHALL require a `limit` between 1 and 2000 lines, and SHALL
append a continue footer naming the shown range, the total and the next line when the window
does not cover the file.

#### Scenario: Numbered output
- **WHEN** a five-line file is read with a limit covering it
- **THEN** each line is prefixed with its number and the content is otherwise verbatim

#### Scenario: A missing limit is refused
- **WHEN** `limit` is absent or outside 1..2000
- **THEN** the call fails before any I/O with a message naming the requirement

#### Scenario: A truncated window says so
- **WHEN** the window is shorter than the file
- **THEN** the footer names the shown range, the total line count and the line to continue from

#### Scenario: An empty file is explicit
- **WHEN** the file or window has no lines
- **THEN** the result reads `(empty content)` instead of a phantom line

#### Scenario: A line past the end is an error
- **WHEN** `line` exceeds the file's line count
- **THEN** the call fails naming the requested line and the actual count

#### Scenario: An over-long line is clamped
- **WHEN** a line exceeds 2000 characters
- **THEN** the rendered line is truncated with a visible marker

#### Scenario: A non-regular file is refused
- **WHEN** the path names a FIFO or device
- **THEN** the call fails instead of blocking or streaming forever

#### Scenario: A huge file is read windowed
- **WHEN** the file is larger than any size cap
- **THEN** the requested window is read without a size refusal

### Requirement: Client proxy reads never claim a completeness they cannot know
A read window SHALL never infer completeness from the response shape. A response that ignores
the requested limit SHALL be resolved by re-reading the whole file and slicing the window
locally; an ambiguous window SHALL be settled by one probe past the window. A failing probe
SHALL be treated as truncated.

#### Scenario: A limit-ignoring client still pages correctly
- **WHEN** the client returns the whole file although a limit was requested
- **THEN** the window is sliced locally and the footer states the real total

#### Scenario: No phantom footer at end of file
- **WHEN** the window ends exactly at the end of the file
- **THEN** no continue footer is rendered

#### Scenario: A failed probe truncates conservatively
- **WHEN** the probe fails
- **THEN** the window is reported as truncated

### Requirement: edit_file applies a delta and both writes report the whole file
`edit_file` SHALL replace an exact substring that occurs exactly once and SHALL fail
otherwise. A completed write or edit SHALL report the change as a whole-file diff when the
change is not rendered by the client proxy, and SHALL report a new file as having no old
content only when the file is genuinely absent.

#### Scenario: A non-unique match fails
- **WHEN** the search string occurs more than once or not at all
- **THEN** the call fails and the file is untouched

#### Scenario: A whole-file diff
- **WHEN** the edit is applied locally
- **THEN** the diff carries the complete old and new content

#### Scenario: An existing but unreadable file is not reported as new
- **WHEN** the old content of an existing file cannot be read
- **THEN** the diff is omitted with a note instead of claiming an empty old text

### Requirement: Listing and searching bound their results and hide excluded files

`list_dir` and `glob` SHALL list at most 500 entries with an omission suffix and SHALL omit
entries matching an exclusion rule; `grep` SHALL search no excluded file. `list_dir` SHALL state
the number of entries it withheld and SHALL stay note-free when it withheld none. `grep` SHALL cap
matches at 500 while collecting, truncate each matched line at 500 characters and append the note
defined by "A search result says what it withholds".

#### Scenario: Listing cap

- **WHEN** a directory holds more than 500 entries
- **THEN** 500 are listed and a suffix states how many are omitted

#### Scenario: Search cap

- **WHEN** a pattern matches more than 500 lines
- **THEN** the smallest 500 by path and line are reported and the note names the reached match cap

#### Scenario: Binary files are skipped and counted

- **WHEN** the search walks a binary file next to a matching one
- **THEN** no matches are reported from it and the note counts it

#### Scenario: Excluded files are skipped and counted

- **WHEN** the search walks an excluded file next to a matching one
- **THEN** its content is not searched and the note counts it

#### Scenario: A listing states what it withheld

- **WHEN** `list_dir` omits an excluded entry
- **THEN** the listing ends with a note naming how many entries were excluded

#### Scenario: A clean listing carries no note

- **WHEN** `list_dir` withholds nothing
- **THEN** the listing carries no note, whether it is empty or holds entries

#### Scenario: The withheld count is taken before the listing cap

- **WHEN** a directory holds excluded entries and more than 500 visible ones
- **THEN** the note counts every excluded entry, while the omission suffix counts only the cap's
  overflow, because the exclusion test precedes the cap

#### Scenario: A listing whose whole content is withheld says so

- **WHEN** every entry of a listed directory is excluded
- **THEN** the listing reads `No matches` plus the note naming how many entries were withheld,
  instead of reading like an empty directory

### Requirement: grep accepts a single file as its path, glob does not
`grep` SHALL accept a single file as the search path and search only that file; `glob` SHALL
refuse a file as the root.

#### Scenario: Single-file grep
- **WHEN** `grep` names a file
- **THEN** only that file is searched

#### Scenario: glob refuses a file root
- **WHEN** `glob` names a file as its root
- **THEN** the call fails

#### Scenario: A symlinked single file is refused for grep
- **WHEN** the named path is a symlink
- **THEN** `grep` refuses instead of following it

### Requirement: An unusable search root fails loudly
`list_dir`, `glob` and `grep` SHALL fail with a named message when the root does not exist, is
not a directory or is not readable, instead of returning an empty result.

#### Scenario: Missing root
- **WHEN** the path does not exist
- **THEN** the call fails with `Path not found`

#### Scenario: File as directory root
- **WHEN** `list_dir` names a file
- **THEN** the call fails with `Not a directory`

#### Scenario: Unreadable root
- **WHEN** the root directory cannot be listed
- **THEN** the call fails with `Not readable`

### Requirement: Walks never follow discovered symlinks or enter .git

Directory walks SHALL skip symlinks and `.git` directories encountered inside the walk. A named
root MAY resolve through a symlink, because the permission layer decides whether the real location
is approved, and `.git` content SHALL still be caught by the symlink scan and the recursive delete.
Beyond these two only a negative pattern or an exclusion rule SHALL keep the walk out of a
directory: no other ignore file is a rule, no built-in directory name is a skip, and hidden files
are visited.

#### Scenario: A symlink inside the tree is not followed

- **WHEN** the walked directory contains a symlink to outside the project
- **THEN** the walk does not descend into or read through it

#### Scenario: .git is not searched

- **WHEN** `grep` walks a project with a `.git` directory
- **THEN** no match is reported from inside `.git`

#### Scenario: A named root may be a symlink

- **WHEN** the search root itself is a symlink into an approved directory
- **THEN** the search follows the named root and judges its content at both spellings

#### Scenario: An ignore file hides nothing

- **WHEN** a `.gitignore` lists `build/`, no `.aiignore` does, and a matching file lies below `build/`
- **THEN** that file is searched, because only `.aiignore` supplies rules

#### Scenario: An ignore file is itself visible

- **WHEN** the pattern occurs only inside `.gitignore`
- **THEN** the match is reported, because the file is searchable

#### Scenario: A vendored directory is entered

- **WHEN** a matching file lies below `vendor/` and no rule excludes it
- **THEN** that file is searched, because no directory name is suppressed

#### Scenario: A hidden file is visited

- **WHEN** `glob` lists a directory whose only file is `.a.txt`, with the pattern `*`
- **THEN** `.a.txt` is listed, because hidden files are visited like any other

#### Scenario: An excluded directory is pruned and counted

- **WHEN** the walk meets a directory an exclusion rule names
- **THEN** it is not entered and the note counts it as an excluded directory

#### Scenario: An excluded directory the pattern also prunes is counted once

- **WHEN** the walk meets a directory that an exclusion rule names and a negative pattern also prunes
- **THEN** it counts as an excluded directory only, because the exclusion test runs before the
  pattern test, like it does for files

### Requirement: move_file renames without overwriting
`move_file` SHALL fail when the destination exists, SHALL create missing destination parents,
and SHALL report the change as a delete plus add pair for every moved file.

#### Scenario: An existing destination is refused
- **WHEN** the destination already exists
- **THEN** the call fails and neither file changes

#### Scenario: Missing parents are created
- **WHEN** the destination's parent directory does not exist
- **THEN** it is created and the file moved

#### Scenario: Rename evidence
- **WHEN** a file is moved
- **THEN** the result carries a removal diff for the source and an addition diff for the destination

### Requirement: Deleting a file refuses directories and symlinks
`delete_file` SHALL delete a regular file only, SHALL refuse a directory or a symlink, and
SHALL carry the removed content as its evidence.

#### Scenario: A directory is refused
- **WHEN** `delete_file` names a directory
- **THEN** the call fails and nothing is deleted

#### Scenario: A symlink is refused
- **WHEN** `delete_file` names a symlink
- **THEN** the call fails

#### Scenario: The removed content is reported
- **WHEN** a file is deleted
- **THEN** the result carries a removal diff with the file's content

### Requirement: Deleting a directory is refused when it contains a symlink
`delete_directory` SHALL delete recursively and SHALL refuse the whole operation when the tree
contains any symlink, because a link could redirect the deletion outside the approved project.

#### Scenario: A symlink in the tree blocks the delete
- **WHEN** the directory contains a symlink anywhere in its tree
- **THEN** the call fails and nothing is deleted

#### Scenario: A clean tree is removed with evidence
- **WHEN** the directory contains only regular files and directories
- **THEN** the tree is removed and each file is reported as a removal diff

### Requirement: Excluded files are unreachable through the file tools

A path SHALL be refused on the read axis to `read_file`, `list_dir`, `glob`, `grep`,
`read_image` and `read_pdf` and on the write axis to `write_file`, `edit_file`, `delete_file`,
`delete_directory` and both move directions. `delete_directory` and `move_directory` SHALL also
refuse a tree holding a write-excluded entry, before mutating. A code floor SHALL decide before
any project rule, and the refusal SHALL name the deciding rule and, for a project rule, its
origin.

#### Scenario: A direct read is refused

- **WHEN** `read_file` names an excluded file
- **THEN** the call fails naming the rule (and, for a project rule, its origin), without reading
  or asking for permission

#### Scenario: A move is refused in both directions

- **WHEN** an excluded file is moved onto another name, or another file is moved onto it
- **THEN** both calls fail

#### Scenario: A symlink to an excluded file is refused

- **WHEN** an alias link resolves to an excluded file
- **THEN** the direct read is refused, judged by the resolved path's chain as well as by the link's

#### Scenario: The tree evidence omits excluded content

- **WHEN** a deleted or moved tree holds an entry the write axis excludes
- **THEN** the call is refused before mutating, so no excluded content enters the evidence and
  nothing is removed or renamed

#### Scenario: A tree holding a policy file is not mutated

- **WHEN** `delete_directory` or `move_directory` names a tree that holds `.ddr-acp-agent/run.json`
- **THEN** the call is refused, because the file is never writable - also not as part of a tree

#### Scenario: The policy directory itself is not mutated

- **WHEN** `delete_directory` or `move_directory` names `.ddr-acp-agent/`
- **THEN** the call is refused, because the directory is itself write-excluded

#### Scenario: An excluded empty directory blocks the tree around it

- **WHEN** a rule excludes `cache/` and `delete_directory` or `move_directory` names its parent
- **THEN** the call is refused naming that directory, because the entry is excluded whether or not
  it holds a file

#### Scenario: A negated exclusion rule is refused at load

- **WHEN** a rule line holds only `!`
- **THEN** the call fails naming the file, the line and the pattern, because one character must not
  lift every rule above it

#### Scenario: A write or delete is refused

- **WHEN** `write_file`, `edit_file`, `delete_file` or `delete_directory` names an excluded path
- **THEN** the call fails and the path is untouched

#### Scenario: A tree without excluded content is mutated with full evidence

- **WHEN** a deleted or moved tree holds no excluded entry
- **THEN** the call proceeds and every file is reported as a diff

#### Scenario: A code default outranks the chain

- **WHEN** a project rule re-admits `.env.local`
- **THEN** the read is still refused, because the code default decides the secret rule

#### Scenario: An excluded path outranks a missing path

- **WHEN** a tool names an excluded path that does not exist
- **THEN** the call fails with the exclusion, because the policy is decided before the target is probed

#### Scenario: A malformed argument outranks the exclusion

- **WHEN** a call both misses a required argument and names an excluded path
- **THEN** the call fails with the argument error, because the arguments are decoded first

### Requirement: Path arguments are decoded strictly
A tool argument that is present but explicitly null SHALL be refused with
`'<name>' must not be null`, an absent argument with `Missing '<name>'`, and a wrongly typed
one with `'<name>' must be <type>`.

#### Scenario: Explicit null is refused
- **WHEN** a string argument is sent as JSON null
- **THEN** the call fails with `'<name>' must not be null` and nothing is written or executed

#### Scenario: Missing argument
- **WHEN** the argument key is absent
- **THEN** the call fails with `Missing '<name>'`

### Requirement: Line-based reads share one line-counting convention
`read_file`, `grep` match numbers and paged `web_fetch` output SHALL count lines by one
convention: a trailing newline terminates the last line, a blank line between terminators is
real, and an empty file has zero lines.

#### Scenario: Trailing newline is not an extra line
- **WHEN** a file ends with a newline
- **THEN** the reported line count does not include a phantom empty last line

#### Scenario: A single blank line is one line
- **WHEN** a file consists of one newline character
- **THEN** it has one blank line

### Requirement: Glob patterns anchor by path separator

A file-selection pattern SHALL match when it matches any candidate: the path relative to the
search root; the path relative to the session cwd when the search root lies inside it; and, per
branch, the basename when that branch contains no `/`. A leading `/` SHALL restrict the pattern to
the anchor - the search root, or the directory of the `.aiignore` carrying an exclusion rule - so
only that candidate is tested.

#### Scenario: A bare pattern reaches every depth

- **WHEN** `grep` searches a directory with `glob` set to `*.cpp` and a matching file lies in a
  subdirectory
- **THEN** that file's matches are reported

#### Scenario: A pattern may repeat the search root's own name

- **WHEN** `glob` searches a subdirectory as its root with a pattern that repeats the root's own
  name, such as `tests/**/*.php` with root `tests`
- **THEN** the files below that root are listed

#### Scenario: A rooted pattern matches against the session cwd

- **WHEN** `grep` searches the subdirectory `src` with the pattern `src/main/*.kt`
- **THEN** the files below `src/main` are searched

#### Scenario: A leading slash pins the pattern to the search root

- **WHEN** the pattern is `/README.md` and a `README.md` also exists in a subdirectory
- **THEN** only the file at the search root is selected

#### Scenario: A bare branch of a mixed group keeps its basename rule

- **WHEN** the filter is `{src/*,*.md}` and a `.md` file lies outside `src`
- **THEN** the file is selected, because the bare branch matches the basename at any depth

#### Scenario: A root outside the cwd has no cwd candidate

- **WHEN** `grep` searches an absolute root outside the session cwd with a rooted pattern
- **THEN** the pattern is matched against the root-relative path only

#### Scenario: An exclusion rule anchors at its own file's directory

- **WHEN** the `.aiignore` in `src` holds `/generated/`
- **THEN** only the content of `src/generated` is excluded, not a `generated` tree elsewhere

### Requirement: Glob groups alternate between branches
A `{a,b}` group SHALL match any of its branches, SHALL nest, and SHALL accept branches of any
shape. An empty alternative SHALL be refused as a syntax error instead of matching nothing.

#### Scenario: Alternation selects several extensions
- **WHEN** the filter is `*.{yml,j2}`
- **THEN** both `.yml` and `.j2` files are selected

#### Scenario: Alternation nests
- **WHEN** a group contains another group and a file matches an inner branch
- **THEN** the file is selected

#### Scenario: An empty alternative is refused
- **WHEN** the pattern contains an empty branch, such as `a{,b}`
- **THEN** the call fails naming the empty alternative instead of silently matching only `ab`

### Requirement: A leading bang negates the pattern
A leading `!` on a branch SHALL exclude what it matches: a file is selected when some positive
branch matches and no negative branch does; only negations SHALL select everything else. A `!`
elsewhere SHALL stay literal. A negated directory excludes its content, tested against the same
candidates as a file entry; a trailing `/**` also matches the directory itself. Bare `!vendor`
matches at any depth, `!vendor/` and `!vendor/**` only at the root. Negation SHALL apply to `glob`
too.

#### Scenario: A lone negation means everything but
- **WHEN** the filter is `!vendor/**`
- **THEN** matches outside `vendor` are reported and none from inside it

#### Scenario: A bare negation reaches every depth
- **WHEN** the filter is `!vendor` and files exist below `a/vendor/lib`
- **THEN** no file below `a/vendor` is searched

#### Scenario: A directory negation with a slash stays rooted
- **WHEN** the filter is `!vendor/` and a `vendor` directory lies below `a` while the search root
  also holds one
- **THEN** the root-level `vendor` is not searched and the nested one is

#### Scenario: glob accepts negation
- **WHEN** `glob`'s pattern is `!*.min.js`
- **THEN** minified files are omitted from the listing

#### Scenario: A bang inside a pattern is a literal
- **WHEN** the pattern is `a!b`
- **THEN** only a file named `a!b` matches, and the call does not fail

#### Scenario: A leading bang always negates
- **WHEN** the filter is `!foo.txt` and a file named `!foo.txt` exists at the search root
- **THEN** the `!` is the operator: the pattern excludes `foo.txt` and never names the file, which a lone
  negation only reaches as "everything else"

#### Scenario: A mixed group selects positives minus negatives
- **WHEN** the filter is `{*.kt,!*.min.kt}`
- **THEN** `.kt` files are searched except the minified ones

#### Scenario: A negated directory is tested like a file
- **WHEN** `grep` searches the root `src` inside the cwd with the filter `!src/vendor/**`
- **THEN** the files below `src/vendor` are never visited

### Requirement: A trailing slash, a question mark and a double star have defined meaning
A trailing `/` SHALL be normalized to `/**`, so `src/` selects the content of `src` and `!vendor/`
excludes it; the rewrite precedes bare-ness, so `src/` is rooted and `src` bare. `?` SHALL match
one character other than `/`. A `**` segment SHALL cross zero or more directories, a trailing `/**`
SHALL select everything below it, a lone `**` every file; otherwise every maximal run of `*` SHALL
match like one `*`. Matching SHALL be case-sensitive.

#### Scenario: A trailing slash selects a directory's content
- **WHEN** the pattern is `src/`
- **THEN** the files below `src` are selected, not an entry named `src`

#### Scenario: Matching is case-sensitive
- **WHEN** the pattern is `*.TXT` and the file `a.txt` exists
- **THEN** it is not selected, like rg's `--glob`

#### Scenario: A double star inside a segment is not an operator
- **WHEN** the pattern is `a**b`
- **THEN** it matches like `a*b` instead of failing

#### Scenario: A longer star run is not an operator
- **WHEN** the pattern is `a***b`
- **THEN** it matches like `a*b` instead of failing or crossing `/`

#### Scenario: A double star segment crosses directories
- **WHEN** the pattern is `src/**/*.kt`
- **THEN** files nested at any depth below `src` are selected

#### Scenario: A double star segment also matches zero levels
- **WHEN** the pattern is `src/**/*.kt` and the file `src/Main.kt` exists
- **THEN** that file is selected too

#### Scenario: A trailing double star selects everything below
- **WHEN** the pattern is `src/**`
- **THEN** a file nested at any depth below `src` is selected

#### Scenario: A question mark matches one character
- **WHEN** the pattern is `?.txt`
- **THEN** `a.txt` is selected and `ab.txt` is not

#### Scenario: Wildcards match a leading dot
- **WHEN** the pattern is `*.txt` and a hidden file `.a.txt` exists
- **THEN** it is selected, because `*` does not exclude a dot

### Requirement: Unsupported glob syntax fails loudly

Unsupported file-selection syntax SHALL fail with a message naming the pattern and the problem: an
opening `[` (character classes), a backslash escape, a comma outside braces, an unclosed `{`, a
stray `}` or a blank pattern. Argument decoding SHALL run first, then the root's exclusion, then
the root's usability, then `grep`'s regex and the pattern. An exactly empty `glob` filter means no
filter, and a single-file path ignores the filter without parsing it. `grep`'s `pattern` stays a
regex.

#### Scenario: A character class is refused

- **WHEN** the pattern is `[ab].cpp`
- **THEN** the call fails naming the unsupported character class

#### Scenario: A backslash escape is refused

- **WHEN** the pattern escapes a metacharacter with a backslash
- **THEN** the call fails naming the unsupported escape

#### Scenario: A comma outside braces is refused

- **WHEN** the pattern is `*.js,*.ts`
- **THEN** the call fails and names the `{a,b}` form for listing alternatives

#### Scenario: An unclosed group is refused

- **WHEN** the pattern opens a `{` without closing it
- **THEN** the call fails naming the unclosed group

#### Scenario: A blank pattern is refused

- **WHEN** `glob`'s pattern is whitespace only or exactly empty
- **THEN** the call fails instead of treating it as "no files"

#### Scenario: An empty glob filter selects every file

- **WHEN** `grep` is called with an exactly empty `glob` argument
- **THEN** no filter is applied and the call does not fail

#### Scenario: A filter on a single-file path is not parsed

- **WHEN** `grep` names a single file and the `glob` filter is malformed
- **THEN** the call searches the file and does not fail

#### Scenario: An unusable root wins over a syntax error

- **WHEN** the search root is unusable and `grep`'s regex and the filter are also invalid
- **THEN** the call fails with the root error

#### Scenario: The regex outranks the filter

- **WHEN** `grep`'s regex and its `glob` filter are both invalid but the root is usable
- **THEN** the call fails with the regex error

#### Scenario: An excluded root outranks everything after it

- **WHEN** the search root is excluded and the root is also unusable with an invalid pattern
- **THEN** the call fails with the exclusion, because the policy precedes every probe and parse

### Requirement: A search result says what it withholds

`grep` and `glob` SHALL append one note naming what the result withholds. An empty result always
carries it: files considered (even `0`), then every non-zero counter in this order - rejected by
the pattern, directories pruned by the pattern, directories excluded, searched, binary, unreadable,
files excluded, entries in `.git`, symlinks, directories not entered. A `grep` result with matches
carries only the withheld part, excluded directories leading; a non-empty `glob` listing carries
none.

#### Scenario: The note reads as a prosaic list

- **WHEN** the search considers 16 files, of which 12 are rejected, one is binary and two
  directories were pruned by the pattern
- **THEN** the note reads `(16 files considered; 12 rejected by the pattern; 2 directories pruned
  by the pattern; 3 searched; 1 binary)`, in that order

#### Scenario: A single-file search considers its one file

- **WHEN** `grep` names a single binary file
- **THEN** the note reads `(1 file considered; 1 binary)`

#### Scenario: A pattern that rejected everything is named

- **WHEN** every visited file is rejected by the pattern
- **THEN** the note reports how many files were considered and how many the pattern rejected

#### Scenario: A pruned directory is counted apart from rejected files

- **WHEN** a negative pattern keeps the walk out of a directory and nothing else matches
- **THEN** the note reports `1 directory pruned by the pattern`, not a rejected file and not a
  directory not entered

#### Scenario: A .git miss is distinguishable from a real absence

- **WHEN** the pattern targets content inside `.git` and nothing else matches
- **THEN** the note reports the entries skipped in `.git`

#### Scenario: Walk counters count entries, not the files beneath them

- **WHEN** a `.git` directory holding many files is pruned
- **THEN** the note reads `1 entry in .git`, because its content is never walked

#### Scenario: A symlink is counted

- **WHEN** the walk meets a symlink inside the search root
- **THEN** the note counts it as a symlink and nothing behind it is searched

#### Scenario: An exclusion is distinguished from a filter rejection

- **WHEN** the only candidate is hidden by an exclusion rule
- **THEN** the note reports it as excluded, not as rejected by the pattern

#### Scenario: An unreadable file is not a miss

- **WHEN** the only candidate cannot be read
- **THEN** the note reports it as unreadable instead of only `No matches`

#### Scenario: An empty tree still explains itself

- **WHEN** the walk considers no file at all
- **THEN** the note names `0` considered files instead of vanishing

#### Scenario: A plain miss still carries the note

- **WHEN** the only file was searched, matched nothing and nothing was rejected or skipped
- **THEN** the note reads `(1 file considered; 1 searched)` instead of being omitted

#### Scenario: A capped match result says so

- **WHEN** a pattern matches 600 lines and the cap keeps 500
- **THEN** the note names the reached match cap, so the 500 matches do not read as a complete answer

#### Scenario: A clean match result stays bare

- **WHEN** a file matches and no file was withheld
- **THEN** no note follows the match lines

#### Scenario: A filtered hit does not report its own rejections

- **WHEN** `grep` runs with a filter that rejected other files but reports matches
- **THEN** the note names no rejected files, because the filter is not something the tool withheld

#### Scenario: A non-empty glob listing carries no note

- **WHEN** `glob` lists some files while the pattern rejects others
- **THEN** the listing carries no note, because a rejected file is not part of the answer

#### Scenario: A glob note has no content buckets

- **WHEN** a `glob` note renders for an empty result
- **THEN** it names no binary or unreadable count, because `glob` never reads content

#### Scenario: An excluded directory is counted apart from excluded files

- **WHEN** the walk meets a directory an exclusion rule names and nothing else matches
- **THEN** the note reports `1 directory excluded`, and the file counter stays a file count

#### Scenario: A match result leads its withheld counters with excluded directories

- **WHEN** a `grep` result has matches and the walk pruned an excluded directory
- **THEN** the note names the excluded directory before the other withheld counters

### Requirement: The .aiignore chain supplies the project's exclusion rules

A path's rules SHALL come from the `.aiignore` files between its chain root and its parent
directory. The chain root is the outermost trusted directory containing it, formed from the session
cwd and both directory tiers - the read tier including the agent's scratch directory. A rule file
governs its own directory's contents, never the directory itself. A path inside no trusted
directory has no chain.

#### Scenario: A rule governs its own directory's contents

- **WHEN** a `.aiignore` line names `build/` and a file lies below `build/`
- **THEN** that file is excluded, while the `.aiignore` does not exclude its own directory

#### Scenario: A rule anchors at its own file's directory

- **WHEN** the `.aiignore` in `a/` holds `/x.txt`
- **THEN** `a/x.txt` is excluded and `a/b/x.txt` is not

#### Scenario: A tier above the project moves the chain root up

- **WHEN** `permissions.readableDirectories` lists `/data`, the cwd is `/data/proj`, and `/data/.aiignore` names `proj`
- **THEN** every file tool refuses the cwd's content, naming that rule

#### Scenario: A rule file above the outermost root is never read

- **WHEN** a `.aiignore` lies above every trusted directory and names the session cwd
- **THEN** it changes nothing, because it is not part of the chain

#### Scenario: A tier inside the cwd does not reach a sibling tree

- **WHEN** a readable tier lies inside the cwd and its `.aiignore` names a sibling under the cwd
- **THEN** that sibling is not excluded, because the file is not on the judged path's ancestry

#### Scenario: A path outside every trusted directory has no chain

- **WHEN** a path lies outside the cwd and outside every configured tier
- **THEN** only the code defaults govern it, because no project owns the path

#### Scenario: A rule edit applies from the next turn

- **WHEN** a `.aiignore` is edited while a turn runs
- **THEN** that turn keeps the reading it already has and the next turn sees the change

#### Scenario: The saved file governs, not the editor buffer

- **WHEN** the client offers a filesystem proxy that sees an unsaved `.aiignore` edit
- **THEN** the saved file on disk decides, and the rule file's own read never surfaces in a tool result

### Requirement: The nearest deciding rule wins and a negation re-admits

Within the chain the rule files SHALL be applied in chain order and the lines of one file in file
order, so the rule nearest to the path decides last and the last deciding rule wins. A rule of only
negations SHALL re-admit a path when one of its branches matches. A line mixing both signs SHALL
keep the grammar's meaning, so its negative branches cancel its own positive ones. A line holding
only `!` SHALL be refused loudly.

#### Scenario: The last deciding rule wins

- **WHEN** the chain root's `.aiignore` names `vendor/*` and `vendor/.aiignore` holds `!lib/`
- **THEN** `vendor/lib` is accessible while its siblings stay excluded

#### Scenario: A negation-only rule re-admits

- **WHEN** a rule names `logs/*` and `logs/.aiignore` holds `!keep.log`
- **THEN** `logs/keep.log` is accessible

#### Scenario: A mixed line keeps the grammar's meaning

- **WHEN** a line reads `{*.log,!keep.log}`
- **THEN** it names everything matching `*.log` that is not `keep.log`

### Requirement: A rule file is a line list with a strict format

A `.aiignore` SHALL be read line by line. A leading BOM, surrounding whitespace and a trailing
carriage return SHALL be stripped before the line is classified: `#` at the stripped start is a
comment, a line that is then blank carries no rule, and an indented rule is a rule. There are no
inline comments and no escapes, and a `..` segment is refused. A rule file that cannot be read or
parsed SHALL fail the tool call instead of silently un-ignoring anything.

#### Scenario: A comment line is not a rule

- **WHEN** a line starts with `#` and contains `[abc]`
- **THEN** the line carries no rule and the character class is not a syntax error

#### Scenario: A blank line carries no rule

- **WHEN** the file holds an empty line between two rules
- **THEN** the two rules apply and the empty line does nothing

#### Scenario: An invisible character cannot turn a rule into a literal

- **WHEN** the file is authored with CRLF, a BOM, or indented rule lines
- **THEN** each rule still names what its text says

#### Scenario: There is no inline comment

- **WHEN** a rule reads `build/ # generated`
- **THEN** it names only a file called ` # generated` inside `build`, because the text after `/` is literal

#### Scenario: A name starting with a hash needs another spelling

- **WHEN** the file must name a path called `#generated`
- **THEN** `/#generated` names it, and a line-leading `#` cannot

#### Scenario: A parent segment is refused

- **WHEN** a rule line contains a `..` segment
- **THEN** the call fails naming the file, the line and the pattern, and points at the `.aiignore`
  that should govern that path instead

#### Scenario: A parse error names file, line and pattern

- **WHEN** a rule line contains a character class or a backslash escape
- **THEN** the call fails naming the file, the line number and the pattern

#### Scenario: An unreadable rule file fails the call

- **WHEN** a `.aiignore` on the chain cannot be read
- **THEN** the call fails naming the file instead of ignoring its rules

#### Scenario: A non-regular rule file fails the call

- **WHEN** a chain position holds a FIFO or a device instead of a file
- **THEN** the call fails naming it instead of hanging

#### Scenario: A symlink out of the trusted set fails the call

- **WHEN** a `.aiignore` is a symlink whose target lies outside every trusted directory
- **THEN** the call fails naming the link and its target

#### Scenario: A symlink inside the trusted set anchors at the link

- **WHEN** a `.aiignore` is a symlink whose target lies inside a trusted directory
- **THEN** its rules anchor at the link's directory, never at the target's

#### Scenario: A failure is cached for the turn

- **WHEN** a second tool call of the same turn hits the same broken rule file
- **THEN** it fails with the identical message, which states that the failure is cached for the turn

#### Scenario: A large rule file is read in full

- **WHEN** a rule file holds a thousand rules, or a single very long line
- **THEN** every rule applies, because the file has no size and no rule-count cap

### Requirement: An excluded ancestor directory excludes its content

A path SHALL be excluded when any ancestor directory is excluded on the judged axis, whether a
project rule or a code default excluded it. A chain exclusion of an ancestor SHALL be lifted only
by a rule re-admitting that directory itself. Ancestors SHALL be judged as directories - existing
or not - and a directory target SHALL be judged as a directory entry, so a content spelling like
`build/` names the directory `build`. A rule file inside an excluded directory SHALL NOT be read.

#### Scenario: A negated child cannot lift an excluded ancestor

- **WHEN** one rule names `build/` and a later rule re-admits `!build/lib/`
- **THEN** `build/lib` stays out of reach, as in git

#### Scenario: A content spelling that spares the directory allows re-admission

- **WHEN** a rule names `build/*` and a later rule in the same file re-admits `!build/lib/`
- **THEN** `build/lib` is accessible, because `build/*` never matched the directory `build`

#### Scenario: A destination tree about to be created is judged too

- **WHEN** a write or move targets a path whose parent directories do not exist yet
- **THEN** the ancestors' rules are applied before anything is created

#### Scenario: A rule file below an excluded directory is never read

- **WHEN** an excluded directory contains its own `.aiignore`
- **THEN** that file is neither read as a rule nor reachable as a file

#### Scenario: A code default excludes a directory's content too

- **WHEN** a directory's own name matches a code default entry and a file lies below it
- **THEN** that file is excluded like one below a rule-named directory, because both are judged
  with the entry kind being judged

### Requirement: The policy files are readable but never writable

`.aiignore` at any depth and every entry of the session project's `.ddr-acp-agent/` directory
SHALL be refused to `write_file`, `edit_file`, `delete_file` and both move directions, and SHALL
stay readable, listable and searchable - except that a project rule MAY hide the `.ddr-acp-agent/`
entries. A project rule SHALL NOT narrow `.aiignore` on the read axis; only an excluded ancestor
takes it out of reach with its tree. The dedicated run-configuration tools SHALL keep working.

#### Scenario: A write to a policy file is refused

- **WHEN** `write_file`, `edit_file`, `delete_file` or a move targets a policy file
- **THEN** the call fails naming the deciding rule

#### Scenario: A policy file is readable

- **WHEN** `read_file` names `.aiignore` or an entry of `.ddr-acp-agent/`
- **THEN** the content is returned

#### Scenario: A policy file is visible to lists and searches

- **WHEN** `list_dir`, `glob` or `grep` reaches a policy file
- **THEN** it appears in the result

#### Scenario: A rule cannot hide or refuse .aiignore

- **WHEN** a project rule names `.aiignore`
- **THEN** the rule file stays readable, so a refusal and a broken line can be quoted back

#### Scenario: A rule may hide the run-configuration file

- **WHEN** a project rule hides `.ddr-acp-agent/run.json` from the generic tools
- **THEN** the file is omitted from listings and searches, while the dedicated run-configuration
  tools still read and write it

#### Scenario: Any entry of the policy directory is protected

- **WHEN** a write, delete or move targets any entry of `.ddr-acp-agent/`, including a name the
  agent does not read
- **THEN** the call is refused, because the whole directory is the policy namespace

#### Scenario: A policy directory outside the session project is not a policy file

- **WHEN** a trusted tier or a project subdirectory holds `.ddr-acp-agent/config.json`
- **THEN** the code floor does not refuse writing it, because only the session project's own policy
  directory is a boundary

### Requirement: A search root inside an excluded tree is refused

`list_dir`, `glob` and `grep` SHALL refuse an excluded search root with the direct-target refusal
instead of walking it; `grep`'s root SHALL be judged as both a file and a directory, the directory
first, because its kind is unknown before the probe. A root whose real location differs from its
named path SHALL be judged in both spellings, withholding what either excludes while reported paths
keep the named spelling. A directory holding only excluded children SHALL stay listable and
searchable.

#### Scenario: An excluded directory named as root is refused

- **WHEN** `list_dir`, `glob` or `grep` names an excluded directory as `path`
- **THEN** the call fails naming the deciding rule instead of returning an empty result

#### Scenario: A single excluded file named as grep's path is refused

- **WHEN** `grep` names a file inside an excluded tree
- **THEN** the call fails naming the deciding rule

#### Scenario: A symlinked root is judged in both spellings

- **WHEN** a root resolves into a trusted tier and a rule there excludes a child of its target
- **THEN** that child is excluded from the result, while the reported paths keep the named spelling

#### Scenario: grep's root is judged as both entry kinds

- **WHEN** `grep` names a path matched only by a directory rule such as `build/`, and the path is
  in fact a file
- **THEN** the call fails with the exclusion, because the root's kind is unknown before the
  usability probe

#### Scenario: A root with only excluded children keeps working

- **WHEN** a directory is not excluded but its content is
- **THEN** the call runs: a search prunes and counts the children, and a listing shows its visible entries

### Requirement: The coded env secret spares dev and test overrides

The code floor SHALL exclude every `.env*.local` path on the read and write axes except
`.env.dev.local` and `.env.test.local`, which SHALL be ordinary paths unless a project rule
excludes them. This floor decision SHALL precede any project rule.

#### Scenario: Production and default env overrides are coded secrets

- **WHEN** `.env.local` or `.env.prod.local` is named, at any depth
- **THEN** the read and write are refused by the code floor, even when a project rule re-admits it

#### Scenario: Dev and test overrides are reachable

- **WHEN** `.env.dev.local` or `.env.test.local` is named and no project rule excludes it
- **THEN** the read and write succeed

#### Scenario: Other environment overrides stay excluded

- **WHEN** `.env.staging.local` or `.env.development.local` is named
- **THEN** it is refused, because only `.env.dev.local` and `.env.test.local` are spared

#### Scenario: A project rule may exclude a dev or test override

- **WHEN** a project rule names `.env.dev.local`
- **THEN** the read and write are refused, now decided by that rule
