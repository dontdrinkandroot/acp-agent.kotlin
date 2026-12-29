package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import net.dontdrinkandroot.acpagent.mounts.RealHostProbes
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * The deadline of one command view composition: the walk has its own time budget
 * ([MAX_EXCLUDED_WALK_MILLIS]); this outer bound covers a single host query that never returns
 * (a stalled mount), which no budget inside the walk can interrupt.
 */
internal const val VIEW_COMPOSITION_DEADLINE_MILLIS: Long = 15_000L

/**
 * The worker pool is bounded, so a dead mount cannot leak a thread per command; it is larger
 * than one so concurrent sessions compose in parallel instead of queueing behind a long walk.
 */
private const val VIEW_COMPOSITION_WORKERS = 4

private val viewWorkerCounter = AtomicInteger(0)

private val sharedViewExecutor: Executor = Executors.newFixedThreadPool(
    VIEW_COMPOSITION_WORKERS,
    ThreadFactory { runnable ->
        Thread(runnable, "ddr-acp-sandbox-view-${viewWorkerCounter.incrementAndGet()}").apply { isDaemon = true }
    },
)

/**
 * Composes the command view off the protocol handler dispatcher and under a deadline.
 *
 * The ACP SDK serves every request and notification on one serialized dispatcher, and the
 * composition walks host trees with blocking `Files` calls. Running it there would freeze
 * `session/cancel`, `/info` and every other session while a large or stalled tier is walked;
 * a coroutine timeout cannot stop a blocking syscall either. So the composition runs as a plain
 * task on a private daemon pool and the caller awaits the answer with [withTimeoutOrNull]:
 *
 * - a query that exceeds [deadlineMillis] fails the command with an [InnerSandboxException]
 *   naming the deadline and the startup escape; the stuck worker is abandoned (a leaked daemon
 *   thread, bounded by the pool);
 * - an exception thrown by the composition propagates unchanged;
 * - cancelling the caller ends the wait promptly with the cancellation;
 * - a full pool queues the task, and the queued composition still expires at the deadline.
 */
internal class SandboxViewComposer(
    private val deadlineMillis: Long = VIEW_COMPOSITION_DEADLINE_MILLIS,
    private val executor: Executor = sharedViewExecutor,
    private val composeView: (InnerSandboxBase, InnerSandboxSession) -> InnerSandboxView =
        { base, session -> composeInnerSandboxView(base, session, RealHostProbes()) },
) {

    suspend fun compose(base: InnerSandboxBase, session: InnerSandboxSession): InnerSandboxView {
        val answer = CompletableDeferred<InnerSandboxView>()
        executor.execute {
            try {
                answer.complete(composeView(base, session))
            } catch (failure: Throwable) {
                answer.completeExceptionally(failure)
            }
        }
        return withTimeoutOrNull(deadlineMillis) { answer.await() }
            ?: throw InnerSandboxException(
                "the command view for '${session.cwd}' was not composed within ${durationText(deadlineMillis)}: " +
                        "a host directory of the view did not answer (a stalled mount or an unreadable tier). " +
                        "Narrow the permission tiers or exclude the tree with an .aiignore rule, " +
                        "or start the agent with --no-sandbox."
            )
    }
}
