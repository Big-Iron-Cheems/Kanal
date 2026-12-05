package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Warm `post` cost when consecutive posts alternate between [types] different event classes, with the
 * handler counts given by [shape].
 *
 * The other post benchmarks send one event class, so the dispatch cache lookup, the event class
 * profile and the handler call site never change between posts. Here posts cycle through the types in
 * round-robin order, which is the pattern of a bus carrying several kinds of events.
 *
 * - [busPost]: full bus dispatch.
 * - [interfaceLoop]: the same handler objects called through a shared interface, cycling the same way.
 *   Its call site sees the same receiver mix, so it is the floor for each row.
 *
 * [Shape.MIXED] gives every odd-numbered event class a second handler (another instance of the same
 * class), so the bus carries event types with one and with two handlers, as a real bus usually does. The
 * dispatch lists of the two kinds can be different `List` implementations, which is why this is measured
 * separately; it has no effect when [types] is 1.
 *
 * Handler `i` is an instance of class `IH(i)` and handles only event class `IE(i)`; each increments a
 * counter on its own instance. [types] is a power of two so the rotation is a mask. The events are
 * preallocated, so no allocation is measured.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class InterleavedEventTypesBenchmark {

    /** Number of distinct event classes posted in rotation. Must be a power of two, at most 16. */
    @Param("1", "2", "4", "8", "16")
    var types: Int = 0

    enum class Shape { ONE, MIXED }

    /** `ONE`: one handler per event class. `MIXED`: odd-numbered classes have two. */
    @Param("ONE", "MIXED")
    var shape: Shape = Shape.ONE

    private lateinit var bus: EventBus
    private lateinit var events: Array<Event>
    private lateinit var sinks: Array<Sink>
    private lateinit var extras: Array<Sink?>
    private var mask = 0
    private var cursor = 0

    @Setup(Level.Trial)
    fun setup() {
        require(types in 1..16 && types and (types - 1) == 0) { "types must be a power of two up to 16" }
        mask = types - 1
        cursor = 0
        events = Array(types) { createEvent(it) }
        sinks = Array(types) { createSink(it) }
        extras = Array(types) { if (shape == Shape.MIXED && it % 2 == 1) createSink(it) else null }
        bus = EventBus()
        for (sink in sinks) bus.subscribe(sink)
        for (extra in extras) if (extra != null) bus.subscribe(extra)
        for (event in events) bus.post(event) // populate the dispatch cache for every type
        check(sinks.all { it.hits() == 1L } && extras.all { it == null || it.hits() == 1L }) {
            "handler not registered"
        }
    }

    @TearDown(Level.Trial)
    fun teardown() {
        check(sinks.all { it.hits() > 1L } && extras.all { it == null || it.hits() > 1L }) {
            "handlers stopped receiving events"
        }
    }

    @Benchmark
    fun busPost(bh: Blackhole) {
        val i = cursor
        cursor = (i + 1) and mask
        bh.consume(bus.post(events[i]))
    }

    @Benchmark
    fun interfaceLoop() {
        val i = cursor
        cursor = (i + 1) and mask
        sinks[i].hit(events[i])
        val extra = extras[i]
        extra?.hit(events[i])
    }

    private fun createEvent(k: Int): Event = when (k) {
        0 -> IE0()
        1 -> IE1()
        2 -> IE2()
        3 -> IE3()
        4 -> IE4()
        5 -> IE5()
        6 -> IE6()
        7 -> IE7()
        8 -> IE8()
        9 -> IE9()
        10 -> IE10()
        11 -> IE11()
        12 -> IE12()
        13 -> IE13()
        14 -> IE14()
        15 -> IE15()
        else -> error("unsupported")
    }

    private fun createSink(k: Int): Sink = when (k) {
        0 -> IH0()
        1 -> IH1()
        2 -> IH2()
        3 -> IH3()
        4 -> IH4()
        5 -> IH5()
        6 -> IH6()
        7 -> IH7()
        8 -> IH8()
        9 -> IH9()
        10 -> IH10()
        11 -> IH11()
        12 -> IH12()
        13 -> IH13()
        14 -> IH14()
        15 -> IH15()
        else -> error("unsupported")
    }

    interface Sink {
        fun hit(e: Event)
        fun hits(): Long
    }

    class IE0 : Event
    class IE1 : Event
    class IE2 : Event
    class IE3 : Event
    class IE4 : Event
    class IE5 : Event
    class IE6 : Event
    class IE7 : Event
    class IE8 : Event
    class IE9 : Event
    class IE10 : Event
    class IE11 : Event
    class IE12 : Event
    class IE13 : Event
    class IE14 : Event
    class IE15 : Event

    class IH0 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE0) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH1 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE1) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH2 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE2) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH3 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE3) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH4 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE4) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH5 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE5) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH6 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE6) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH7 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE7) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH8 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE8) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH9 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE9) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH10 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE10) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH11 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE11) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH12 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE12) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH13 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE13) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH14 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE14) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }

    class IH15 : Sink {
        private var n = 0L

        @Subscribe
        fun on(e: IE15) {
            n++
        }

        override fun hit(e: Event) {
            n++
        }

        override fun hits(): Long = n
    }
}
