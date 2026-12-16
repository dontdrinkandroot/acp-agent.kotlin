package net.dontdrinkandroot.acpagent.config

import kotlinx.serialization.json.*
import net.dontdrinkandroot.acpagent.sandbox.SandboxSettings
import net.dontdrinkandroot.acpagent.spec.Pins
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.declaredMemberProperties
import kotlin.test.*

/** The published schema of the global configuration file (`$XDG_CONFIG_HOME/ddr-acp-agent/config.json`). */
private const val GLOBAL_SCHEMA = "config.schema.json"

/** The published schema of the project overlay (`<cwd>/.ddr-acp-agent/config.json`). */
private const val PROJECT_SCHEMA = "project-config.schema.json"

/** The published schema of the project MCP declaration (`<cwd>/.ddr-acp-agent/mcp.json`). */
private const val PROJECT_MCP_SCHEMA = "project-mcp.schema.json"

/**
 * The gate over `schemas/`: a schema that promises a key the agent rejects, or hides one it
 * accepts, is worse than no schema - the editor would flag a working file or bless a broken one.
 * So the schemas are checked against the parsers, not the other way round: every key, type,
 * range, enum and default is read from the schema and compared with the model, the parser
 * constants and an actually resolved configuration, and a document generated from the schema's
 * defaults has to survive the real parser unchanged.
 *
 * No JSON Schema validator is involved on purpose - the suite has no network and no such
 * dependency, and the interesting question here is not "is this valid JSON Schema" but "does it
 * say what the agent does".
 */
@Pins("configuration", "The configuration files are described by a published JSON Schema")
class ConfigSchemasTest {

    private val schemas = SchemaFiles()

    /** The effective configuration of an agent with no configuration file: the documented defaults. */
    private val defaults: Config by lazy { resolvedDefaults() }

    /** The supervisor's defaults, which own the `sandbox` group. */
    private val sandboxDefaults = SandboxSettings()

    @Test
    fun `all schemas are draft-07 documents`() {
        listOf(GLOBAL_SCHEMA, PROJECT_SCHEMA, PROJECT_MCP_SCHEMA).forEach { name ->
            val document = schemas.document(name)
            assertEquals("http://json-schema.org/draft-07/schema#", document["\$schema"]?.jsonPrimitive?.content, name)
            assertTrue(document["title"]?.jsonPrimitive?.content?.isNotBlank() == true, "$name needs a title")
            assertTrue(
                document["description"]?.jsonPrimitive?.content?.isNotBlank() == true,
                "$name needs a description for the editor's hover",
            )
        }
    }

    @Test
    fun `the global schema mirrors the configuration model`() {
        assertMirrorsModel(GLOBAL_SCHEMA, schemas.document(GLOBAL_SCHEMA), ConfigFile::class, isRoot = true)
    }

    @Test
    fun `the project schema mirrors the overlay's groups`() {
        assertMirrorsModel(PROJECT_SCHEMA, listOf("permissions"), ConfigFile.Permissions::class)
        assertMirrorsModel(
            PROJECT_SCHEMA, listOf("tools", "agentsMdBudget"), ConfigFile.Tools.AgentsMdBudget::class,
        )
    }

    @Test
    fun `no level requires a key and the global file stays lenient`() {
        objectNodes(schemas.document(PROJECT_SCHEMA)).forEach { (path, node) ->
            assertNull(
                node["required"],
                "$PROJECT_SCHEMA at $path must not require a key: an absent key means 'configured nothing'",
            )
        }
        objectNodes(schemas.document(GLOBAL_SCHEMA)).forEach { (path, node) ->
            assertNull(node["required"], "$GLOBAL_SCHEMA at $path must not require a key")
            assertNotEquals(
                false, (node["additionalProperties"] as? JsonPrimitive)?.booleanOrNull,
                "$GLOBAL_SCHEMA at $path must stay open: the parser ignores unknown keys",
            )
        }
    }

    @Test
    fun `the ranges and the enum equal the parser's rules`() {
        assertRange(GLOBAL_SCHEMA, ConfigFile.BASH_TIMEOUT_RANGE, "tools", "bash", "timeoutSeconds")
        assertRange(GLOBAL_SCHEMA, ConfigFile.MAX_TURN_REQUESTS_RANGE, "tools", "maxTurnRequests")
        assertRange(GLOBAL_SCHEMA, ConfigFile.AGENTS_MD_BUDGET_RANGE, "tools", "agentsMdBudget", "lines")
        assertRange(GLOBAL_SCHEMA, ConfigFile.AGENTS_MD_BUDGET_RANGE, "tools", "agentsMdBudget", "kib")

        // The canonical spellings, not the parser's full surface: `parseUnlistedPaths` compares
        // case-insensitively, which a JSON Schema value list cannot express - the schema names the
        // documented lowercase spelling and says so in its description instead.
        val unlistedPaths = UnlistedPaths.entries.map { it.name.lowercase() }.toSet()
        assertEquals(unlistedPaths, enumOf(node(GLOBAL_SCHEMA, "permissions", "unlistedPaths").second))
        assertEquals(
            unlistedPaths, enumOf(node(PROJECT_SCHEMA, "permissions", "unlistedPaths").second),
            "the overlay must accept the same modes as the global file",
        )

        assertRange(PROJECT_SCHEMA, ConfigFile.AGENTS_MD_BUDGET_RANGE, "tools", "agentsMdBudget", "lines")
        assertRange(PROJECT_SCHEMA, ConfigFile.AGENTS_MD_BUDGET_RANGE, "tools", "agentsMdBudget", "kib")
    }

    @Test
    fun `the documented defaults equal the resolved defaults`() {
        assertEquals(defaults.openRouterModel, defaultOf("openRouter", "defaultModel"))
        assertEquals(defaults.openRouterBaseUrl, defaultOf("openRouter", "baseUrl"))
        assertEquals(defaults.autoThroughputSortingEnabled, defaultOf("openRouter", "autoThroughputSorting"))
        assertEquals(defaults.maxTurnRequests, defaultOf("tools", "maxTurnRequests"))
        assertEquals(defaults.fsProxyEnabled, defaultOf("tools", "fsProxy"))
        assertEquals(defaults.bashTimeoutSeconds, defaultOf("tools", "bash", "timeoutSeconds"))
        assertEquals(defaults.webFetchAllowPrivate, defaultOf("tools", "webFetch", "allowPrivate"))
        assertEquals(defaults.agentsMdBudget.lines, defaultOf("tools", "agentsMdBudget", "lines"))
        assertEquals(defaults.agentsMdBudget.kib, defaultOf("tools", "agentsMdBudget", "kib"))
        assertEquals(defaults.mcpTrustAnnotations, defaultOf("mcp", "trustAnnotations"))
        assertEquals(defaults.unlistedPaths.name.lowercase(), defaultOf("permissions", "unlistedPaths"))
        assertEquals(defaults.scratchDir, defaultOf("scratchDir"))

        assertEquals(sandboxDefaults.network, defaultOf("sandbox", "network"))
        assertEquals(sandboxDefaults.mountCaches, defaultOf("sandbox", "mountCaches"))
        assertEquals(sandboxDefaults.rwRootfs, defaultOf("sandbox", "rwRootfs"))
        assertEquals(sandboxDefaults.extraArgs, defaultOf("sandbox", "extraArgs"))
        assertEquals(sandboxDefaults.capAdd, defaultOf("sandbox", "capAdd"))

        // A default for a key whose absence means "not configured" would be a lie.
        assertNoDefault("openRouter", "apiKeyFile")
        assertNoDefault("sandbox", "stateDir")
        assertNoDefault("sandbox", "homeVolume")
    }

    @Test
    fun `a document generated from the defaults parses into them`() {
        val generated = generateDefaults(GLOBAL_SCHEMA, schemas.document(GLOBAL_SCHEMA))
        assertEquals(expectedDefaults(), ConfigFile.parse(generated.toString()))
    }

    @Test
    fun `the project MCP schema mirrors the parser's key policy`() {
        val root = schemas.document(PROJECT_MCP_SCHEMA)
        assertEquals(setOf(SCHEMA_DIRECTIVE, "mcpServers"), properties(root).keys)
        assertEquals("string", typeOf(properties(root).getValue(SCHEMA_DIRECTIVE)))
        assertClosed(root, "$PROJECT_MCP_SCHEMA's root")
        assertEquals(listOf("mcpServers"), requiredOf(root))

        val mcpServers = node(PROJECT_MCP_SCHEMA, "mcpServers").second
        assertEquals("object", typeOf(mcpServers))
        val propertyNames = mcpServers["propertyNames"] as? JsonObject ?: fail("mcpServers needs propertyNames")
        assertEquals("string", typeOf(propertyNames))
        assertEquals("\\S", patternOf(propertyNames), "a blank server name must be refused by the schema too")
        val additional = mcpServers["additionalProperties"] as? JsonObject
            ?: fail("mcpServers needs a server schema under additionalProperties")
        val oneOf = additional["oneOf"] as? JsonArray ?: fail("mcpServers needs the three server variants")
        val definitions = oneOf.map { branch ->
            val branchObject = branch as? JsonObject ?: fail("a oneOf branch must be a schema object")
            val ref = (branchObject["\$ref"] as? JsonPrimitive)?.content ?: fail("a variant must be a \$ref")
            ref.removePrefix("#/definitions/") to schemas.resolve(PROJECT_MCP_SCHEMA, branchObject).second
        }.toMap()
        assertEquals(setOf("stdioServer", "httpServer", "sseServer"), definitions.keys)

        val typeToDefinition = mapOf("stdio" to "stdioServer", "http" to "httpServer", "sse" to "sseServer")
        assertEquals(PROJECT_MCP_SERVER_TYPES, typeToDefinition.keys)
        typeToDefinition.forEach { (type, definitionName) ->
            val definition = definitions.getValue(definitionName)
            val label = "$PROJECT_MCP_SCHEMA.$definitionName"
            assertClosed(definition, label)
            val expectedKeys = if (type == "stdio") PROJECT_MCP_STDIO_KEYS else PROJECT_MCP_HTTP_KEYS
            assertEquals(expectedKeys, properties(definition).keys, "$label must offer the parser's keys")
            val expectedRequired = if (type == "stdio") setOf("type", "command") else setOf("type", "url")
            assertEquals(
                expectedRequired,
                requiredOf(definition).toSet(),
                "$label must require its discriminator and address"
            )
            assertEquals(setOf(type), enumOf(properties(definition).getValue("type")), "$label's type discriminator")
        }

        val stdio = definitions.getValue("stdioServer")
        val args = properties(stdio).getValue("args")
        assertEquals("array", typeOf(args))
        assertEquals("string", typeOf(args["items"] as? JsonObject ?: fail("args needs an items schema")))
        assertEquals("\\S", patternOf(properties(stdio).getValue("command")), "a blank command must be refused")
        for (remote in listOf("httpServer", "sseServer")) {
            assertEquals(
                "\\S",
                patternOf(properties(definitions.getValue(remote)).getValue("url")),
                "$remote's url must not be blank",
            )
        }

        val stringMap = schemas.resolve(PROJECT_MCP_SCHEMA, properties(stdio).getValue("env")).second
        assertEquals("object", typeOf(stringMap))
        assertEquals(
            "string",
            typeOf(stringMap["additionalProperties"] as? JsonObject ?: fail("stringMap needs a value schema")),
        )
        for (remote in listOf("httpServer", "sseServer")) {
            val headers =
                schemas.resolve(PROJECT_MCP_SCHEMA, properties(definitions.getValue(remote)).getValue("headers")).second
            assertEquals(stringMap, headers, "headers and env must share the literal string-map rule")
        }
    }

    @Test
    fun `the overlay schema admits exactly the keys the parser admits`() {
        assertEquals(
            setOf(SCHEMA_DIRECTIVE, "permissions", "tools"),
            properties(schemas.document(PROJECT_SCHEMA)).keys,
            "$PROJECT_SCHEMA must offer exactly the root keys the overlay parses",
        )
        assertClosed(schemas.document(PROJECT_SCHEMA), "$PROJECT_SCHEMA's root")

        listOf(
            listOf("permissions") to PROJECT_PERMISSION_KEYS,
            listOf("tools") to setOf("agentsMdBudget"),
            listOf("tools", "agentsMdBudget") to PROJECT_AGENTS_MD_BUDGET_KEYS,
        ).forEach { (path, keys) ->
            val label = "$PROJECT_SCHEMA.${path.joinToString(".")}"
            val node = node(PROJECT_SCHEMA, *path.toTypedArray()).second
            assertEquals(keys, properties(node).keys, "$label must offer exactly the parser's keys")
            assertClosed(node, label)
        }

        // A refusal for a global-only key points at config.json, so the key has to exist there.
        assertTrue(
            properties(schemas.document(GLOBAL_SCHEMA)).keys.containsAll(GLOBAL_ONLY_ROOT_KEYS),
            "$GLOBAL_SCHEMA must describe every key a project file is told to move there",
        )
    }

    @Test
    fun `every ref resolves`() {
        listOf(GLOBAL_SCHEMA, PROJECT_SCHEMA, PROJECT_MCP_SCHEMA).forEach { name ->
            val refs = refs(schemas.document(name))
            assertTrue(refs.isNotEmpty(), "$name must describe a value rule once and reference it")
            refs.forEach { (path, ref) ->
                val resolved = schemas.resolve(name, JsonObject(mapOf("\$ref" to JsonPrimitive(ref))))
                assertTrue(
                    "type" in resolved.second,
                    "$name: the \$ref at $path ('$ref') must name a schema",
                )
            }
        }
        assertTrue(
            refs(schemas.document(PROJECT_SCHEMA)).any { (_, ref) -> ref.startsWith("$GLOBAL_SCHEMA#") },
            "$PROJECT_SCHEMA must share its path rule with $GLOBAL_SCHEMA instead of restating it",
        )
    }

    /** Every key of the schema must be a field of [model], and every field a key. */
    private fun assertMirrorsModel(document: String, path: List<String>, model: KClass<*>, isRoot: Boolean = false) {
        val (owner, node) = node(document, *path.toTypedArray())
        assertMirrorsModel(owner, node, model, isRoot)
    }

    private fun assertMirrorsModel(owner: String, node: JsonObject, model: KClass<*>, isRoot: Boolean = false) {
        val (resolvedOwner, resolved) = schemas.resolve(owner, node)
        val schemaKeys = properties(resolved).keys - if (isRoot) setOf(SCHEMA_DIRECTIVE) else emptySet()
        val fields = model.declaredMemberProperties.associateBy { it.name }
        assertEquals(fields.keys, schemaKeys, "$model and $owner must describe the same keys")
        fields.forEach { (name, field) ->
            val (childOwner, childNode) = schemas.resolve(resolvedOwner, properties(resolved).getValue(name))
            val type = schemaTypeOf(field.returnType)
            assertEquals(type, (childNode["type"] as? JsonPrimitive)?.content, "$model.$name has the wrong type")
            assertTrue(
                field.returnType.isMarkedNullable,
                "$model.$name must be nullable: an absent key means 'not configured'",
            )
            when (type) {
                "object" -> assertMirrorsModel(childOwner, childNode, nestedClass(model, name))
                "array" -> {
                    val element = field.returnType.arguments.single().type
                        ?: fail("$model.$name must declare its element type")
                    val items = (childNode["items"] as? JsonObject) ?: fail("$model.$name needs an items schema")
                    val (itemOwner, itemNode) = schemas.resolve(childOwner, items)
                    assertEquals(
                        schemaTypeOf(element), (itemNode["type"] as? JsonPrimitive)?.content,
                        "$model.$name's elements have the wrong type",
                    )
                    if (schemaTypeOf(element) == "object") {
                        assertMirrorsModel(itemOwner, itemNode, nestedClass(model, name))
                    }
                }
            }
        }
    }

    /**
     * The JSON type a property type maps to: an enum is one of its names (a string), a data class
     * is a nested group.
     */
    private fun schemaTypeOf(type: KType): String = when (val classifier = type.classifier) {
        Boolean::class -> "boolean"
        Int::class -> "integer"
        String::class -> "string"
        List::class -> "array"
        is KClass<*> -> if (classifier.java.isEnum) "string" else "object"
        else -> fail("unsupported model type $type")
    }

    /** The nested class a group property is modelled by (`openRouter` -> `OpenRouter`). */
    private fun nestedClass(model: KClass<*>, property: String): KClass<*> {
        val simpleName = property.replaceFirstChar { it.uppercaseChar() }
        return model.java.declaredClasses.firstOrNull { it.simpleName == simpleName }?.kotlin
            ?: fail("$model has no nested class '$simpleName' for '$property'")
    }

    private fun assertRange(document: String, range: IntRange, vararg path: String) {
        val node = node(document, *path).second
        val label = path.joinToString(".")
        assertEquals(range.first, (node["minimum"] as? JsonPrimitive)?.intOrNull, "$label's minimum")
        if (range.last == Int.MAX_VALUE) {
            assertNull(node["maximum"], "$label has no upper bound, matching the parser's range")
        } else {
            assertEquals(range.last, (node["maximum"] as? JsonPrimitive)?.intOrNull, "$label's maximum")
        }
    }

    private fun enumOf(node: JsonObject): Set<String>? =
        (node["enum"] as? JsonArray)?.map { (it as JsonPrimitive).content }?.toSet()

    private fun typeOf(node: JsonObject): String? = (node["type"] as? JsonPrimitive)?.content

    private fun requiredOf(node: JsonObject): List<String> =
        (node["required"] as? JsonArray)?.map { (it as JsonPrimitive).content } ?: emptyList()

    private fun patternOf(node: JsonObject): String? = (node["pattern"] as? JsonPrimitive)?.content

    private fun defaultOf(vararg path: String): Any? {
        val node = node(GLOBAL_SCHEMA, *path).second
        return decode(node["default"] ?: fail("${path.joinToString(".")} must document its default"))
    }

    private fun assertNoDefault(vararg path: String) {
        assertNull(
            node(GLOBAL_SCHEMA, *path).second["default"],
            "${path.joinToString(".")} must have no default: absent means 'not configured'",
        )
    }

    private fun decode(element: JsonElement): Any? = when (element) {
        is JsonNull -> null
        is JsonArray -> element.map { decode(it) }
        is JsonObject -> fail("an object cannot be a default value: $element")
        is JsonPrimitive -> when {
            element.isString -> element.content
            element.booleanOrNull != null -> element.boolean
            else -> element.int
        }
    }

    private fun assertClosed(node: JsonObject, label: String) {
        assertEquals(
            false, (node["additionalProperties"] as? JsonPrimitive)?.booleanOrNull,
            "$label must be closed to unknown keys, because the parser refuses them",
        )
    }

    /** The object nodes of a document (those carrying `properties`), keyed by their path. */
    private fun objectNodes(document: JsonObject): Map<String, JsonObject> {
        val found = mutableMapOf<String, JsonObject>()
        fun walk(element: JsonElement, path: String) {
            when (element) {
                is JsonObject -> {
                    if ("properties" in element) found[path.ifEmpty { "(root)" }] = element
                    element.forEach { (key, child) -> walk(child, if (path.isEmpty()) key else "$path.$key") }
                }

                is JsonArray -> element.forEachIndexed { index, child -> walk(child, "$path[$index]") }
                else -> Unit
            }
        }
        walk(document, "")
        return found
    }

    /** Every `$ref` of a document with the path it sits at. */
    private fun refs(element: JsonElement, path: String = ""): List<Pair<String, String>> = when (element) {
        is JsonObject -> element.flatMap { (key, child) ->
            val here = if (key == "\$ref") listOf(path to (child as JsonPrimitive).content) else emptyList()
            here + refs(child, if (path.isEmpty()) key else "$path.$key")
        }

        is JsonArray -> element.flatMapIndexed { index, child -> refs(child, "$path[$index]") }
        else -> emptyList()
    }

    /**
     * The document the schema's defaults describe: every property carrying a `default`, a group
     * contributing the defaults of its own members. `$schema` is skipped - it is an editor hint
     * the agent ignores, not configuration.
     */
    private fun generateDefaults(owner: String, node: JsonObject): JsonObject {
        val (resolvedOwner, resolved) = schemas.resolve(owner, node)
        val generated = mutableMapOf<String, JsonElement>()
        properties(resolved).forEach { (name, child) ->
            if (name == SCHEMA_DIRECTIVE) return@forEach
            val (childOwner, childNode) = schemas.resolve(resolvedOwner, child)
            val value = childNode["default"] ?: if ((childNode["type"] as? JsonPrimitive)?.content == "object") {
                generateDefaults(childOwner, childNode).takeIf { it.isNotEmpty() }
            } else {
                null
            }
            if (value != null) generated[name] = value
        }
        return JsonObject(generated)
    }

    /** The typed model a document generated from the defaults parses into. */
    private fun expectedDefaults(): ConfigFile = ConfigFile(
        openRouter = ConfigFile.OpenRouter(
            defaultModel = defaults.openRouterModel,
            baseUrl = defaults.openRouterBaseUrl,
            autoThroughputSorting = defaults.autoThroughputSortingEnabled,
        ),
        tools = ConfigFile.Tools(
            maxTurnRequests = defaults.maxTurnRequests,
            fsProxy = defaults.fsProxyEnabled,
            bash = ConfigFile.Tools.Bash(timeoutSeconds = defaults.bashTimeoutSeconds),
            webFetch = ConfigFile.Tools.WebFetch(allowPrivate = defaults.webFetchAllowPrivate),
            agentsMdBudget = ConfigFile.Tools.AgentsMdBudget(
                lines = defaults.agentsMdBudget.lines,
                kib = defaults.agentsMdBudget.kib,
            ),
        ),
        mcp = ConfigFile.Mcp(trustAnnotations = defaults.mcpTrustAnnotations),
        permissions = ConfigFile.Permissions(unlistedPaths = defaults.unlistedPaths),
        scratchDir = defaults.scratchDir,
        sandbox = ConfigFile.Sandbox(
            network = sandboxDefaults.network,
            mountCaches = sandboxDefaults.mountCaches,
            extraArgs = sandboxDefaults.extraArgs,
            capAdd = sandboxDefaults.capAdd,
            rwRootfs = sandboxDefaults.rwRootfs,
        ),
    )

    /** An agent launched in an empty directory and an empty `HOME`, with only a key file present. */
    private fun resolvedDefaults(): Config {
        val home = Files.createTempDirectory("acp-schema-home")
        val cwd = Files.createTempDirectory("acp-schema-cwd")
        val configDir = home.resolve(".config").resolve(Config.APP_CONFIG_DIR).apply { createDirectories() }
        val keyFile = configDir.resolve(Config.DEFAULT_API_KEY_FILE_NAME).apply { writeText("sk-default") }
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"))
        return Config.load(env = emptyMap(), home = home)
    }

    /** Resolves a property path from a document's root, following references across files. */
    private fun node(document: String, vararg path: String): Pair<String, JsonObject> {
        var owner = document
        var current = schemas.document(owner)
        path.forEach { step ->
            val (nextOwner, nextNode) = schemas.resolve(owner, current)
            owner = nextOwner
            current = properties(nextNode)[step]
                ?: fail("'$document' has no '$step' among ${path.joinToString(".")}")
        }
        return owner to current
    }

    private fun properties(node: JsonObject): Map<String, JsonObject> =
        (node["properties"] as? JsonObject)
            ?.mapValues { (_, value) -> value as? JsonObject ?: fail("a property must be a schema object") }
            ?: emptyMap()
}

/**
 * The two schema files of the checkout, read once. A `$ref` is resolved here rather than by a
 * validator: the files reference each other by bare name, which keeps them usable both from the
 * published URL and from a local mapping.
 */
private class SchemaFiles(private val directory: Path = Path.of("schemas")) {

    private val documents = mutableMapOf<String, JsonObject>()

    fun document(name: String): JsonObject =
        documents.getOrPut(name) { Json.parseToJsonElement(directory.resolve(name).readText()) as JsonObject }

    /** The node with its `$ref` chain resolved, plus the file the resolved node lives in. */
    fun resolve(document: String, node: JsonObject): Pair<String, JsonObject> {
        var owner = document
        var current = node
        repeat(MAX_REF_HOPS) {
            val reference = (current["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return owner to current
            owner = reference.substringBefore('#').ifEmpty { owner }
            current = pointer(document(owner), reference.substringAfter('#', ""))
        }
        fail("a \$ref chain in '$document' does not terminate")
    }

    private fun pointer(document: JsonObject, pointer: String): JsonObject {
        if (pointer.isEmpty()) return document
        var current: JsonElement = document
        pointer.removePrefix("/").split('/').forEach { step ->
            val key = step.replace("~1", "/").replace("~0", "~")
            current = when (current) {
                is JsonObject -> current[key] ?: fail("no '$key' at the pointer '$pointer'")
                is JsonArray -> current[key.toIntOrNull() ?: fail("a pointer step into an array must be a number")]
                else -> fail("the pointer '$pointer' cannot descend into $current")
            }
        }
        return current as? JsonObject ?: fail("the pointer '$pointer' must name a schema object")
    }

    private companion object {
        private const val MAX_REF_HOPS = 16
    }
}
