package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Measures the cost of the **first** `post` of a concrete event type on a bus ("cold": the dispatch
 * cache holds no entry for the type) against a **repeat** `post` on a bus whose cache is already
 * populated ("warm"), in the same harness.
 *
 * A cold post additionally resolves the dispatch list: the supertype walk, the merge of the matching
 * listener lists, the priority sort, and the insert into `dispatchCache`. The difference between the
 * two [cacheState] values is therefore the cost of dispatch-cache resolution and the cache-miss path.
 *
 * ### What is and is not measured
 * - Bus construction and subscription are **not** measured. [BATCH] fresh buses (one handler each) are
 *   built in an invocation-level setup; the timed region is only `post` on each of them.
 * - The handler is a no-op, so handler cost is identical across both states and cancels in the difference.
 * - Each bus is posted to once per invocation, so every measured post is cold (or, for `WARM`, a
 *   cache hit on a list populated by an untimed priming post in the same setup).
 * - Both states touch [BATCH] distinct buses, so CPU-cache locality effects apply to both; the `WARM`
 *   row is "cached dispatch list across many buses", not the single-bus steady state
 *   (see `PostThroughputBenchmark` for that).
 *
 * ### Why invocation-level setup is acceptable here
 * `Level.Invocation` is normally discouraged because JMH timestamps around every invocation. One
 * invocation here performs [BATCH] posts (`@OperationsPerInvocation`), so that overhead is amortised
 * below the measurement noise. The cost is untimed allocation pressure from building the buses, which
 * can add GC noise to the timed region; check with `-prof gc` when comparing results.
 *
 * Replaces the earlier version, which rebuilt the bus and re-subscribed inside the benchmark method and
 * so included construction, `subscribe`, and `LambdaMetafactory`-invoker lookup in the reported time.
 */
@Suppress("unused")
@State(Scope.Thread)
@Warmup(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(ColdDispatchBenchmark.BATCH)
open class ColdDispatchBenchmark {

    companion object {
        const val BATCH = 1024
    }

    // Event hierarchy

    open class BaseEvent : Event
    class ConcreteEvent : BaseEvent()

    enum class CacheState {
        /** First post on a fresh bus: the dispatch list must be resolved and cached. */
        COLD,

        /** Repeat post: the dispatch list was cached by an untimed priming post. */
        WARM
    }

    enum class HandlerType {
        /** Handler declared on the concrete event type (supertype walk finds 1 listening type). */
        EXACT,

        /** Handler declared on a superclass (walk finds the concrete type, then the listening supertype). */
        SUPERTYPE
    }

    @Param("COLD", "WARM")
    var cacheState: CacheState = CacheState.COLD

    @Param("EXACT", "SUPERTYPE")
    var handlerType: HandlerType = HandlerType.EXACT

    private val event = ConcreteEvent()
    private lateinit var buses: Array<EventBus>

    @Setup(Level.Invocation)
    fun setup() {
        buses = Array(BATCH) {
            EventBus().also { bus ->
                when (handlerType) {
                    HandlerType.EXACT -> bus.subscribe(ExactSub())
                    HandlerType.SUPERTYPE -> bus.subscribe(SuperSub())
                }
            }
        }
        if (cacheState == CacheState.WARM) {
            for (bus in buses) bus.post(event) // untimed priming post populates dispatchCache
        }
    }

    /** One `post` per prepared bus; reported per post. */
    @Benchmark
    fun post(bh: Blackhole) {
        val buses = buses
        for (i in 0 until BATCH) bh.consume(buses[i].post(event))
    }

    // Subscribers

    class ExactSub {
        @Subscribe
        fun on(e: ConcreteEvent) {
            // No-op: only dispatch cost is of interest, not handler execution.
        }
    }

    class SuperSub {
        @Subscribe
        fun on(e: BaseEvent) {
            // No-op: only dispatch cost is of interest, not handler execution.
        }
    }
}
