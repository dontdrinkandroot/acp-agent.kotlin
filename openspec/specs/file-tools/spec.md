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
entries matching an exclusion rule; `grep` SHALL search no excluded file. `grep` SHALL cap
matches at 500 while collecting, truncate each matched line at 500 characters and append the
note defined by "A search result says what it withholds".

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
is approved, and `.git` content SHALL still be caught by the symlink scan and the recursive
delete. Beyond these two only a directory matched by a negative pattern SHALL be skipped: no
ignore file SHALL act as a rule, no built-in directory name SHALL cause a skip, and hidden files
SHALL be visited.

#### Scenario: A symlink inside the tree is not followed
- **WHEN** the walked directory contains a symlink to outside the project
- **THEN** the walk does not descend into or read through it

#### Scenario: .git is not searched
- **WHEN** `grep` walks a project with a `.git` directory
- **THEN** no match is reported from inside `.git`

#### Scenario: A named root may be a symlink
- **WHEN** the search root itself is a symlink into an approved directory
- **THEN** the search follows the named root

#### Scenario: An ignore file hides nothing
- **WHEN** a `.gitignore` lists `build/` and a matching file lies below `build/`
- **THEN** that file is searched, because no ignore file is consulted

#### Scenario: An ignore file is itself visible
- **WHEN** the pattern occurs only inside `.gitignore`
- **THEN** the match is reported, because the file is searchable, just not a rule source

#### Scenario: A vendored directory is entered
- **WHEN** a matching file lies below `vendor/` and no pattern negates it
- **THEN** that file is searched, because no directory name is suppressed

#### Scenario: A hidden file is visited
- **WHEN** `glob` lists a directory whose only file is `.a.txt`, with the pattern `*`
- **THEN** `.a.txt` is listed, because hidden files are visited like any other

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
A file matching an exclusion rule SHALL be refused to `read_file`, `edit_file`,
`write_file` and `delete_file` before any I/O, and SHALL be refused as source and as
destination of `move_file` and `move_directory`. The refusal SHALL name the matched rule. A rule
SHALL be a positive pattern of the shared grammar: one whose branch negates SHALL be refused when
the policy is loaded.

#### Scenario: A direct read is refused
- **WHEN** `read_file` names an excluded file
- **THEN** the call fails naming the rule, without reading or asking for permission

#### Scenario: A move is refused in both directions
- **WHEN** an excluded file is moved onto another name, or another file is moved onto it
- **THEN** both calls fail

#### Scenario: A symlink to an excluded file is refused
- **WHEN** an alias link resolves to an excluded file
- **THEN** the direct read is refused

#### Scenario: The tree evidence omits excluded content
- **WHEN** a deleted directory contains an excluded file
- **THEN** the delete proceeds but that file's content is not reported, and the count note states the gap

#### Scenario: A negated exclusion rule is refused at load
- **WHEN** the exclusion policy is built from a rule such as `!vendor/**`
- **THEN** loading fails naming the rule instead of denying everything but `vendor`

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
the anchor - the search root, or the session cwd for an exclusion rule - so only that candidate is
tested.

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
stray `}` or a blank pattern. The root SHALL be validated first, then `grep`'s regex, then the
pattern; an exactly empty `glob` filter means no filter, an exactly empty `glob` pattern is blank,
and a single-file path ignores the filter without parsing it. `grep`'s `pattern` stays a regex.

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

### Requirement: A search result says what it withholds
`grep` and `glob` SHALL append one note naming what the result withholds. An empty result always
carries it: files considered (even `0`), then every non-zero counter in this order - rejected by
the pattern, directories pruned by the pattern, searched, binary, unreadable, excluded, entries in
`.git`, symlinks, directories not entered. A `grep` result with matches carries only the withheld
part (binary, unreadable, excluded, a reached match cap); a non-empty `glob` listing carries none.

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
