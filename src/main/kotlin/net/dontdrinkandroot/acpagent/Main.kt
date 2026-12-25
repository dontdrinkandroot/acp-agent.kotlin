package net.dontdrinkandroot.acpagent

import com.agentclientprotocol.agent.Agent
import com.agentclientprotocol.common.SessionCreationParameters
import com.agentclientprotocol.model.McpServer
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.transport.StdioTransport
import com.agentclientprotocol.transport.Transport
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import net.dontdrinkandroot.acpagent.agent.*
import net.dontdrinkandroot.acpagent.config.*
import net.dontdrinkandroot.acpagent.llm.LlmClient
import net.dontdrinkandroot.acpagent.mcp.McpServerConnection
import net.dontdrinkandroot.acpagent.mcp.McpTool
import net.dontdrinkandroot.acpagent.mcp.connectMcpServer
import net.dontdrinkandroot.acpagent.mcp.createMcpClientInfo
import net.dontdrinkandroot.acpagent.mounts.resolveHostFacts
import net.dontdrinkandroot.acpagent.providerrouting.ProviderRouting
import net.dontdrinkandroot.acpagent.tools.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import kotlin.system.exitProcess

public fun main(args: Array<String>) {
    System.setProperty("org.slf4j.simpleLogger.logFile", "System.err")
    KotlinLoggingConfiguration.logStartupMessage = false
    val arguments = try {
        parseAgentArguments(args.toList())
    } catch (e: IllegalArgumentException) {
        // A mistyped argument must not silently run on the default profile (and the
        // removed launcher flags are not special-cased): fail loudly before any I/O.
        System.err.println("acp-agent: ${e.message}")
        exitProcess(2)
    }
    runAgent(arguments)
}

/**
 * Resolves the configuration from the launch cwd and runs the agent until the transport
 * closes. A broken config file (base or project overlay) is a startup input error: it is
 * reported as one `acp-agent: <message>` line and exits with code 2, the same shape as an
 * argument error - the file and JSON path must not be buried under a stack trace.
 */
public fun runAgent(arguments: AgentArguments = AgentArguments()) {
    val logger = KotlinLogging.logger {}

    // The pairing rule again, because this entry point is also called directly (tests, a future
    // launcher): a lone --consume-api-key must never delete the user's real key.
    try {
        arguments.requireConsumableKey()
    } catch (e: IllegalArgumentException) {
        System.err.println("acp-agent: ${e.message}")
        exitProcess(2)
    }

    val config = try {
        Config.load(
            profile = arguments.profile,
            warnings = { logger.warn { it } },
        )
    } catch (e: IllegalArgumentException) {
        // A broken config file (global or project overlay) is a startup input error, not a
        // crash: report it in the same one-line shape as an argument error instead of
        // burying the file and JSON path under a stack trace.
        System.err.println("acp-agent: ${e.message}")
        exitProcess(2)
    }
    // The container's supervisor starts the agent with --consume-api-key: the key file it
    // resolved lives in the supervisor's private config copy, so deleting it is what makes the
    // key unreachable for every process inside the container (one namespace). Logged by path,
    // never by value - and a key file that cannot be removed refuses startup naming it.
    if (arguments.consumeApiKey) {
        val keyFile = config.openRouterApiKeyFile
        if (keyFile == null) {
            System.err.println("acp-agent: --consume-api-key was given, but no API key file was resolved")
            exitProcess(1)
        }
        try {
            Files.delete(Path.of(keyFile))
        } catch (e: Exception) {
            System.err.println("acp-agent: cannot remove the consumed API key file '$keyFile': ${e.message}")
            exitProcess(1)
        }
        logger.info { "Consumed API key file '$keyFile'" }
    }

    val environment = System.getenv()
    val home = Path.of(System.getProperty("user.home"))
    val commandSandbox = if (arguments.noInnerSandbox) {
        CommandSandbox.disabled()
    } else {
        CommandSandbox.enabled(
            base = InnerSandboxBase(
                hostFacts = resolveHostFacts(environment, home),
                stateDir = stateHome(environment, home).resolve(APP_STATE_DIR).toString(),
                apiKeyFile = config.openRouterApiKeyFile,
                mountCaches = config.mountCaches,
            ),
            hostPath = environment["PATH"].orEmpty(),
        )
    }
    val sessionStore = SessionStore(arguments.profile)

    val localRegistry = ToolRegistry().apply { registerAll(localTools()) }

    suspend fun assembleSession(
        sessionId: SessionId,
        restored: SessionRecord?,
        parameters: SessionCreationParameters,
        replay: Boolean,
    ): AgentSessionImpl {
        // The session's workspace: the base for every path-scoped tool, the
        // working directory of `bash`/`run` and of stdio MCP servers (issue #74).
        val sessionCwd = restored?.cwd ?: parameters.cwd
        // The project overlay belongs to the *session's* directory, never to the
        // directory the client happened to launch the process in - JetBrains launches
        // every local agent inside its cache tree, where no project overlay exists.
        // Resolved before any host write, so a broken overlay fails the session
        // without leaving prepared artifacts behind (issue #97).
        val sessionConfig = config.withProjectOverlay(Path.of(sessionCwd), warnings = { logger.warn { it } })
        logger.info {
            sessionConfig.projectConfigFile?.let { "Project overlay '$it' applied to session $sessionId" }
                ?: "No project overlay in '$sessionCwd' (session $sessionId)"
        }
        // The project MCP declaration is resolved from the same session directory and before any
        // host write, so a malformed file fails this session only, leaving no prepared artifacts.
        val projectMcp = readProjectMcpConfig(Path.of(sessionCwd))
        logger.info {
            projectMcp?.let { "Project MCP file '${it.file}' applied to session $sessionId" }
                ?: "No project MCP file in '$sessionCwd' (session $sessionId)"
        }
        // Prepare (create + verify) the read-trusted scratch directory before
        // any other host write: a scratch directory that cannot be created or
        // verified refuses the session (issue #10), so the trust domain is never
        // widened silently and never silently narrowed.
        val scratchDir = prepareScratchDirectory(config.scratchDir)
        // The session's own /tmp directory and the process-wide mask source: both are prepared
        // here (assembly owns the host write), never by a composition - and only when the layer
        // is on, so a disabled run creates nothing it would not use.
        val sessionTempDir = if (commandSandbox.enabled) {
            prepareSessionTempDirectory(scratchDir, sessionId.value)
        } else {
            null
        }
        val emptyMaskFile = commandSandbox.prepareEmptyMask()
        val registry = ToolRegistry().apply {
            registerAll(localRegistry.all())
            registerAll(sessionTools(sessionCwd))
        }
        val connections = mutableListOf<McpServerConnection>()
        suspend fun closeConnections() = connections.forEach { connection -> runCatching { connection.close() } }
        suspend fun connect(server: McpServer) {
            val connection = connectMcpServer(server, createMcpClientInfo(), sessionCwd)
            runCatching { connection.listTools() }
                .onSuccess { tools ->
                    tools.forEach { tool ->
                        if (registry.get(tool.name) == null) {
                            registry.register(McpTool(connection, tool, config.mcpTrustAnnotations))
                        } else {
                            logger.warn {
                                "MCP server ${server.name} tool \"${tool.name}\" collides with an existing " +
                                        "tool and is ignored; existing tools cannot be shadowed by later MCP tools"
                            }
                        }
                    }
                }
                .onFailure { failure ->
                    runCatching { connection.close() }
                    throw failure
                }
            connections += connection
        }

        val clientServerNames = parameters.mcpServers.map { it.name }.toSet()
        val serversToConnect = buildList {
            addAll(parameters.mcpServers)
            projectMcp?.servers?.forEach { server ->
                if (server.name in clientServerNames) {
                    logger.warn {
                        "Project MCP server ${server.name} duplicates a client-declared server and is skipped"
                    }
                } else {
                    add(server)
                }
            }
        }
        serversToConnect.forEach { server ->
            runCatching {
                connect(server)
            }.onFailure {
                logger.warn(it) { "Failed to connect MCP server ${server.name}: ${it.message}" }
            }
        }
        val llm = LlmClient(
            apiKey = config.openRouterApiKey.value,
            baseUrl = config.openRouterBaseUrl,
        )
        val models = try {
            llm.fetchModels()
        } catch (e: Exception) {
            // The session never comes into existence, so the closeResources
            // closure of AgentSessionImpl can never run: close what was opened.
            closeConnections()
            llm.close()
            throw e
        }
        val providerRouting = ProviderRouting(config.autoThroughputSortingEnabled, llm)
        // Best-effort seed for the provider option (cached; re-read on model
        // switches). A failed feed only hides the option - unlike fetchModels,
        // whose failure aborts session creation.
        val initialProviderOptions = providerRouting.providersFor(initialModelId(restored, config))
        return AgentSessionImpl(
            sessionId = sessionId,
            cwd = sessionCwd,
            toolRegistry = registry,
            config = sessionConfig,
            scratchDir = scratchDir,
            commandSandbox = commandSandbox,
            sessionTempDir = sessionTempDir,
            emptyMaskFile = emptyMaskFile,
            llm = llm,
            providerRouting = providerRouting,
            initialProviderOptions = initialProviderOptions,
            todayProvider = ::isoDateToday,
            closeResources = {
                closeConnections()
                llm.close()
            },
            sessionStore = sessionStore,
            profile = arguments.profileName,
            restored = restored,
            replayOnLoad = replay,
            models = models,
        )
    }

    val sessionFactory = object : AgentSessionFactory {
        override suspend fun create(parameters: SessionCreationParameters): AgentSessionImpl =
            assembleSession(
                sessionId = SessionId(randomSessionId()),
                restored = null,
                parameters = parameters,
                replay = false
            )

        override suspend fun restore(
            record: SessionRecord,
            parameters: SessionCreationParameters,
            replay: Boolean
        ): AgentSessionImpl =
            assembleSession(
                sessionId = SessionId(record.sessionId),
                restored = record,
                parameters = parameters,
                replay = replay
            )
    }

    val agentSupport = AgentSupportImpl(sessionFactory, sessionStore)

    runBlocking {
        val transport = StdioTransport(
            this,
            Dispatchers.IO,
            flow {
                val reader = System.`in`.bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    emit(line)
                }
            },
            { line ->
                System.out.println(line)
            },
        )
        val protocol = Protocol(this, transport)
        Agent(protocol, agentSupport)
        protocol.start()

        while (transport.state.value != Transport.State.CLOSED) {
            delay(50)
        }
        // The client went away (typically: it closed our stdin). A turn may still
        // be running - the transport's read side hit EOF, not a cancel - so stop
        // it first, then flush every live session: the cancelled turn's own
        // persist races the JVM exit, the flush does not (issue #17).
        protocol.cancelPendingIncomingRequests(CancellationException("client closed the connection"))
        agentSupport.persistAllSessions()
        protocol.close()
    }
}

internal fun isoDateToday(): String = LocalDate.now().toString()
