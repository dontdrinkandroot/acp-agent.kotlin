package net.dontdrinkandroot.acpagent.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.dontdrinkandroot.acpagent.mounts.HostFacts
import net.dontdrinkandroot.acpagent.spec.Pins
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.test.*

/**
 * The bounded, off-handler composition of the command view: a blocking host query must neither
 * occupy the protocol handler's single-threaded dispatcher nor outlive its deadline (issue #106).
 * Composition itself is a fixture lambda; no sandbox process is started.
 */
@Pins("inner-sandbox", "The view is composed per command without writing to the host")
class SandboxViewComposerTest {

    private val base = InnerSandboxBase(
        hostFacts = HostFacts(home = "/fixtures/home"),
        stateDir = "/fixtures/state/ddr-acp-agent",
        apiKeyFile = null,
        mountCaches = true,
    )

    private val session = InnerSandboxSession(
        cwd = "/fixtures/project",
        readableDirectories = emptyList(),
        writableDirectories = emptyList(),
        scratchDir = "/fixtures/scratch",
        tempDir = "/fixtures/scratch/tmp/sess",
        emptyMaskFile = "/fixtures/state/ddr-acp-agent/empty-mask",
    )

    private fun view() = InnerSandboxView("/fixtures/project", emptyList(), emptyMap(), emptyList())

    private fun singleComposerThread(): Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "test-view-composer").apply { isDaemon = true }
    }

    @Test
    fun `the caller's single-threaded dispatcher stays free while composition blocks`() = runBlocking {
        val release = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        val executor = singleComposerThread()
        try {
            val composer = SandboxViewComposer(deadlineMillis = 5_000, executor = executor) { _, _ ->
                started.complete(Unit)
                release.await()
                view()
            }
            val handler = Dispatchers.Default.limitedParallelism(1)
            val composition = async(handler) { composer.compose(base, session) }
            started.await()
            // A second job on the same serialized dispatcher must still be served while the
            // composition worker is blocked.
            val answered = withTimeout(1_000) { withContext(handler) { "answered" } }
            assertEquals("answered", answered)
            release.countDown()
            assertEquals(view().cwd, composition.await().cwd)
        } finally {
            release.countDown()
            (executor as ExecutorService).shutdownNow()
        }
    }

    @Test
    fun `a blocking composition expires at the deadline and names the escape`() = runBlocking {
        val release = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        val executor = singleComposerThread()
        try {
            val composer = SandboxViewComposer(deadlineMillis = 100, executor = executor) { _, _ ->
                started.complete(Unit)
                release.await()
                view()
            }
            val call = async { assertFailsWith<InnerSandboxException> { composer.compose(base, session) } }
            started.await()
            val failure = withTimeout(5_000) { call.await() }
            assertTrue(failure.message!!.contains(session.cwd), failure.message)
            assertTrue(failure.message!!.contains("100 ms"), failure.message)
            assertTrue(failure.message!!.contains("--no-sandbox"), failure.message)
        } finally {
            release.countDown()
            (executor as ExecutorService).shutdownNow()
        }
    }

    @Test
    fun `a composition failure propagates with its type and message`() = runBlocking {
        val executor = singleComposerThread()
        try {
            val broken = ExclusionWalkException("the exclusion walk of '/tier' exceeded its bound of 10 entries")
            val composer = SandboxViewComposer(deadlineMillis = 5_000, executor = executor) { _, _ -> throw broken }
            val failure = assertFailsWith<ExclusionWalkException> { composer.compose(base, session) }
            assertEquals(broken.message, failure.message)
        } finally {
            (executor as ExecutorService).shutdownNow()
        }
    }

    @Test
    fun `cancelling the caller ends the wait promptly while the composition stays blocked`() = runBlocking {
        val release = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        val executor = singleComposerThread()
        try {
            val composer = SandboxViewComposer(deadlineMillis = 60_000, executor = executor) { _, _ ->
                started.complete(Unit)
                release.await()
                view()
            }
            val call = launch(Dispatchers.Default) { composer.compose(base, session) }
            started.await()
            withTimeout(1_000) { call.cancelAndJoin() }
            assertTrue(call.isCancelled, "cancellation must end the composition wait, not the deadline")
        } finally {
            release.countDown()
            (executor as ExecutorService).shutdownNow()
        }
    }
}
