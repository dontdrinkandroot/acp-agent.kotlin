package net.dontdrinkandroot.acpagent.tools

/**
 * The one file-selection glob grammar shared by `grep`'s `glob` filter,
 * `glob`'s `pattern` and the exclusion rules (issue #88): one parser, one
 * matcher, one set of errors. The grammar is stated once (here and in the
 * `file-tools` spec) and quoted by both tool descriptions, because the drift
 * between two independently maintained matchers is what created the issue.
 *
 * A pattern is a set of branches: `{a,b}` groups alternate (and nest), each
 * branch is a literal-with-wildcards string. Branches are positive unless they
 * start with `!`; a file is selected when some positive branch matches and no
 * negative branch does, and a pattern of only negations selects everything
 * else. A `!` that is not at a branch start is a literal character.
 *
 * Matching is against an ordered candidate list whose first element is the
 * anchor (the search-root path, or the cwd path for an exclusion rule). A
 * leading `/` pins a branch to that anchor - it tests no other candidate and
 * does not turn the branch into a bare one. A branch without `/` is bare and
 * tests the basename, i.e. it reaches every depth.
 *
 * A trailing `/` is rewritten to a trailing double-star suffix before bare-ness
 * is decided, so `src/` selects the content of `src` (rooted) while `src` stays
 * bare. `**` is an operator only as a whole path segment: `**` followed by a
 * slash crosses zero or more directories, a trailing double-star suffix selects
 * everything below, a lone `**` every file; every other maximal run of `*`
 * matches like a single `*` (git's rule, not rg's error). Matching is
 * case-sensitive.
 *
 * Unsupported syntax is a loud error naming the pattern and the problem,
 * never a literal and never an empty match: an opening `[`, a backslash
 * escape, a comma outside braces, an unclosed `{`, a stray `}` or an empty
 * alternative. The loudness is deliberate: a pattern that matches too much
 * costs a line of context, a pattern that silently matches nothing costs a
 * round trip.
 */

/** Which kind of entry a branch is tested against. */
internal enum class GlobEntryKind { FILE, DIRECTORY }

/**
 * What one rule line decides for a path - the exclusion counterpart of
 * [GlobPattern.selects], which only answers "is a file selected".
 */
internal enum class RuleVerdict {
    /** A positive branch matches and no negative branch does: the rule names the path. */
    NAMED,

    /** A rule of only negations matches: it re-admits the path. */
    RE_ADMITTED,

    /** The rule does not decide the path. */
    NONE,
}

/**
 * A file-selection pattern that could not be parsed. Names the pattern and the
 * problem so a tool result can explain the failure instead of reporting an
 * empty result that looks like a genuine miss.
 */
internal class GlobSyntaxException(pattern: String, problem: String) :
    IllegalArgumentException("Invalid file-selection pattern '$pattern': $problem")

/**
 * A parsed file-selection pattern.
 */
internal class GlobPattern private constructor(branches: List<GlobBranch>) {

    // Split once: the walk tests every visited file, and the two kinds of branch
    // are asked about separately on every call.
    private val positive = branches.filterNot { it.negated }
    private val negative = branches.filter { it.negated }

    /** True when any branch negates; a rule of only negations re-admits a matching path. */
    val negates: Boolean = negative.isNotEmpty()

    /**
     * Whether a file identified by its [candidates] and its [basename] is
     * selected: some positive branch matches and no negative branch does.
     */
    fun selects(candidates: List<String>, basename: String): Boolean {
        if (positive.isNotEmpty() && positive.none { it.matches(candidates, basename, GlobEntryKind.FILE) }) {
            return false
        }
        return negative.none { it.matches(candidates, basename, GlobEntryKind.FILE) }
    }

    /**
     * Whether a directory entry is pruned by a negative branch. Tested against
     * the same candidates as a file; the trailing double-star suffix also matches
     * the directory entry itself, so the slash spelling of a negated directory
     * costs the walk nothing.
     */
    fun prunesDirectory(candidates: List<String>, basename: String): Boolean =
        negative.any { it.matches(candidates, basename, GlobEntryKind.DIRECTORY) }

    /**
     * The exclusion verdict of this rule line for a path of [kind]: [RuleVerdict.NAMED]
     * when a positive branch matches and no negative branch does,
     * [RuleVerdict.RE_ADMITTED] for a rule of only negations that matches, and
     * [RuleVerdict.NONE] otherwise. A mixed line keeps the grammar's meaning,
     * so its negative branches cancel its own positive ones - a cancelled match
     * neither names nor re-admits.
     */
    fun verdict(candidates: List<String>, basename: String, kind: GlobEntryKind): RuleVerdict = when {
        positive.isEmpty() ->
            if (negative.any { it.matches(candidates, basename, kind) }) RuleVerdict.RE_ADMITTED else RuleVerdict.NONE

        positive.none { it.matches(candidates, basename, kind) } -> RuleVerdict.NONE
        negative.any { it.matches(candidates, basename, kind) } -> RuleVerdict.NONE
        else -> RuleVerdict.NAMED
    }

    /** [verdict] for a path relative to the rule file's directory. */
    fun verdict(relativePath: String, kind: GlobEntryKind): RuleVerdict =
        verdict(listOf(relativePath), relativePath.substringAfterLast('/'), kind)

    companion object {

        /** Parses [pattern], failing loudly on unsupported syntax. */
        fun parse(pattern: String): GlobPattern {
            if (pattern.isBlank()) throw GlobSyntaxException(pattern, "the pattern is blank")
            pattern.forEach { char ->
                when (char) {
                    '\\' -> throw GlobSyntaxException(pattern, "backslash escapes are not supported")
                    '[' -> throw GlobSyntaxException(pattern, "character classes like [abc] are not supported")
                }
            }
            return GlobPattern(expand(pattern).map { branch(pattern, it) })
        }

        private fun branch(pattern: String, expanded: String): GlobBranch {
            val negated = expanded.startsWith('!')
            val withoutNegation = if (negated) expanded.substring(1) else expanded
            val anchored = withoutNegation.startsWith('/')
            val text = normalizeTrailingSlash(if (anchored) withoutNegation.substring(1) else withoutNegation)
            if (text.isEmpty()) throw GlobSyntaxException(pattern, "the pattern is blank")
            return GlobBranch(text, negated, anchored)
        }

        /**
         * A trailing `/` names a directory, i.e. its content: `src/` is the
         * double-star form of `src`. The rewrite (not dropping the slash) keeps
         * `src/` rooted while `src` stays bare, and it never stacks a second
         * double-star: only a whole `**` segment is left alone, so a trailing
         * slash after a longer star run still names the content instead of
         * silently narrowing to that segment.
         */
        private fun normalizeTrailingSlash(branch: String): String {
            if (!branch.endsWith('/')) return branch
            val trimmed = branch.trimEnd('/')
            return if (endsWithDoubleStarSegment(trimmed)) trimmed else trimmed + '/' + DOUBLE_STAR
        }

        /** True when the last path segment is the `**` operator, not a longer star run like `***`. */
        private fun endsWithDoubleStarSegment(branch: String): Boolean =
            branch == DOUBLE_STAR || branch.endsWith("/$DOUBLE_STAR")

        /** Expands every `{a,b}` group (nested included) into its branches. */
        private fun expand(pattern: String): List<String> =
            pieces(pattern).fold(listOf("")) { expansions, piece ->
                when (piece) {
                    is Piece.Literal -> expansions.map { it + piece.text }
                    is Piece.Group -> expansions.flatMap { prefix ->
                        piece.branches.flatMap { branch -> expand(branch).map { prefix + it } }
                    }
                }
            }

        private fun pieces(pattern: String): List<Piece> {
            val result = mutableListOf<Piece>()
            val literal = StringBuilder()
            var index = 0
            while (index < pattern.length) {
                when (val char = pattern[index]) {
                    '{' -> {
                        if (literal.isNotEmpty()) {
                            result += Piece.Literal(literal.toString())
                            literal.setLength(0)
                        }
                        val group = group(pattern, index)
                        result += Piece.Group(group.branches)
                        index = group.next
                    }

                    ',' -> throw GlobSyntaxException(
                        pattern,
                        "a comma outside braces is not supported; use {a,b} to alternate",
                    )

                    '}' -> throw GlobSyntaxException(pattern, "a stray } without an opening {")

                    else -> {
                        literal.append(char)
                        index++
                    }
                }
            }
            if (literal.isNotEmpty()) result += Piece.Literal(literal.toString())
            return result
        }

        private fun group(pattern: String, open: Int): GroupResult {
            val branches = mutableListOf<String>()
            val current = StringBuilder()
            var depth = 0
            var index = open + 1
            while (index < pattern.length) {
                when (val char = pattern[index]) {
                    '{' -> {
                        depth++
                        current.append(char)
                    }

                    '}' -> {
                        if (depth == 0) {
                            branches += current.toString()
                            if (branches.any { it.isEmpty() }) {
                                throw GlobSyntaxException(pattern, "an empty alternative inside {…}")
                            }
                            return GroupResult(branches, index + 1)
                        }
                        depth--
                        current.append(char)
                    }

                    ',' -> if (depth == 0) {
                        branches += current.toString()
                        current.setLength(0)
                    } else {
                        current.append(char)
                    }

                    else -> current.append(char)
                }
                index++
            }
            throw GlobSyntaxException(pattern, "an unclosed { group")
        }

        private sealed interface Piece {
            class Literal(val text: String) : Piece
            class Group(val branches: List<String>) : Piece
        }

        /** The branches of one `{…}` group and the index just past its closing `}`. */
        private class GroupResult(val branches: List<String>, val next: Int)
    }
}

/**
 * One expanded branch: the match text, whether it negates and whether a leading
 * `/` pins it to the anchor.
 */
private class GlobBranch(
    val text: String,
    val negated: Boolean,
    val anchored: Boolean,
) {

    /** A branch without `/` matches the basename, i.e. at any depth. */
    private val bare = '/' !in text
    private val compiled = compile(text)

    /**
     * Whether the branch matches. A leading `/` pins the test to the anchor
     * (the first candidate); a bare branch tests the basename; everything else
     * tests every candidate. Only a directory test may match the entry itself
     * through a trailing double-star suffix.
     */
    fun matches(candidates: List<String>, basename: String, kind: GlobEntryKind): Boolean {
        val targets = when {
            anchored -> candidates.take(1)
            bare -> listOf(basename)
            else -> candidates
        }
        return targets.any { target ->
            compiled.regex.matches(target) || matchesDirectoryEntry(target, kind)
        }
    }

    /** A trailing double-star suffix also names the directory entry itself, not just its content. */
    private fun matchesDirectoryEntry(target: String, kind: GlobEntryKind): Boolean =
        kind == GlobEntryKind.DIRECTORY && compiled.matchesDirectoryItself && compiled.regex.matches("$target/")
}

/** A compiled branch: its regex and whether a trailing double-star suffix also names the directory itself. */
private class CompiledGlob(val regex: Regex, val matchesDirectoryItself: Boolean)

private fun compile(text: String): CompiledGlob {
    val regex = StringBuilder("^")
    var matchesDirectoryItself = false
    var index = 0
    while (index < text.length) {
        when (val char = text[index]) {
            '*' -> {
                val run = starRun(text, index)
                val afterRun = index + run
                val atSegmentStart = index == 0 || text[index - 1] == '/'
                when {
                    // `**/` at a segment start crosses zero or more directories.
                    run == 2 && atSegmentStart && text.getOrNull(afterRun) == '/' -> {
                        regex.append("(?:.*/)?")
                        index = afterRun + 1
                    }

                    // A trailing `/**` (or a lone `**`) selects everything below.
                    run == 2 && atSegmentStart && afterRun == text.length -> {
                        if (index > 0) matchesDirectoryItself = true
                        regex.append(".*")
                        index = afterRun
                    }

                    // Every other maximal run of `*` matches like a single `*`.
                    else -> {
                        regex.append("[^/]*")
                        index = afterRun
                    }
                }
            }

            '?' -> {
                regex.append("[^/]")
                index++
            }

            else -> {
                regex.appendLiteral(char)
                index++
            }
        }
    }
    return CompiledGlob(Regex(regex.append('$').toString()), matchesDirectoryItself)
}

private fun starRun(text: String, from: Int): Int {
    var end = from
    while (end < text.length && text[end] == '*') end++
    return end - from
}

/** The regex metacharacters a literal character in a glob must be escaped for. */
private const val REGEX_METACHARACTERS = ".()[]{}^$+|\\"

private fun StringBuilder.appendLiteral(char: Char) {
    if (char in REGEX_METACHARACTERS) append('\\')
    append(char)
}

private const val DOUBLE_STAR = "**"

/**
 * The grammar phrasing both tool descriptions quote, so the filter and the
 * pattern cannot drift apart again.
 */
internal const val FILE_SELECTION_GRAMMAR =
    "Shared glob grammar (also glob's pattern): '?' matches one character, '*' within a path segment, " +
        "'**/' crosses directories, a trailing '/**' selects everything below, '{a,b}' alternates, a " +
        "leading '/' pins to the search root, a leading '!' excludes (it always negates), a trailing '/' " +
        "means the directory's content. Case-sensitive; '*' also matches a leading dot; character " +
        "classes and backslash escapes are refused."

/**
 * The note shape both descriptions quote, so a missing counter on a hit reads
 * as announced behaviour instead of an omission.
 */
internal const val SEARCH_NOTE_HINT =
    "An empty result always ends with a '...(...)' note naming what the walk did; a result with matches " +
            "carries it only when the tool withheld something (binary or unreadable files, excluded " +
            "directories or files, a reached match cap)."
