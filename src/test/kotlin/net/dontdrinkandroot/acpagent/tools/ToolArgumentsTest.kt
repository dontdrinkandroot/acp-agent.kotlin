package net.dontdrinkandroot.acpagent.tools

import kotlinx.serialization.json.*
import kotlin.test.*

class ToolArgumentsTest {

    @Test
    fun `optionalBoolean reads absent, false and true`() {
        assertNull(buildJsonObject { }.optionalBoolean("flag"))
        assertEquals(false, buildJsonObject { put("flag", false) }.optionalBoolean("flag"))
        assertEquals(true, buildJsonObject { put("flag", true) }.optionalBoolean("flag"))
    }

    @Test
    fun `optionalBoolean rejects explicit null and non-booleans`() {
        val invalid = listOf<JsonElement>(
            JsonNull,
            JsonPrimitive("true"),
            JsonPrimitive("false"),
            JsonPrimitive(1),
            buildJsonObject { },
            buildJsonArray { },
        )
        for (value in invalid) {
            val e = assertFailsWith<InvalidToolArguments> {
                buildJsonObject { put("flag", value) }.optionalBoolean("flag")
            }
            assertTrue(e.message.contains("'flag'"), e.message)
            if (value is JsonNull) {
                assertEquals("'flag' must not be null", e.message)
            } else {
                assertEquals("'flag' must be a boolean", e.message)
            }
        }
    }
}
