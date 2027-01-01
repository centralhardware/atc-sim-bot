package atc

import kotlinx.coroutines.*

/**
 * Fetches files not yet held, each once: callers wanting the same path share its request. A request runs in [scope], so
 * a caller that stops waiting doesn't stop it; a failed one is thrown to its callers and tried again by the next load.
 * For one thread only.
 */
class FileLoader(private val scope: CoroutineScope, private val has: (String) -> Boolean, private val fetch: suspend (String) -> Unit) {
    private val inFlight = mutableMapOf<String, Deferred<Result<Unit>>>()

    suspend fun load(paths: List<String>) {
        paths.filterNot(has).map(::request).awaitAll().forEach { it.getOrThrow() }
    }

    // a failure is a value: a failing async would cancel [scope], and everything else running in it
    private fun request(path: String): Deferred<Result<Unit>> = inFlight[path] ?: scope.async(start = CoroutineStart.LAZY) {
        try { Result.success(fetch(path)) }
        catch (e: CancellationException) { throw e }
        catch (e: Throwable) { Result.failure(e) }
        finally { inFlight.remove(path) }
    }.also { inFlight[path] = it; it.start() }
}
