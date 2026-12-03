package net.dontdrinkandroot.acpagent.spec

/**
 * Declares that this test class covers the named spec requirement - the sole author of the pin
 * index. The spec names no test; a requirement no test can hold says why in a `- **Unpinned**`
 * line instead.
 *
 * [SpecPinsTest] resolves the annotation against the corpus and the compiled suite, so a typo, a
 * renamed requirement or a requirement that lost its last pin fails the build instead of leaving
 * a stale claim in the spec corpus.
 *
 * A pin states intent, never strength: it says the class is *about* the requirement, not that
 * its assertions prove every scenario of it.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Repeatable
annotation class Pins(val capability: String, val requirement: String)
