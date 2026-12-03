package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Priority
import io.github.bigironcheems.kanal.Subscribe
import org.openjdk.jmh.annotations.*
import java.util.concurrent.TimeUnit

/**
 * Cost of the first registrations in a fresh JVM, which a steady-state benchmark cannot see.
 * [SubscribeUnsubscribeBenchmark] measures the warm path, where the per-method invoker factory is already cached
 * and the subscribe code is JIT-compiled. An application registering many distinct listener classes at startup
 * pays the cold cost instead.
 *
 * Every benchmark runs once per fork ([Mode.SingleShotTime], no warmup), so each sample is the first call of its
 * kind in a new JVM. Handler instances are created in setup, so class loading of the handler classes is not
 * attributed to the bus.
 *
 * - [firstLambdaSubscribe]: first function-style subscribe after bus construction. Control: the cold cost that
 *   does not involve method handles.
 * - [firstAnnotatedSubscribe]: first `@Subscribe` instance registration, including one-off method-handle and
 *   `LambdaMetafactory` initialization. Minus the control, this is the first-use overhead of annotated registration.
 * - [distinctAnnotatedSubscribes]: 15 registrations of distinct handler classes, reported per registration
 *   (`OperationsPerInvocation`). A sixteenth class is registered on a throwaway bus in setup, so the one-off costs
 *   are already paid and this is the marginal cost of one more class, still on cold JIT state. This is the number
 *   that matters for startup-heavy users.
 *
 * Results are single samples, so they are heavy-tailed; read the median and the range, and check for drift across
 * forks (the raw data is in fork order).
 */
@Suppress("unused")
@Warmup(iterations = 0)
@Measurement(iterations = 1)
@Fork(value = 30, warmups = 0)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class ColdSubscribeBenchmark {

    /** Fresh bus and handler instances; nothing registered yet. */
    @State(Scope.Benchmark)
    open class Cold {
        lateinit var bus: EventBus
        lateinit var handlers: List<Any>
        val sink = LongArray(1)
        var subscribed = 0

        /** Hook for [Warmed]; unannotated so JMH runs [setup] exactly once. */
        open fun prepare() {}

        @Setup(Level.Trial)
        fun setup() {
            bus = EventBus()
            sink[0] = 0
            subscribed = 0
            handlers = listOf(
                H0(sink),
                H1(sink),
                H2(sink),
                H3(sink),
                H4(sink),
                H5(sink),
                H6(sink),
                H7(sink),
                H8(sink),
                H9(sink),
                H10(sink),
                H11(sink),
                H12(sink),
                H13(sink),
                H14(sink),
                H15(sink)
            )
            prepare()
        }

        @TearDown(Level.Trial)
        fun teardown() {
            // Each handler increments the sink once per post, so a delivery count proves the registrations took effect.
            bus.post(ColdEvent())
            check(sink[0] == subscribed.toLong()) { "expected $subscribed deliveries, got ${sink[0]}" }
        }
    }

    /** As [Cold], but the first handler class has been registered on a separate bus, paying the one-off costs. */
    @State(Scope.Benchmark)
    open class Warmed : Cold() {
        override fun prepare() {
            val scratch = EventBus()
            scratch.subscribe(handlers[0])
            sink[0] = 0 // the scratch bus is never posted to, but keep the delivery count exact
        }
    }

    @Benchmark
    fun firstLambdaSubscribe(s: Cold) {
        s.bus.subscribe(ColdEvent::class.java, Priority.NORMAL) { _: Event -> s.sink[0]++ }
        s.subscribed = 1
    }

    @Benchmark
    fun firstAnnotatedSubscribe(s: Cold) {
        s.bus.subscribe(s.handlers[0])
        s.subscribed = 1
    }

    @Benchmark
    @OperationsPerInvocation(15)
    fun distinctAnnotatedSubscribes(s: Warmed) {
        for (i in 1..15) s.bus.subscribe(s.handlers[i])
        s.subscribed = 15
    }

    class ColdEvent : Event

    class H0(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H1(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H2(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H3(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H4(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H5(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H6(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H7(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H8(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H9(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H10(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H11(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H12(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H13(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H14(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }

    class H15(private val sink: LongArray) {
        @Subscribe
        fun on(e: ColdEvent) {
            sink[0]++
        }
    }
}
