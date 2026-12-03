package net.dontdrinkandroot.acpagent.spec

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

private const val SCENARIO_HEADING = "#### Scenario:"
private const val REQUIREMENT_HEADING = "### Requirement:"
private const val UNPINNED_MARKER = "**Unpinned**"
private const val PIN_LINE_MARKER = "**Pinned by**"

/**
 * Phrases that turn "no test pins this" into a deliberate statement. A scenario may only be
 * marked unpinned behind one of them, so silence can never be mistaken for coverage. Each names
 * the reason: `upstream SDK` is behavior the SDK owns, `manual validation only` needs an
 * environment or a live check, `judgement` rests on a human decision.
 */
private val unpinnablePhrases = listOf("manual validation only", "upstream SDK", "judgement")

private val specsRoot: Path = Path.of("openspec", "specs")
private val compiledTestClassesRoot: Path = Path.of("build", "classes", "kotlin", "test")
private val coverageReport: Path = Path.of("build", "reports", "spec-coverage.md")

/** One parsed capability spec: its requirements. */
private data class CapabilitySpec(val name: String, val requirements: List<Requirement>)

private data class Requirement(val name: String, val scenarios: List<Scenario>) {

    /**
     * A requirement no test holds may rest on an explanation instead - but then on one for every
     * scenario, so a requirement can never look covered because a single scenario said why it is
     * not.
     */
    val restsOnExplanation: Boolean = scenarios.isNotEmpty() && scenarios.all { it.isExplicitlyUnpinnable }
}

private data class Scenario(val location: String, val name: String, val unpinnedLine: String?) {

    val isExplicitlyUnpinnable: Boolean
        get() = unpinnedLine != null && unpinnablePhrases.any(unpinnedLine::contains)
}

/** A class-level `@Pins` declaration: the pin index. */
private data class AnnotationPin(val className: String, val capability: String, val requirement: String) {
    override fun toString(): String = "$className -> $capability: $requirement"
}

/**
 * Keeps the pin index of the spec corpus honest: every requirement is pinned by a test class or
 * explains why it cannot be, and every pin resolves.
 *
 * The pin lives in the suite alone - a test class carries
 * `@Pins("<capability>", "<requirement>")` and the spec names no test. That is deliberate: a spec
 * line cannot notice a renamed or deleted test class, while the annotation is checked against the
 * compiled suite on every run.
 *
 * A requirement no test can hold says why instead: every one of its scenarios carries a
 * `- **Unpinned**` line behind a known reason. The gate is that a pin *resolves*, never that the
 * test asserts the scenario - a pin is a claim about intent, and how strongly the test holds it
 * stays a review question. The value is in the other direction: a stale claim fails the build
 * instead of surviving in the source of truth.
 */
class SpecPinsTest {

    @Test
    fun `the corpus is found and non-empty`() {
        assertTrue(
            Files.isDirectory(specsRoot),
            "Spec corpus not found at ${specsRoot.toAbsolutePath()} - the gate would pass vacuously",
        )
        assertTrue(
            capabilities().sumOf { it.requirements.size } > 0,
            "No requirements parsed from $specsRoot - did the heading format change?",
        )
    }

    @Test
    fun `every annotation names an existing requirement`() {
        val requirements = capabilities().flatMap { spec -> spec.requirements.map { spec.name to it.name } }.toSet()
        val dangling = annotationPins().filterNot { (it.capability to it.requirement) in requirements }
        assertTrue(
            dangling.isEmpty(),
            "@Pins naming a requirement the corpus does not have:\n" + dangling.joinToString("\n") { "  $it" },
        )
    }

    @Test
    fun `every requirement is pinned by a test class or explains why not`() {
        val pins = annotationPins()
        val unpinned = capabilities().flatMap { spec ->
            spec.requirements
                .filterNot { requirement ->
                    val claimed = pins.any { it.capability == spec.name && it.requirement == requirement.name }
                    claimed || requirement.restsOnExplanation
                }
                .map { "${spec.name}: ${it.name}" }
        }
        assertTrue(unpinned.isEmpty(), "Requirements without a pinning test:\n" + unpinned.joinToString("\n") { "  $it" })
    }

    @Test
    fun `every unpinned statement names a reason`() {
        val withoutReason = capabilities().flatMap { spec ->
            spec.requirements.flatMap { requirement ->
                requirement.scenarios
                    .filter { it.unpinnedLine != null && !it.isExplicitlyUnpinnable }
                    .map { "  ${it.location} - ${it.name}: ${it.unpinnedLine}" }
            }
        }
        assertTrue(
            withoutReason.isEmpty(),
            "Unpinned statements without a known reason (${unpinnablePhrases.joinToString(", ")}):\n" +
                withoutReason.joinToString("\n"),
        )
    }

    @Test
    fun `no spec carries a pin line`() {
        val pinLines = specFiles().flatMap { specFile ->
            Files.readAllLines(specFile.toPath()).withIndex()
                .filter { (_, line) -> line.contains(PIN_LINE_MARKER) }
                .map { (index, line) ->
                    "  ${specsRoot.relativize(specFile.toPath())}:${index + 1} - $line"
                }
        }
        assertTrue(
            pinLines.isEmpty(),
            "A `- **Pinned by**` line names its test in the spec, where nothing checks it. Put the " +
                "pin on an `@Pins` annotation on the test class instead, and let a scenario no test " +
                "can hold say why in a `- **Unpinned**` line:\n" + pinLines.joinToString("\n"),
        )
    }

    @Test
    fun `every pinned class runs at least one test`() {
        val compiled = compiledTestClasses()
        val named = annotationPins().map { it.className }.distinct()
        val withoutTests = named
            .mapNotNull { className -> compiled[className]?.takeUnless { hasTestMethods(load(it)) }?.let { className } }
        assertTrue(
            withoutTests.isEmpty(),
            "Pins naming a class that runs no test (abstract base, helper):\n" +
                withoutTests.joinToString("\n") { "  $it" },
        )
    }

    @Test
    fun `the pin index is written for reading`() {
        val pins = annotationPins()
        val unpinnedRequirements = mutableListOf<String>()
        val report = buildString {
            appendLine("# Spec coverage")
            appendLine()
            appendLine("Derived from `@Pins` annotations on the test classes. A pin says a class is")
            appendLine("*about* a requirement - never that its assertions prove every scenario.")
            appendLine("A requirement no test holds rests on an explanation instead: its scenarios")
            appendLine("carry a `- **Unpinned**` line naming the reason.")
            appendLine()
            capabilities().forEach { spec ->
                appendLine("## ${spec.name}")
                appendLine()
                spec.requirements.forEach { requirement ->
                    val classes = pins
                        .filter { it.capability == spec.name && it.requirement == requirement.name }
                        .map { it.className }
                        .sorted()
                    appendLine("- ${requirement.name}")
                    if (classes.isEmpty()) {
                        appendLine("  - no test class pins this")
                        unpinnedRequirements += "${spec.name}: ${requirement.name}"
                    } else {
                        appendLine("  - " + classes.joinToString(", "))
                    }
                }
                appendLine()
            }
            appendLine("## Statements without a test")
            appendLine()
            if (unpinnedRequirements.isEmpty()) {
                appendLine("None.")
            } else {
                unpinnedRequirements.forEach { appendLine("- $it") }
            }
        }
        Files.createDirectories(coverageReport.parent)
        Files.writeString(coverageReport, report)
        assertTrue(Files.size(coverageReport) > 0, "Coverage report not written")
    }

    private fun specFiles(): List<File> =
        specsRoot.toFile().listFiles { file -> file.isDirectory }
            ?.map { it.resolve("spec.md") }
            ?.filter { it.isFile }
            ?.sortedBy { it.parentFile.name }
            .orEmpty()

    private fun capabilities(): List<CapabilitySpec> =
        specFiles().map { parseSpec(it.parentFile.name, it.toPath()) }

    private fun parseSpec(capability: String, specFile: Path): CapabilitySpec {
        val lines = Files.readAllLines(specFile)
        val requirements = mutableListOf<Requirement>()
        var requirement: String? = null
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            if (line.startsWith(REQUIREMENT_HEADING)) {
                requirement = line.removePrefix(REQUIREMENT_HEADING).trim()
                requirements += Requirement(requirement, emptyList())
                index++
                continue
            }
            if (!line.startsWith(SCENARIO_HEADING) || requirement == null) {
                index++
                continue
            }
            val blockEnd = (index + 1..lines.lastIndex).firstOrNull { lines[it].startsWith("#") } ?: lines.size
            val unpinnedLine = lines.subList(index + 1, blockEnd).firstOrNull { it.contains(UNPINNED_MARKER) }
            val current = requirements.removeLast()
            requirements += current.copy(
                scenarios = current.scenarios + Scenario(
                    location = "$capability/spec.md:${index + 1}",
                    name = line.removePrefix(SCENARIO_HEADING).trim(),
                    unpinnedLine = unpinnedLine,
                ),
            )
            index = blockEnd
        }
        return CapabilitySpec(capability, requirements)
    }

    private fun annotationPins(): List<AnnotationPin> =
        compiledTestClasses().values.flatMap { fullyQualifiedName ->
            val type = load(fullyQualifiedName)
            type.getAnnotationsByType(Pins::class.java)
                .map { AnnotationPin(type.simpleName, it.capability, it.requirement) }
        }

    /**
     * Simple class name to fully qualified name, so a pin can be inspected without its package.
     * Two classes sharing a simple name would make every pin naming it ambiguous - the very
     * ambiguity this gate exists to prevent - so it fails instead of keeping one of them.
     */
    private fun compiledTestClasses(): Map<String, String> {
        if (!Files.isDirectory(compiledTestClassesRoot)) {
            fail(
                "Compiled test classes not found at ${compiledTestClassesRoot.toAbsolutePath()} - " +
                    "run the gate via the test task",
            )
        }
        val qualifiedNames = compiledTestClassesRoot.toFile()
            .walkTopDown()
            .filter { it.isFile && it.extension == "class" && !it.name.contains('$') }
            .map { file ->
                compiledTestClassesRoot.relativize(file.toPath()).toString()
                    .removeSuffix(".class")
                    .replace('/', '.')
            }
            .toList()
        val bySimpleName = qualifiedNames.groupBy { it.substringAfterLast('.') }
        val ambiguous = bySimpleName.filterValues { it.size > 1 }.keys
        assertTrue(
            ambiguous.isEmpty(),
            "Test classes share a simple name, so a pin naming one would be ambiguous:\n" +
                ambiguous.sorted().joinToString("\n") { "  $it" },
        )
        return bySimpleName.mapValues { (_, names) -> names.single() }
    }

    private fun load(fullyQualifiedName: String): Class<*> =
        runCatching { Class.forName(fullyQualifiedName, false, javaClass.classLoader) }
            .getOrElse { fail("Cannot inspect $fullyQualifiedName: ${it.message}") }

    /** Any test-framework annotation named `Test`, so the rule survives a JUnit/TestNG switch. */
    private fun hasTestMethods(type: Class<*>): Boolean =
        type.methods.any { method -> method.annotations.any { it.annotationClass.simpleName == "Test" } }
}
