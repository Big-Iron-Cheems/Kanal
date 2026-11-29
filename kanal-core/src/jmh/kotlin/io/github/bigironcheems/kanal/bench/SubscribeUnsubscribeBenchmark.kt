package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import org.openjdk.jmh.annotations.*
import java.util.concurrent.TimeUnit

/**
 * Measures annotation-based subscription cost, separating **real registration** from the
 * **idempotent no-op** path.
 *
 * `EventBus.subscribe(subscriber)` deduplicates by subscriber identity and method: subscribing an
 * already-registered subscriber does the reflective handler scan but registers nothing. The earlier
 * version of this benchmark cycled through a fixed pool of 1000 instances, so after the first 1000
 * operations of every iteration it was measuring the no-op path while being named as registration.
 *
 * ### Real registration and removal
 * - [subscribeThenUnsubscribeInstance] / [subscribeThenUnsubscribeStatic]: each operation registers
 *   the handler and removes it again, so every operation performs a real registration (including
 *   the `CopyOnWriteArrayList` insert and cache invalidation) and a real removal, and the listener
 *   list size is constant. Registration and removal are **not** separable here: measuring
 *   registration alone would require the list to grow, and `insertSorted` plus copy-on-write make
 *   the cost depend on list size (that belongs to a subscription-scaling benchmark).
 *
 * ### Idempotent re-subscription
 * - [resubscribeInstanceAlreadyRegistered] / [resubscribeStaticAlreadyRegistered]: the subscriber
 *   is registered in setup, so each operation is the dedup path: reflective scan of the subscriber
 *   class, taking the registration lock, and an identity-map lookup. No listener is added.
 *
 * ### Warm vs cold
 * The `LambdaMetafactory` invoker cache is shared and persists, so after warmup all results are the
 * **warm** path. First-subscription cost per method is not measured here.
 */
@Suppress("unused")
@State(Scope.Thread)
@Warmup(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class SubscribeUnsubscribeBenchmark {

    private lateinit var bus: EventBus
    private lateinit var registeredBus: EventBus
    private val instance = InstanceSub()

    /** Already registered on [registeredBus] in setup; used by the idempotent-path benchmarks. */
    private val alreadyRegistered = InstanceSub()

    @Setup(Level.Iteration)
    fun setup() {
        bus = EventBus()
        registeredBus = EventBus()
        registeredBus.subscribe(alreadyRegistered)
        registeredBus.subscribeStatic(StaticSub::class.java)
    }

    // Real registration + removal

    @Benchmark
    fun subscribeThenUnsubscribeInstance(): EventBus {
        bus.subscribe(instance)
        bus.unsubscribe(instance)
        return bus
    }

    @Benchmark
    fun subscribeThenUnsubscribeStatic(): EventBus {
        bus.subscribeStatic(StaticSub::class.java)
        bus.unsubscribeStatic(StaticSub::class.java)
        return bus
    }

    // Idempotent no-op path

    @Benchmark
    fun resubscribeInstanceAlreadyRegistered(): EventBus {
        registeredBus.subscribe(alreadyRegistered)
        return registeredBus
    }

    @Benchmark
    fun resubscribeStaticAlreadyRegistered(): EventBus {
        registeredBus.subscribeStatic(StaticSub::class.java)
        return registeredBus
    }

    class BenchEvent : Event

    class InstanceSub {
        @Subscribe
        fun on(e: BenchEvent) {
            // No-op: only registration cost is of interest, not handler execution.
        }
    }

    object StaticSub {
        @JvmStatic
        @Subscribe
        fun on(e: BenchEvent) {
            // No-op: only registration cost is of interest, not handler execution.
        }
    }
}
