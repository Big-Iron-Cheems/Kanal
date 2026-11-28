package io.github.bigironcheems.kanal.coroutines.bench

import java.util.concurrent.atomic.AtomicLong

/**
 * Lets a benchmark wait until an asynchronous consumer (a flow collector, a `suspendHandler`
 * coroutine) has observed every event of a batch, so each invocation is self-contained and leaves no
 * backlog behind for the next one.
 *
 * The consumer calls [onDelivered] once per event. The benchmark thread posts a batch, then calls
 * [awaitMore] with the batch size. If delivery stalls (for example because a flow's bounded buffer
 * dropped an event) [awaitMore] throws instead of hanging, so an invalid run fails loudly.
 */
internal class DeliveryCounter {
    private val delivered = AtomicLong()

    /** Total events awaited so far; touched only by the benchmark thread. */
    private var awaited = 0L

    fun onDelivered() {
        delivered.incrementAndGet()
    }

    /** Spins until [count] more events than previously awaited have been delivered. */
    fun awaitMore(count: Int, timeoutMillis: Long = 5_000) {
        val target = awaited + count
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (delivered.get() < target) {
            check(System.nanoTime() < deadline) {
                "delivery stalled: ${delivered.get()} of $target events observed (dropped or lost?)"
            }
            Thread.onSpinWait()
        }
        awaited = target
    }
}
