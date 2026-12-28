package net.dontdrinkandroot.acpagent.agent

import com.agentclientprotocol.agent.AgentSession
import com.agentclientprotocol.agent.clientInfo
import com.agentclientprotocol.annotations.UnstableApi
import com.agentclientprotocol.common.ClientSessionOperations
import com.agentclientprotocol.common.Event
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.model.*
import com.agentclientprotocol.protocol.JsonRpcException
import com.agentclientprotocol.rpc.JsonRpcErrorCode
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.put
import net.dontdrinkandroot.acpagent.BuildInfo
import net.dontdrinkandroot.acpagent.config.Config
import net.dontdrinkandroot.acpagent.config.DEFAULT_PROFILE_NAME
import net.dontdrinkandroot.acpagent.llm.*
import net.dontdrinkandroot.acpagent.providerrouting.ProviderOption
import net.dontdrinkandroot.acpagent.providerrouting.ProviderRouting
import net.dontdrinkandroot.acpagent.tools.*
import java.util.concurrent.atomic.AtomicBoolean

internal class AgentSessionImpl(
    override val sessionId: SessionId,
    private val cwd: String,
    private val toolRegistry: ToolRegistry,
    private val config: Config,
    /**
     * The prepared (created + verified) scratch directory, read-trusted like
     * [Config.readableDirectories] but kept separate: the two lists are merged
     * only where the trust roots are consumed (permission decision and system
     * prompt), never in the config surface. Callers pass the *prepared* path
     * (`prepareScratchDirectory`), not the configured one.
     */
    private val scratchDir: String? = null,
    /**
     * The process-scoped inner sandbox ([CommandSandbox]): its state is what `/info` reports
     * and what decides the spawn path. Defaults to the disabled state, so a construction path
     * that never runs commands (unit tests) needs no helper.
     */
    private val commandSandbox: CommandSandbox = CommandSandbox.disabled(),
    /**
     * The session's `/tmp` directory (`<scratch>/tmp/<sessionId>`), prepared at assembly and
     * removed best-effort when the session ends while no turn runs.
     */
    private val sessionTempDir: String? = null,
    /** `<state dir>/empty-mask`, the source of every file mask of the command view. */
    private val emptyMaskFile: String? = null,
    private val llm: ChatCompleter,
    private val providerRouting: ProviderRouting? = null,
    private val initialProviderOptions: List<ProviderOption>? = null,
    private val todayProvider: () -> String,
    private val closeResources: suspend () -> Unit = {},
    private val sessionStore: SessionStore? = null,
    /** The profile identity this process acts under; `/info` reports it. */
    private val profile: String = DEFAULT_PROFILE_NAME,
    private val restored: SessionRecord? = null,
    private val replayOnLoad: Boolean = false,
    private val models: List<OpenRouterModel> = emptyList(),
    /**
     * The JetBrains Air declaration parsed from the connection's `initialize`
     * request; null for any other client, whose wire stays the standard ACP one.
     * Every Air-only `_meta` payload is gated on it.
     */
    private val airClient: AirClient? = null,
    /**
     * The cross-process writer lease guard: [ensureActive] refuses work while another live
     * process holds the session's lease, and [SessionState.persist] skips the write. Optional
     * (default null): unit constructions that never touch a lease keep the old behaviour.
     */
    private val writerGuard: SessionWriterGuard? = null,
) : AgentSession {

    /**
     * Notified exactly once, when this instance stops being a live session
     * (closed, deleted, or its load replay failed). [AgentSupportImpl] registers
     * it to drop the session from its live-session map, so a session the client
     * ended never stays "already active" (issue #27).
     */
    private val released = AtomicBoolean(false)

    @Volatile
    private var onReleased: () -> Unit = {}

    /**
     * Installs the release callback; a session that already released itself
     * notifies immediately, so a late registration cannot miss the event.
     */
    internal fun onSessionReleased(callback: () -> Unit) {
        onReleased = callback
        if (released.get()) callback()
    }

    private fun release() {
        if (released.compareAndSet(false, true)) onReleased()
    }

    /**
     * Refuses work on a session that already ended. `session/delete` on an
     * active session is answered by the SDK (which keeps routing `session/prompt`
     * to this instance) exactly like the spec requires for later requests: with
     * `-32002` (issue #21). Without the guard the turn would run, spend tokens
     * and silently drop its history, because a deleted session no longer
     * persists. `close()` and `delete()` deliberately stay callable - both are
     * specified to be idempotent.
     */
    private fun ensureActive() {
        if (released.get()) {
            throw JsonRpcException(
                JsonRpcErrorCode.RESOURCE_NOT_FOUND.code,
                "session \"${sessionId.value}\" is no longer active",
            )
        }
        val guard = writerGuard ?: return
        // A missing or stale lease is claimed (takeover); a live foreign holder refuses before
        // anything runs - no history append, no model call.
        val claim = try {
            guard.claim(sessionId.value)
        } catch (e: SessionWriterException) {
            throw sessionWriterFailure(e)
        }
        if (claim is WriterClaim.HeldByOther) throw activeWriterRefusal(sessionId.value, claim.holder)
    }

    private val state = SessionState(
        sessionId = sessionId,
        cwd = cwd,
        toolRegistry = toolRegistry,
        config = config,
        restored = restored,
        sessionStore = sessionStore,
        closeResources = { runBlocking { closeResources() } },
        writerGuard = writerGuard,
    )

    /**
     * The access tiers of this session: the configured readable/writable
     * directories plus the agent's own prepared scratch directory (read-tier
     * only, issue #10). The single merge point - the permission decision and
     * the system prompt both consume it, so the two cannot drift apart.
     */
    private val permissionPolicy = PermissionPolicy(
        readableDirectories = (config.readableDirectories + listOfNotNull(scratchDir)).distinct(),
        writableDirectories = config.writableDirectories.distinct(),
        unlistedPaths = config.unlistedPaths,
    )

    /** The spawn path of `bash`/`run`, bound to this session and the process-scoped sandbox. */
    private val commandRunner = commandSandbox.commandRunner(
        cwd = cwd,
        readableDirectories = config.readableDirectories,
        writableDirectories = config.writableDirectories,
        scratchDir = scratchDir,
        tempDir = sessionTempDir,
        emptyMaskFile = emptyMaskFile,
        timeoutSeconds = config.bashTimeoutSeconds.toLong(),
    )

    /** True while a turn runs: the session temp directory may only be removed when it is false. */
    private val turnRunning = AtomicBoolean(false)

    private val systemPrompt = SystemPromptBuilder(
        cwd,
        todayProvider,
        runConfigsProvider = { loadRunConfigs(cwd) },
        permissionPolicy = permissionPolicy,
        commandViewActive = commandSandbox.enabled,
    )

    private fun modelInfo(): OpenRouterModel? = models.forModel(state.currentModel)

    override val availableModes: List<SessionMode> = listOf(
        sessionMode(MODE_PLAN, "Plan", "Read-only: research the code and present an implementation plan"),
        sessionMode(MODE_BUILD, "Build", "Read, write, move and delete files to implement the task"),
        sessionMode(MODE_BASH, "Bash", "Build plus a bash tool; every command asks the user for permission"),
    )

    /** One advertised mode, carrying the Air kind hint for an Air client and no `_meta` otherwise. */
    private fun sessionMode(id: SessionModeId, name: String, description: String): SessionMode =
        SessionMode(id, name, description, _meta = airClient?.let { airMeta { put("kind", airModeKind(id)) } })

    private val sessionConfigOptions = SessionConfigOptions(
        availableModes, models, state,
        providerRouting = providerRouting,
        initialProviderOptions = initialProviderOptions,
    )

    private val toolCallExecutor = ToolCallExecutor(toolRegistry, state, permissionPolicy, airClient)

    private val promptRunner = PromptRunner(
        state = state,
        systemPrompt = systemPrompt,
        chatCompleter = llm,
        providerRouting = providerRouting,
        sessionConfigOptions = sessionConfigOptions,
        toolRegistry = toolRegistry,
        toolCallExecutor = toolCallExecutor,
        maxTurnRequests = config.maxTurnRequests,
        models = models,
    )

    private val contextCompactor = ContextCompactor(
        state = state,
        chatCompleter = llm,
        providerRouting = providerRouting,
        sessionConfigOptions = sessionConfigOptions,
        models = models,
    )

    override val defaultMode: SessionModeId = state.mode.initialMode

    @OptIn(UnstableApi::class)
    override val configOptions: List<SessionConfigOption>
        get() = sessionConfigOptions.options()

    @OptIn(UnstableApi::class)
    override val availableModels: List<ModelInfo>
        get() = models.map { model ->
            ModelInfo(
                modelId = ModelId(model.id),
                name = model.name ?: model.id,
                description = model.description,
            )
        }

    @OptIn(UnstableApi::class)
    override val defaultModel: ModelId
        get() = ModelId(state.currentModel)

    override suspend fun setMode(modeId: SessionModeId, _meta: JsonElement?): SetSessionModeResponse {
        ensureActive()
        sessionConfigOptions.apply(SessionConfigId("mode"), SessionConfigOptionValue.of(modeId.value))
        notifyModeState()
        // persist() records the governing-mode change only; the mode status
        // message is written at the next prompt start (issue #36).
        state.persist()
        return SetSessionModeResponse()
    }

    @OptIn(UnstableApi::class)
    override suspend fun setConfigOption(
        configId: SessionConfigId,
        value: SessionConfigOptionValue,
        _meta: JsonElement?
    ): SetSessionConfigOptionResponse {
        ensureActive()
        sessionConfigOptions.apply(configId, value)
        // A model switch via the "model" option re-reads the new model's
        // provider feed; other options reuse the current snapshot.
        if (configId.value == "model") sessionConfigOptions.refreshProviderOptions()
        notifyModeState()
        state.persist()
        return SetSessionConfigOptionResponse(configOptions)
    }

    @OptIn(UnstableApi::class)
    override suspend fun setModel(modelId: ModelId, _meta: JsonElement?): SetSessionModelResponse {
        ensureActive()
        sessionConfigOptions.applyModel(modelId.value)
        sessionConfigOptions.refreshProviderOptions()
        notifyModeState()
        state.persist()
        return SetSessionModelResponse()
    }

    @OptIn(UnstableApi::class)
    private suspend fun notifyModeState() {
        // A pending mode is never announced before it is applied at turn end
        // (the flush announces it); announcing it here would put the client
        // ahead of the loop's tool gating. Everything else (model, reasoning)
        // applies immediately and is announced immediately.
        if (state.mode.hasPendingMode()) return
        val client = clientOrNull() ?: return
        client.notify(SessionUpdate.CurrentModeUpdate(state.mode.currentMode))
        client.notify(SessionUpdate.ConfigOptionUpdate(configOptions))
    }

    /**
     * Advertises the local slash commands right after session setup - the SDK
     * hook for "additional notifications like Commands". The notification
     * carries the complete command list, so re-sending it on load/resume (the
     * hook runs for every setup response) stays correct.
     */
    override suspend fun postInitialize() {
        val client = clientOrNull() ?: return
        client.notify(
            SessionUpdate.AvailableCommandsUpdate(listOf(infoAvailableCommand(), compactAvailableCommand()))
        )
    }

    /**
     * Replays a restored conversation to the client while serving
     * `session/load`. The SDK runs this hook inside the session context
     * (client operations available) and, since `acp` 0.34.0, *before* the load
     * response is dispatched - the order the spec requires (issue #59).
     */
    override suspend fun replayHistory() {
        if (!replayOnLoad) return
        val client = clientOrNull() ?: return
        val (history, plan, toolOutcomes) = state.replaySnapshot()
        try {
            buildReplayUpdates(history, plan, toolOutcomes, toolRegistry, airClient).forEach { client.notify(it) }
            airLoadReplayEndUpdate(airClient)?.let { client.notify(it) }
        } catch (e: Throwable) {
            // The SDK drops its wrapper when the replay fails, so the load never
            // registers the session: close and release ours too, or the id would
            // stay "already active" while the MCP/LLM resources leak (issue #27).
            runCatching { state.close() }
            release()
            throw e
        }
    }

    /**
     * Stores the execution plan (for persistence and replay) and forwards it
     * to the client as a plan update.
     */
    private suspend fun setPlan(
        entries: List<PlanEntry>,
        client: ClientSessionOperations?
    ) {
        state.setPlan(entries)
        client?.notify(SessionUpdate.PlanUpdate(entries))
    }

    /**
     * Answers a `/info` invocation: the rendered dump as a single message chunk
     * (one client message, one `messageId`), then the turn's end.
     */
    @OptIn(UnstableApi::class)
    private suspend fun FlowCollector<Event>.emitInfoReply(discardedText: String) {
        emit(
            Event.SessionUpdateEvent(
                SessionUpdate.AgentMessageChunk(
                    ContentBlock.Text(renderInfo(infoSnapshot(discardedText))),
                    newMessageId(),
                )
            )
        )
        emit(Event.PromptResponseEvent(PromptResponse(stopReason = StopReason.END_TURN)))
    }

    /**
     * Answers `/compact`: runs one compaction and reports its outcome as a
     * single agent message followed by the turn response. A successful
     * compaction is persisted immediately; cancellation during a summarize
     * request propagates without writing a state.
     */
    private suspend fun FlowCollector<Event>.emitCompactReply(discardedText: String) {
        val outcome = contextCompactor.compact()
        if (outcome is CompactionOutcome.Success) {
            state.persist()
        }
        emit(
            Event.SessionUpdateEvent(
                SessionUpdate.AgentMessageChunk(
                    ContentBlock.Text(renderCompactionReply(outcome, discardedText)),
                    newMessageId(),
                )
            )
        )
        emit(Event.PromptResponseEvent(PromptResponse(stopReason = StopReason.END_TURN)))
    }

    /**
     * Captures the values `/info` reports; the session-scoped ones are the live selections.
     * Answering resolves the inner sandbox's state, because `/info` is the observation surface:
     * it is never answered with an unknown state.
     */
    private suspend fun infoSnapshot(discardedText: String): InfoSnapshot {
        val mode = state.mode.currentMode
        return InfoSnapshot(
            config = config,
            agentVersion = BuildInfo.version,
            buildCommit = BuildInfo.commit,
            sessionId = sessionId.value,
            cwd = cwd,
            mode = mode.value,
            modeDescription = availableModes.firstOrNull { it.id == mode }?.description.orEmpty(),
            sessionModel = state.currentModel,
            reasoning = sessionConfigOptions.reasoningStatus(),
            provider = sessionConfigOptions.providerStatus(),
            scratchDir = scratchDir ?: config.scratchDir,
            innerSandbox = commandSandbox.resolveState().infoLine(),
            profile = profile,
            sessionStoreDir = sessionStore?.sessionsDir?.toString(),
            discardedText = discardedText,
        )
    }

    @OptIn(UnstableApi::class)
    override suspend fun prompt(content: List<ContentBlock>, _meta: JsonElement?): Flow<Event> = flow {
        ensureActive()
        // A slash command is answered before any session state is touched: no
        // history entry, no record, no LLM call. A diagnostic that becomes
        // context for later turns would cost tokens on every subsequent
        // request, and a `/info`-only session has nothing worth titling.
        val infoRemainder = infoCommandRemainder(content)
        if (infoRemainder != null) {
            emitInfoReply(infoRemainder)
            return@flow
        }
        val compactRemainder = compactCommandRemainder(content)
        if (compactRemainder != null) {
            emitCompactReply(compactRemainder)
            return@flow
        }
        val client = clientOrNull()
        val clientCapabilities = runCatching { currentCoroutineContext().clientInfo.capabilities }.getOrNull()
            ?: ClientCapabilities()
        val instructions = loadAgentsInstructions(cwd)
        // One exclusion policy per turn: its rule-file cache is the turn's
        // snapshot, so every tool call of the turn agrees about a directory
        // and an edit applies from the next turn - like AGENTS.md.
        val fileExclusions = FileAccessExclusions.create(
            cwd = cwd,
            readableDirectories = permissionPolicy.readableDirectories,
            writableDirectories = permissionPolicy.writableDirectories,
        )
        val userParts = contentBlocksToInputParts(
            blocks = content,
            capabilities = ModelCapabilities.of(modelInfo()),
        )
        // The single writer of mode status messages: before the user message
        // is appended, state the mode iff it changed since the last indicated
        // one (first prompt, or any switch - idle or flushed - since then).
        // Runs before `mode` is captured so the stated mode and the turn's
        // governing mode are captured together.
        state.indicateCurrentMode()
        state.appendToHistory(HistoryItem.UserMessage(userParts))
        // The title is derived from the first user message; announce it to the
        // client once, inside this turn's update stream (issue #73). Emitted
        // before the loop runs so it cannot race the prompt response, which
        // closes the client's update channel.
        state.takeTitleAnnouncement()?.let { title ->
            emit(Event.SessionUpdateEvent(SessionUpdate.SessionInfoUpdate(title = title)))
        }
        val mode = state.mode.currentMode

        val toolContext = ToolContext(
            cwd = cwd,
            client = client,
            clientCapabilities = clientCapabilities,
            sessionId = sessionId,
            updatePlan = { entries -> setPlan(entries, client) },
            fileStore = selectFileStore(client, clientCapabilities, config.fsProxyEnabled),
            fileExclusions = fileExclusions,
            bashTimeoutSeconds = config.bashTimeoutSeconds,
            commandRunner = commandRunner,
            webFetchAllowPrivate = config.webFetchAllowPrivate,
            agentsMdBudget = config.agentsMdBudget,
            modeStatusText = { state.modeStatusTextForCurrent() },
            mode = mode,
            modelCapabilities = { ModelCapabilities.of(modelInfo()) },
        )

        state.mode.setPromptActive(true)
        turnRunning.set(true)
        var turnCompleted = false
        try {
            promptRunner.run(this, mode, instructions, toolContext)
            // The turn handed control back: apply any mode requested while it
            // ran (latest wins) as a single flush, then persist + announce it.
            // The flush flips the mode only - its status message waits for the
            // next prompt start (indicateCurrentMode).
            val changed = state.mode.flushPendingMode()
            state.persist()
            turnCompleted = true
            if (changed) {
                // The turn is over - clear the active flag so the flush is
                // announced (notifyModeState skips it while a turn is active).
                state.mode.setPromptActive(false)
                notifyModeState()
            }
        } finally {
            // Drop whatever is still pending (a cancelled turn must not leak its
            // requested mode into the next turn, where it would apply uninvited)
            // and clear the active flag even when the flow is cancelled.
            state.mode.cancelPrompt()
            state.mode.setPromptActive(false)
            turnRunning.set(false)
            if (!turnCompleted) {
                // An interrupted turn (session/cancel, a closing client) still
                // did work the record must keep: the user message, the streamed
                // partial reply and every applied tool call (issue #17). The
                // persist must not be skipped by the cancellation that brought
                // us here, and it is idempotent for the shutdown flush that
                // follows.
                withContext(NonCancellable) { state.persist() }
            }
        }
    }

    override suspend fun cancel() {
        // The flow is cancelled via coroutine cancellation.
    }

    /**
     * Writes the session's current state to its record. Used by the shutdown
     * flush ([AgentSupportImpl.persistAllSessions]) and by [close], so a turn
     * interrupted mid-flight is never lost (issue #17).
     */
    internal suspend fun persistState() {
        state.persist()
    }

    override suspend fun close(_meta: JsonElement?): CloseSessionResponse {
        // A close can land while a turn is running (the SDK does not cancel it),
        // so the in-flight history is flushed here before the resources go away.
        withContext(NonCancellable) { state.persist() }
        state.close()
        // Cleanup is hygiene, not part of the boundary: remove the session's /tmp content only
        // when no turn can still be running in it (a busy session's directory is left behind).
        if (!turnRunning.get()) removeSessionTempDirectory(sessionTempDir)
        release()
        return CloseSessionResponse()
    }

    internal suspend fun delete() {
        try {
            state.delete()
        } finally {
            if (!turnRunning.get()) removeSessionTempDirectory(sessionTempDir)
            release()
        }
    }
}
