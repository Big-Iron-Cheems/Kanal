package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Cancellable
import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import io.github.bigironcheems.kanal.Priority
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Compares dispatch cost for cancellable events:
 * - [postNotCancelled]; all N handlers run.
 * - [postCancelledAtFirst]; the first (highest-priority) handler cancels, remaining N-1 are skipped.
 *
 * A single event instance is reused and reset (two plain stores) before every post, so no allocation is
 * measured, consistent with `PostThroughputBenchmark`. Handlers count on their own instance rather than on
 * the event, so they do not serialise through one shared field. Both scenarios do identical per-op work
 * apart from the cancellation itself.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, warmups = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class CancellablePostBenchmark {

    @Param("1", "4", "16", "64")
    var handlerCount: Int = 0

    private lateinit var busNormal: EventBus
    private lateinit var busCancelled: EventBus
    private val event = CancellableTestEvent()

    @Setup(Level.Trial)
    fun setup() {
        busNormal = EventBus()
        busCancelled = EventBus()

        // Normal bus: only counting handlers
        repeat(handlerCount) { busNormal.subscribe(CountingSub()) }

        // Cancelled bus: one high-priority canceller, rest are counting handlers
        busCancelled.subscribe(CancellerSub())
        repeat(handlerCount) { busCancelled.subscribe(CountingSub()) }
    }

    @Benchmark
    fun postNotCancelled(bh: Blackhole) {
        val e = event
        e.isCancelled = false
        bh.consume(busNormal.post(e))
    }

    @Benchmark
    fun postCancelledAtFirst(bh: Blackhole) {
        val e = event
        e.isCancelled = false
        bh.consume(busCancelled.post(e))
    }

    class CancellableTestEvent : Event, Cancellable {
        override var isCancelled = false
    }

    class CountingSub {
        @JvmField
        var hits = 0L

        @Subscribe
        fun on(e: CancellableTestEvent) {
            hits++
        }
    }

    class CancellerSub {
        @Subscribe(priority = Priority.HIGHEST)
        fun on(e: CancellableTestEvent) {
            e.cancel()
        }
    }
}
