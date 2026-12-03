package net.dontdrinkandroot.acpagent.config

/**
 * The effective AGENTS.md budget: a line count and a size in KiB, each compared
 * independently by `check_agents_md_budget`. Both are always measured - a line
 * limit catches an unstructured wall of bullets, a byte limit a low line count
 * with very long lines - so there is deliberately no off switch; muting a metric
 * means setting a value it never reaches.
 *
 * Defaults live on the type so the layering is one fold
 * ([overriddenBy]): defaults -> base `config.json` -> project overlay.
 */
public data class AgentsMdBudget(
    val lines: Int = DEFAULT_LINES,
    val kib: Int = DEFAULT_KIB,
) {
    /** The byte budget, derived so the rendered KiB value and the compared bytes cannot disagree. */
    public val bytes: Long
        get() = kib.toLong() * BYTES_PER_KIB

    /**
     * Folds an override group field by field over this budget: a present `lines`
     * or `kib` replaces that field, an absent one keeps the inherited value, and
     * an absent group changes nothing. Replacing the whole group instead would
     * let a project setting only `lines` silently drop an inherited `kib`.
     */
    public fun overriddenBy(override: ConfigFile.Tools.AgentsMdBudget?): AgentsMdBudget {
        if (override == null) return this
        return AgentsMdBudget(
            lines = override.lines ?: lines,
            kib = override.kib ?: kib,
        )
    }

    public companion object {
        public const val DEFAULT_LINES: Int = 500
        public const val DEFAULT_KIB: Int = 48

        private const val BYTES_PER_KIB = 1024L
    }
}
