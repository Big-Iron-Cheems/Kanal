package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.*
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Warm `post` cost when nothing is listening for the event, against one listener as an anchor.
 *
 * This is the price of having a bus on a hot path that mostly has no subscribers.
 * - [State.NO_LISTENERS]: a bus that never had a subscription.
 * - [State.OTHER_TYPE]: a bus whose only listener is for an unrelated event type.
 * - [State.CANCELLED]: a bus whose only listener for the posted type was cancelled.
 * - [State.ONE_HANDLER]: one live listener; the anchor for reading the three rows above.
 *
 * Every state posts once before measurement so a cached (empty) dispatch list can be used if the bus
 * keeps one; the benchmark reports whatever the bus does on a repeated post of the same type.
 * The event is a single shared instance, so no allocation is measured.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class EmptyDispatchBenchmark {

    enum class State { NO_LISTENERS, OTHER_TYPE, CANCELLED, ONE_HANDLER }

    @Param("NO_LISTENERS", "OTHER_TYPE", "CANCELLED", "ONE_HANDLER")
    var state: State = State.NO_LISTENERS

    private lateinit var bus: EventBus
    private val event = PlainEvent()
    private val hits = LongArray(1)

    @Setup(Level.Trial)
    fun setup() {
        bus = EventBus()
        when (state) {
            State.NO_LISTENERS -> Unit
            State.OTHER_TYPE -> bus.subscribe<OtherEvent> { hits[0]++ }
            State.CANCELLED -> bus.subscribe<PlainEvent>(Priority.NORMAL) { hits[0]++ }.cancel()
            State.ONE_HANDLER -> bus.subscribe(Handler(hits))
        }
        bus.post(event)
    }

    @TearDown(Level.Trial)
    fun teardown() {
        if (state == State.ONE_HANDLER) {
            check(hits[0] > 1L) { "the handler stopped receiving events" }
        } else {
            check(hits[0] == 0L) { "a handler ran in state $state" }
        }
        check((state == State.ONE_HANDLER) == bus.isListening(PlainEvent::class.java)) {
            "listening state does not match $state"
        }
    }

    @Benchmark
    fun post(bh: Blackhole) {
        bh.consume(bus.post(event))
    }

    class PlainEvent : Event
    class OtherEvent : Event

    class Handler(private val hits: LongArray) {
        @Subscribe
        fun on(e: PlainEvent) {
            hits[0]++
        }
    }
}
