package com.skydive.mobile.system

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Result returned by [A11yReadGate] wrapping Accessibility binder reads.
 * When a target app wedges its binder past [A11yReadGate.timeoutMs], [degraded] is `true`
 * and [value] falls back to the last known healthy cached snapshot (if any).
 */
data class A11yReadResult<T>(
    val value: T?,
    val degraded: Boolean,
    val fromCache: Boolean,
    val timedOut: Boolean,
    val poolExhausted: Boolean = false,
    val elapsedMs: Long = 0L,
    val error: Throwable? = null,
)

/**
 * Runtime health metrics for [A11yReadGate].
 */
data class A11yReadGateMetrics(
    val totalReads: Long,
    val cacheFallbacks: Long,
    val timeouts: Long,
    val poolRejections: Long,
    val activeWorkers: Int,
)

/**
 * Single-flight, bounded daemon executor protecting Accessibility tree reads against wedged
 * target app binders (e.g., frozen WebView / deadlocked UI thread).
 *
 * Design invariants:
 * - Bounded pool of at most [maxWorkers] (default 8) daemon threads; idle workers time out cleanly.
 * - Single-flight coalescing prevents concurrent callers from flooding a slow binder.
 * - Hard [timeoutMs] (default 1500ms) ceiling returns the cached value with `degraded = true`
 *   instead of hanging the agent loop indefinitely.
 * - If all [maxWorkers] slots are wedged, new calls fail fast to cache with `poolExhausted = true`
 *   without spawning unbounded threads.
 */
class A11yReadGate<T>(
    val maxWorkers: Int = DEFAULT_MAX_WORKERS,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    init {
        require(maxWorkers >= 1) { "maxWorkers must be >= 1" }
        require(timeoutMs >= 1L) { "timeoutMs must be >= 1" }
    }

    private class InFlightCall<T>(
        val seq: Long,
        val future: CompletableFuture<T>,
    )

    private data class CachedEntry<T>(
        val seq: Long,
        val value: T?,
    )

    private val threadCounter = AtomicInteger(0)
    private val activeWorkerCount = AtomicInteger(0)
    private val sequenceCounter = AtomicLong(0L)
    private val totalReads = AtomicLong(0L)
    private val cacheFallbacks = AtomicLong(0L)
    private val timeouts = AtomicLong(0L)
    private val poolRejections = AtomicLong(0L)

    private val lastCached = AtomicReference<CachedEntry<T>?>(null)
    private val inFlight = AtomicReference<InFlightCall<T>?>(null)

    private val executor: ThreadPoolExecutor = ThreadPoolExecutor(
        maxWorkers,
        maxWorkers,
        WORKER_KEEP_ALIVE_SECONDS,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { runnable ->
            Thread(runnable, "aero-a11y-read-${threadCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        },
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    /**
     * Blocking read with single-flight coalescing and hard [timeoutMs] fallback to cache.
     */
    fun readBlocking(readBlock: () -> T): A11yReadResult<T> {
        val startedAt = clockMs()
        totalReads.incrementAndGet()

        val call = acquireOrStartCall(readBlock)
            ?: return buildPoolExhaustedFallback(startedAt)

        return try {
            val value = call.future.get(timeoutMs, TimeUnit.MILLISECONDS)
            A11yReadResult(
                value = value,
                degraded = false,
                fromCache = false,
                timedOut = false,
                elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
            )
        } catch (_: TimeoutException) {
            onTimedOut(call, startedAt)
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            onReadFailure(cause, startedAt)
        }
    }

    /**
     * Suspending read with single-flight coalescing and non-blocking [timeoutMs] timeout.
     */
    suspend fun read(readBlock: () -> T): A11yReadResult<T> {
        val startedAt = clockMs()
        totalReads.incrementAndGet()

        val call = acquireOrStartCall(readBlock)
            ?: return buildPoolExhaustedFallback(startedAt)

        var completedError: Throwable? = null
        val completedOutcome: Box<T>? = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                call.future.whenComplete { value, error ->
                    if (cont.isActive) {
                        if (error != null) {
                            completedError = error.cause ?: error
                            cont.resume(null)
                        } else {
                            cont.resume(Box(value))
                        }
                    }
                }
            }
        }

        if (completedOutcome != null) {
            return A11yReadResult(
                value = completedOutcome.value,
                degraded = false,
                fromCache = false,
                timedOut = false,
                elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
            )
        }

        val err = completedError
        if (err != null) {
            return onReadFailure(err, startedAt)
        }

        return onTimedOut(call, startedAt)
    }

    fun cachedValue(): T? = lastCached.get()?.value

    fun updateCache(value: T) {
        updateCacheIfNewer(sequenceCounter.incrementAndGet(), value)
    }

    fun clearCache() {
        val seq = sequenceCounter.incrementAndGet()
        lastCached.set(CachedEntry(seq, null))
    }

    fun activeWorkersCount(): Int = activeWorkerCount.get()

    fun metrics(): A11yReadGateMetrics = A11yReadGateMetrics(
        totalReads = totalReads.get(),
        cacheFallbacks = cacheFallbacks.get(),
        timeouts = timeouts.get(),
        poolRejections = poolRejections.get(),
        activeWorkers = activeWorkerCount.get(),
    )

    fun shutdown() {
        inFlight.set(null)
        runCatching { executor.shutdownNow() }
    }

    private fun acquireOrStartCall(readBlock: () -> T): InFlightCall<T>? {
        while (true) {
            val existing = inFlight.get()
            if (existing != null && !existing.future.isDone) {
                return existing
            }
            val callSeq = sequenceCounter.incrementAndGet()
            val candidate = InFlightCall(callSeq, CompletableFuture<T>())
            if (inFlight.compareAndSet(existing, candidate)) {
                try {
                    executor.execute {
                        activeWorkerCount.incrementAndGet()
                        try {
                            val result = readBlock()
                            updateCacheIfNewer(candidate.seq, result)
                            candidate.future.complete(result)
                        } catch (t: Throwable) {
                            candidate.future.completeExceptionally(t)
                        } finally {
                            activeWorkerCount.decrementAndGet()
                            inFlight.compareAndSet(candidate, null)
                        }
                    }
                    return candidate
                } catch (_: RejectedExecutionException) {
                    inFlight.compareAndSet(candidate, null)
                    poolRejections.incrementAndGet()
                    return null
                }
            }
        }
    }

    private fun updateCacheIfNewer(seq: Long, value: T) {
        while (true) {
            val current = lastCached.get()
            if (current != null && current.seq > seq) {
                return
            }
            if (lastCached.compareAndSet(current, CachedEntry(seq, value))) {
                return
            }
        }
    }

    private fun onTimedOut(call: InFlightCall<T>, startedAt: Long): A11yReadResult<T> {
        timeouts.incrementAndGet()
        cacheFallbacks.incrementAndGet()
        // Detach the wedged call from single-flight so subsequent probes can try a fresh worker slot
        // while the wedged worker remains bounded within maxWorkers.
        inFlight.compareAndSet(call, null)
        val cached = cachedValue()
        return A11yReadResult(
            value = cached,
            degraded = true,
            fromCache = cached != null,
            timedOut = true,
            elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
        )
    }

    private fun onReadFailure(error: Throwable, startedAt: Long): A11yReadResult<T> {
        cacheFallbacks.incrementAndGet()
        val cached = cachedValue()
        return A11yReadResult(
            value = cached,
            degraded = true,
            fromCache = cached != null,
            timedOut = false,
            elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
            error = error,
        )
    }

    private fun buildPoolExhaustedFallback(startedAt: Long): A11yReadResult<T> {
        cacheFallbacks.incrementAndGet()
        val cached = cachedValue()
        return A11yReadResult(
            value = cached,
            degraded = true,
            fromCache = cached != null,
            timedOut = false,
            poolExhausted = true,
            elapsedMs = (clockMs() - startedAt).coerceAtLeast(0L),
        )
    }

    private class Box<T>(val value: T)

    companion object {
        const val DEFAULT_MAX_WORKERS = 8
        const val DEFAULT_TIMEOUT_MS = 1_500L
        private const val WORKER_KEEP_ALIVE_SECONDS = 30L
    }
}
