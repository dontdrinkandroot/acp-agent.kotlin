package net.dontdrinkandroot.acpagent.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.spec.Pins
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Pins("air-extensions", "An Air client is recognised by its initialize declaration")
class AirExtensionsTest {

    /** A client `_meta` as `initialize` delivers it, with the given Air declaration. */
    private fun clientMeta(air: JsonObject?): JsonElement? =
        air?.let { buildJsonObject { put("jetbrains", buildJsonObject { put("air", it) }) } }

    private fun airDeclaration(
        version: JsonElement? = JsonPrimitive(1),
        capabilities: JsonElement? = null,
    ): JsonObject = buildJsonObject {
        if (version != null) put("version", version)
        if (capabilities != null) put("capabilities", capabilities)
    }

    @Test
    fun `an Air client is recognised by its initialize declaration`() {
        val client = assertNotNull(parseAirClient(clientMeta(airDeclaration())))

        assertTrue(client.capabilities.isEmpty())
    }

    @Test
    fun `the declared capabilities are read from the string array`() {
        val declaration = airDeclaration(
            capabilities = JsonArray(listOf(JsonPrimitive("loadReplayEnd"), JsonPrimitive("diffPatch"))),
        )

        val client = assertNotNull(parseAirClient(clientMeta(declaration)))

        assertTrue(client.declares("loadReplayEnd"))
        assertTrue(client.declares("diffPatch"))
        assertFalse(client.declares("sessionWriterGuard"))
    }

    @Test
    fun `an unknown capability name is ignored`() {
        val declaration = airDeclaration(
            capabilities = JsonArray(listOf(JsonPrimitive("somethingNew"), JsonPrimitive("loadReplayEnd"))),
        )

        val client = assertNotNull(parseAirClient(clientMeta(declaration)))

        assertTrue(client.declares("loadReplayEnd"))
        assertFalse(client.declares("sessionWriterGuard"))
    }

    @Test
    fun `a missing or non-array capabilities value declares none`() {
        val missing = assertNotNull(parseAirClient(clientMeta(airDeclaration())))
        val nonArray = assertNotNull(
            parseAirClient(clientMeta(airDeclaration(capabilities = JsonPrimitive("loadReplayEnd")))),
        )
        val withNonStrings = assertNotNull(
            parseAirClient(
                clientMeta(
                    airDeclaration(capabilities = JsonArray(listOf(JsonPrimitive(3), JsonNull, JsonPrimitive("loadReplayEnd")))),
                ),
            ),
        )

        assertTrue(missing.capabilities.isEmpty())
        assertTrue(nonArray.capabilities.isEmpty())
        assertEquals(setOf("loadReplayEnd"), withNonStrings.capabilities)
    }

    @Test
    fun `an integer version of at least 1 is accepted`() {
        assertEquals(AirClient(emptySet()), parseAirClient(clientMeta(airDeclaration(version = JsonPrimitive(1)))))
        assertEquals(AirClient(emptySet()), parseAirClient(clientMeta(airDeclaration(version = JsonPrimitive(2)))))
    }

    @Test
    fun `a missing or malformed version is not Air`() {
        val malformed = listOf(
            airDeclaration(version = null),
            airDeclaration(version = JsonPrimitive(0)),
            airDeclaration(version = JsonPrimitive(-1)),
            airDeclaration(version = JsonPrimitive("1")),
            airDeclaration(version = JsonPrimitive(1.5)),
            airDeclaration(version = JsonPrimitive(true)),
            airDeclaration(version = JsonNull),
        )

        for (declaration in malformed) {
            assertNull(parseAirClient(clientMeta(declaration)), "expected no Air client for $declaration")
        }
    }

    @Test
    fun `a client without the declaration is not Air`() {
        assertNull(parseAirClient(null))
        assertNull(parseAirClient(JsonObject(emptyMap())))
        assertNull(parseAirClient(buildJsonObject { put("jetbrains", JsonPrimitive("x")) }))
        assertNull(parseAirClient(buildJsonObject { put("jetbrains", buildJsonObject { put("air", JsonPrimitive(1)) }) }))
    }

    @Test
    fun `the payload builder nests the extension keys under jetbrains air with the version`() {
        val meta = airMeta { put("kind", "plan") }

        assertEquals(
            buildJsonObject {
                put("jetbrains", buildJsonObject {
                    put("air", buildJsonObject {
                        put("version", 1)
                        put("kind", "plan")
                    })
                })
            },
            meta,
        )
    }

    @Test
    fun `the payload builder merges sibling top-level meta keys beside the namespace`() {
        val meta = airMeta("is_mcp_tool_call" to JsonPrimitive(true)) {
            put("mcp", buildJsonObject {
                put("server", "fs")
                put("tool", "read")
            })
        }

        assertEquals(
            buildJsonObject {
                put("jetbrains", buildJsonObject {
                    put("air", buildJsonObject {
                        put("version", 1)
                        put("mcp", buildJsonObject {
                            put("server", "fs")
                            put("tool", "read")
                        })
                    })
                })
                put("is_mcp_tool_call", true)
            },
            meta,
        )
    }
}
