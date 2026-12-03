package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Warm `post` cost when the first handler throws, against the same bus with no throwing handler.
 *
 * Exceptions never propagate out of `post`: the bus catches them and passes them to the exception
 * handler, then continues with the remaining handlers. This measures that path with a no-op exception
 * handler, so it excludes whatever a real handler would do with the error (the default prints a stack
 * trace).
 *
 * - [Mode.NONE]: no handler throws. The anchor.
 * - [Mode.PREALLOCATED]: the first handler throws one preallocated exception without a stack trace.
 *   Isolates the catch-and-route cost.
 * - [Mode.FRESH]: the first handler throws a new exception each time, which fills in a stack trace.
 *   This is what ordinary handler code does, so most of this row is JVM exception construction and
 *   not the bus.
 *
 * [handlerCount] handlers are registered; in the throwing modes the first one throws and the rest must
 * still run. The event is a single shared instance.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class ThrowingHandlerBenchmark {

    enum class Mode { NONE, PREALLOCATED, FRESH }

    @Param("NONE", "PREALLOCATED", "FRESH")
    var mode: Mode = Mode.NONE

    @Param("1", "4")
    var handlerCount: Int = 0

    private lateinit var bus: EventBus
    private val event = PlainEvent()
    private val caught = LongArray(1)
    private val hits = LongArray(1)

    @Setup(Level.Trial)
    fun setup() {
        bus = EventBus { _ -> caught[0]++ }
        when (mode) {
            Mode.NONE -> bus.subscribe(Counting(hits))
            Mode.PREALLOCATED -> bus.subscribe(ThrowsPreallocated(Quiet()))
            Mode.FRESH -> bus.subscribe(ThrowsFresh())
        }
        repeat(handlerCount - 1) { bus.subscribe(Counting(hits)) }
        bus.post(event)
    }

    @TearDown(Level.Trial)
    fun teardown() {
        if (mode == Mode.NONE) {
            check(caught[0] == 0L) { "unexpected exception" }
        } else {
            check(caught[0] > 1L) { "exceptions did not reach the exception handler" }
        }
        // The remaining handlers (or the only one, in NONE) must keep running after a throw.
        val expectedCounting = if (mode == Mode.NONE) handlerCount else handlerCount - 1
        if (expectedCounting > 0) check(hits[0] > 1L) { "handlers stopped running after a throw" }
    }

    @Benchmark
    fun post(bh: Blackhole) {
        bh.consume(bus.post(event))
    }

    class PlainEvent : Event

    /** Exception with no message formatting, suppression or stack trace. */
    class Quiet : RuntimeException("quiet", null, false, false)

    class Counting(private val hits: LongArray) {
        @Subscribe
        fun on(e: PlainEvent) {
            hits[0]++
        }
    }

    class ThrowsPreallocated(private val error: Quiet) {
        @Subscribe
        fun on(e: PlainEvent) {
            throw error
        }
    }

    class ThrowsFresh {
        @Subscribe
        fun on(e: PlainEvent) {
            throw IllegalStateException("handler failed")
        }
    }
}
