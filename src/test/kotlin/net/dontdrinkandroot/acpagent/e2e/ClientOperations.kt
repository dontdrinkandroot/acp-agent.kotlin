package net.dontdrinkandroot.acpagent.e2e

import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.SessionEvent
import com.agentclientprotocol.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.JsonElement
import java.io.File

/**
 * Client operations whose permission request never resolves on its own; used to
 * pin the cancellation behavior: the running prompt is cancelled while the
 * permission prompt is stuck, and the request is dismissed on the client side.
 */
internal class SuspendingPermissionOperations : ClientSessionOperations {
    val permissionRequestStarted = CompletableDeferred<Unit>()
    val permissionCancelled = CompletableDeferred<CancellationException?>()

    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse {
        permissionRequestStarted.complete(Unit)
        return try {
            CompletableDeferred<Unit>().await()
            error("permission request must never resolve on its own")
        } catch (e: CancellationException) {
            permissionCancelled.complete(e)
            throw e
        }
    }

    override suspend fun notify(event: SessionEvent) = Unit
}

/**
 * Client operations that record their prompts/notifications/fs calls and always
 * answer the given permission [permissionOptionId] (`allow_once` by default).
 */
internal class TestClientOperations(
    private val permissionOptionId: String = "allow_once",
) : ClientSessionOperations {
    val permissionRequests = mutableListOf<SessionUpdate.ToolCallUpdate>()
    val permissionOptions = mutableListOf<List<PermissionOption>>()
    val permissionMetas = mutableListOf<JsonElement?>()
    val notifications = mutableListOf<SessionUpdate>()
    val fsReadCalls = mutableListOf<String>()
    val fsWriteCalls = mutableListOf<String>()

    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse {
        permissionRequests += toolCall
        permissionOptions += permissions
        permissionMetas += _meta
        return RequestPermissionResponse(
            RequestPermissionOutcome.Selected(PermissionOptionId(permissionOptionId))
        )
    }

    override suspend fun notify(event: SessionEvent) {
        when (event) {
            is SessionEvent.Update -> notifications += event.update
            is SessionEvent.Setup -> Unit
        }
    }

    override suspend fun fsReadTextFile(
        path: String,
        line: UInt?,
        limit: UInt?,
        _meta: JsonElement?,
    ): ReadTextFileResponse {
        val file = File(path)
        val content = if (file.isFile) file.readText() else ""
        fsReadCalls += path
        return ReadTextFileResponse(content)
    }

    override suspend fun fsWriteTextFile(
        path: String,
        content: String,
        _meta: JsonElement?,
    ): WriteTextFileResponse {
        fsWriteCalls += path
        return WriteTextFileResponse()
    }
}

/**
 * Client operations whose permission prompts always resolve to reject_once,
 * so a mutating call is denied by the user (drives the denied-tool-call
 * replay scenarios).
 */
internal class RejectingClientOperations : ClientSessionOperations {
    val permissionRequests = mutableListOf<SessionUpdate.ToolCallUpdate>()
    val notifications = mutableListOf<SessionUpdate>()

    override suspend fun requestPermissions(
        toolCall: SessionUpdate.ToolCallUpdate,
        permissions: List<PermissionOption>,
        _meta: JsonElement?,
    ): RequestPermissionResponse {
        permissionRequests += toolCall
        return RequestPermissionResponse(
            RequestPermissionOutcome.Selected(PermissionOptionId("reject_once"))
        )
    }

    override suspend fun notify(event: SessionEvent) {
        when (event) {
            is SessionEvent.Update -> notifications += event.update
            is SessionEvent.Setup -> Unit
        }
    }
}
