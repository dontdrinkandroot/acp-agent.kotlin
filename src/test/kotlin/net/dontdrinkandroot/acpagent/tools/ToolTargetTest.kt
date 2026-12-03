package net.dontdrinkandroot.acpagent.tools

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Pins the shared path-tool target resolution seam: the argument decoding,
 * the absolutization against the session cwd and the file-access exclusion
 * refusal, with the exact error texts the per-tool tests assert.
 */
@Pins("permissions", "Every target must lie inside the cwd to run without asking")
class ToolTargetTest {

    private val cwd = tmpDir()

    private fun resolved(target: ToolTarget): String {
        assertTrue(target is ToolTarget.Resolved, "expected a resolved target, was: $target")
        return target.path
    }

    private fun rejected(target: ToolTarget): ToolResult {
        assertTrue(target is ToolTarget.Rejected, "expected a rejected target, was: $target")
        return target.error
    }

    @Test
    fun `required argument is resolved against the session cwd`() {
        val arguments = buildJsonObject { put("path", JsonPrimitive("sub/file.txt")) }
        val target = resolveToolTarget(testContext(cwd), arguments)
        assertEquals("$cwd/sub/file.txt", resolved(target))
    }

    @Test
    fun `absolute arguments are normalized and kept`() {
        val arguments = buildJsonObject { put("path", JsonPrimitive("$cwd/a/../file.txt")) }
        val target = resolveToolTarget(testContext(cwd), arguments)
        assertEquals("$cwd/file.txt", resolved(target))
    }

    /** The decode failure the tool boundary turns into the plain error result. */
    private fun decodeFailure(arguments: JsonObject, argName: String = "path"): String =
        assertFailsWith<InvalidToolArguments> { resolveToolTarget(testContext(cwd), arguments, argName) }.message

    @Test
    fun `missing argument is rejected with the shared arg error`() {
        assertEquals("Missing 'path'", decodeFailure(buildJsonObject { }))
    }

    @Test
    fun `explicit null argument is rejected`() {
        assertEquals("'path' must not be null", decodeFailure(buildJsonObject { put("path", JsonNull) }))
    }

    @Test
    fun `non-primitive argument is rejected`() {
        val arguments = buildJsonObject { put("path", buildJsonArray { add(JsonPrimitive(1)) }) }
        assertEquals("'path' must be a string", decodeFailure(arguments))
    }

    @Test
    fun `primitive arguments coerce to their content like stringArg does`() {
        // Pinned deliberately: stringArg accepts any non-null primitive and
        // reads its content, so a numeric path argument resolves as the
        // literal string. Stricter typing must change this pin on purpose.
        val arguments = buildJsonObject { put("path", JsonPrimitive(42)) }
        assertEquals("$cwd/42", resolved(resolveToolTarget(testContext(cwd), arguments)))
    }

    @Test
    fun `named arguments use their own name in the error texts`() {
        assertEquals("Missing 'source'", decodeFailure(buildJsonObject { }, "source"))
        val arguments = buildJsonObject {
            put("source", JsonPrimitive("src.txt"))
            put("destination", JsonNull)
        }
        assertEquals("'destination' must not be null", decodeFailure(arguments, "destination"))
    }

    @Test
    fun `an excluded target is rejected with the exclusion error`() {
        val arguments = buildJsonObject { put("path", JsonPrimitive(".env.local")) }
        val error = rejected(resolveToolTarget(testContext(cwd), arguments))
        assertTrue(error.isError)
        assertTrue(error.text.contains("excluded from tool access"), error.text)
        assertTrue(error.text.contains("exclusion rule '.env*.local'"), error.text)
    }

    @Test
    fun `the raw path variant resolves and refuses like the argument variant`() {
        assertEquals("$cwd/file.txt", resolved(resolveToolTarget(testContext(cwd), "file.txt")))
        // The seam takes the access axis: the policy file is readable now, so
        // the refusal is the write axis' business.
        val error = rejected(resolveToolTarget(testContext(cwd), ".ai/run.json", AccessAxis.WRITE))
        assertTrue(error.text.contains("exclusion rule '.ai/run.json'"), error.text)
        assertEquals("$cwd/.ai/run.json", resolved(resolveToolTarget(testContext(cwd), ".ai/run.json")))
    }
}
