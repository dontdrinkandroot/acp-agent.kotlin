package net.dontdrinkandroot.acpagent.tools

import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.JsonElement
import net.dontdrinkandroot.acpagent.llm.ModelCapabilities
import kotlin.random.Random

/**
 * Shared test support for the tool test files: temp dirs, [ToolContext]
 * doubles and fs-proxy doubles. Internal so it stays test-scoped.
 */

internal const val ENV_LOCAL_FLOOR_RULE = "{.env*.local,!.env.dev.local,!.env.test.local}"

internal fun tmpDir(): String {
    val dir = "/tmp/acp-agent-test-${Random.nextBytes(6).toHex()}"
    SystemFileSystem.createDirectories(Path(dir))
    return dir
}

internal fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

/**
 * The exclusion policy of a fixture directory: the code floor plus whatever
 * `.aiignore` files that directory (and the tiers passed) carry. No test builds
 * a policy the production code cannot build.
 */
internal fun testExclusions(
    cwd: String,
    readableDirectories: List<String> = emptyList(),
    writableDirectories: List<String> = emptyList(),
): FileAccessExclusions = FileAccessExclusions.create(cwd, readableDirectories, writableDirectories)

internal fun testContext(
    cwd: String,
    fileStore: FileStore = LocalFileStore(),
    fileExclusions: FileAccessExclusions = testExclusions(cwd),
    bashTimeoutSeconds: Int = 600,
    commandRunner: CommandRunner = DirectCommandRunner(cwd, bashTimeoutSeconds.toLong()),
    modelCapabilities: () -> ModelCapabilities = { ModelCapabilities() },
    mode: SessionModeId = MODE_BUILD,
    client: ClientSessionOperations? = null,
) = ToolContext(
    cwd = cwd,
    client = client,
    clientCapabilities = ClientCapabilities(),
    sessionId = SessionId("sess_test"),
    fileStore = fileStore,
    fileExclusions = fileExclusions,
    bashTimeoutSeconds = bashTimeoutSeconds,
    commandRunner = commandRunner,
    modelCapabilities = modelCapabilities,
    mode = mode,
)

/**
 * A client fs proxy double that would fail loudly if the file tools
 * accidentally issued a pre-read through it (the diff skip must avoid the
 * round-trip, not just the payload). [readContent] is what every
 * `fsReadTextFile` call returns.
 */
internal class RecordingFsClient(private val readContent: String = "proxy content") : ClientSessionOperations {
    val readCalls = mutableListOf<String>()

    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse = RequestPermissionResponse(RequestPermissionOutcome.Cancelled)

    override suspend fun notify(event: SessionEvent) = Unit

    override suspend fun fsReadTextFile(
        path: String,
        line: UInt?,
        limit: UInt?,
        _meta: JsonElement?,
    ): ReadTextFileResponse {
        readCalls += path
        return ReadTextFileResponse(readContent)
    }

    override suspend fun fsWriteTextFile(path: String, content: String, _meta: JsonElement?): WriteTextFileResponse =
        WriteTextFileResponse()
}
