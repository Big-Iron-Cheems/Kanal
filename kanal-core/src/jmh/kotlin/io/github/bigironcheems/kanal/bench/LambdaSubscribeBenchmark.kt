package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Priority
import io.github.bigironcheems.kanal.TypedEventBus
import io.github.bigironcheems.kanal.subscribe
import io.github.bigironcheems.kanal.typed
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Measures registering and cancelling a lambda handler through the raw [EventBus] vs the
 * [TypedEventBus] adapter.
 *
 * Each operation is `subscribe(lambda)` followed by `Subscription.cancel()` on a bus that is created
 * once per iteration, so:
 * - bus construction is **not** in the timed region (the earlier version built a new bus, and for the
 *   typed variant a new typed wrapper, on every operation, so most of the reported time was
 *   construction);
 * - the listener list stays at constant size, so cost does not drift with accumulated handlers.
 *
 * Registration and cancellation are not separable in this design (see
 * [SubscribeUnsubscribeBenchmark] for why); the reported time is the **pair**. The lambda is
 * non-capturing, so lambda allocation is not part of the cost.
 *
 * The typed variant differs from the raw one only by the adapter's `subscribe` path, so the difference
 * between the two benchmarks is the typed-adapter overhead on registration.
 */
@Suppress("unused")
@State(Scope.Thread)
@Warmup(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 8, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 2, warmups = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class LambdaSubscribeBenchmark {

    sealed interface BenchEvent : Event
    class ConcreteBenchEvent : BenchEvent

    private lateinit var bus: EventBus
    private lateinit var typedBus: TypedEventBus<BenchEvent>

    @Setup(Level.Iteration)
    fun setup() {
        bus = EventBus()
        typedBus = EventBus().typed<BenchEvent>()
    }

    /** Subscribe then cancel a lambda via the raw bus. */
    @Benchmark
    fun subscribeCancelLambdaUntyped(bh: Blackhole) {
        val sub = bus.subscribe<ConcreteBenchEvent>(Priority.NORMAL) { }
        sub.cancel()
        bh.consume(sub)
    }

    /** Subscribe then cancel a lambda via the typed bus. */
    @Benchmark
    fun subscribeCancelLambdaTyped(bh: Blackhole) {
        val sub = typedBus.subscribe<ConcreteBenchEvent>(Priority.NORMAL) { }
        sub.cancel()
        bh.consume(sub)
    }
}
