package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Warm `post` cost to 16 handlers as the number of distinct handler **classes** among them grows.
 *
 * [distinctClasses] of 1 reproduces the single-class setup used by the other post benchmarks: the
 * dispatch call site sees one receiver type and the JIT can inline it. At 2 the site is bimorphic; from
 * 3 up it is megamorphic and the call stays an indirect call. Real applications register many
 * different handler classes, so the rows above 1 are the more representative ones.
 *
 * - [busPost]: full bus dispatch.
 * - [interfaceLoop]: the same handler objects called through a shared interface in a plain loop. Its
 *   call site becomes megamorphic at the same point, so it is the floor for each row, not just for row 1.
 *
 * Handler `i` is an instance of class `H(i % distinctClasses)`; each handler increments a counter on its
 * own instance. The classes are identical apart from their names. The event is a single shared
 * instance, so no allocation is measured.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class HeterogeneousHandlersBenchmark {

    companion object {
        const val HANDLERS = 16
    }

    /** Number of distinct handler classes among the [HANDLERS] handlers. */
    @Param("1", "2", "4", "8", "16")
    var distinctClasses: Int = 0

    private lateinit var bus: EventBus
    private lateinit var sinks: Array<Sink>
    private val event = HetEvent()

    @Setup(Level.Trial)
    fun setup() {
        sinks = Array(HANDLERS) { i -> create(i % distinctClasses) }
        bus = EventBus()
        for (sink in sinks) bus.subscribe(sink)
        bus.post(event) // populate the dispatch cache
        check(sinks.all { it.hits() == 1L }) { "handler not registered" }
    }

    @TearDown(Level.Trial)
    fun teardown() {
        check(sinks.all { it.hits() > 1L }) { "handlers stopped receiving events" }
    }

    @Benchmark
    fun busPost(bh: Blackhole) {
        bh.consume(bus.post(event))
    }

    @Benchmark
    fun interfaceLoop() {
        val sinks = sinks
        val event = event
        for (sink in sinks) sink.hit(event)
    }

    private fun create(k: Int): Sink = when (k) {
        0 -> H0()
        1 -> H1()
        2 -> H2()
        3 -> H3()
        4 -> H4()
        5 -> H5()
        6 -> H6()
        7 -> H7()
        8 -> H8()
        9 -> H9()
        10 -> H10()
        11 -> H11()
        12 -> H12()
        13 -> H13()
        14 -> H14()
        15 -> H15()
        else -> error("no handler class $k")
    }

    class HetEvent : Event

    interface Sink {
        fun hit(e: HetEvent)
        fun hits(): Long
    }

    class H0 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H1 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H2 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H3 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H4 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H5 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H6 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H7 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H8 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H9 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H10 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H11 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H12 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H13 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H14 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }

    class H15 : Sink {
        private var count = 0L

        @Subscribe
        fun on(e: HetEvent) {
            count++
        }

        override fun hit(e: HetEvent) = on(e)

        override fun hits() = count
    }
}
