package atc

import kotlinx.coroutines.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FileLoaderTest {
    private val held = mutableSetOf<String>()
    private val fetched = mutableListOf<String>()
    /** Every fetch waits for this. */
    private val gate = CompletableDeferred<Unit>()
    private var broken = false

    /** Like the page's scope: a plain Job, which a failing child would cancel. */
    private fun TestScope.page() = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())

    private fun loader(scope: CoroutineScope) = FileLoader(scope, { it in held }) { path ->
        fetched += path
        gate.await()
        check(!broken) { "$path: 500" }
        held += path
    }

    @Test fun heldPathsAreNotFetched() = runTest {
        held += "a"
        gate.complete(Unit)
        val page = page()
        loader(page).load(listOf("a", "b"))
        assertEquals(listOf("b"), fetched)
        page.cancel()
    }

    @Test fun concurrentLoadsShareOneFetch() = runTest {
        val page = page()
        val files = loader(page)
        val first = launch { files.load(listOf("a")) }
        val second = launch { files.load(listOf("a")) }
        runCurrent()
        assertEquals(listOf("a"), fetched)
        gate.complete(Unit)
        joinAll(first, second)
        assertEquals(listOf("a"), fetched)
        page.cancel()
    }

    @Test fun aCancelledWaiterStopsNeitherTheOtherNorTheDownload() = runTest {
        val page = page()
        val files = loader(page)
        val first = launch { files.load(listOf("a")) }
        val second = launch { files.load(listOf("a")) }
        runCurrent()
        first.cancel()
        runCurrent()
        assertFalse(second.isCompleted)
        gate.complete(Unit)
        second.join()
        assertFalse(second.isCancelled)
        assertTrue("a" in held)
        assertEquals(listOf("a"), fetched)
        page.cancel()
    }

    @Test fun aFailureReachesTheCallerAndIsTriedAgain() = runTest {
        val page = page()
        val files = loader(page)
        gate.complete(Unit)
        broken = true
        assertFailsWith<IllegalStateException> { files.load(listOf("a")) }
        assertTrue(page.isActive)
        broken = false
        files.load(listOf("a"))
        assertTrue("a" in held)
        assertEquals(listOf("a", "a"), fetched)
        page.cancel()
    }
}
