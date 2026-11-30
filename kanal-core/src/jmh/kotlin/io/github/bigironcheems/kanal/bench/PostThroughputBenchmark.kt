package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Measures warm `post` cost on a single-event-type bus as the number of registered handlers scales.
 *
 * - [busPost]: full bus dispatch of one event to [handlerCount] annotation-registered handlers.
 * - [directHandlerLoop]: an **idealised floor**: the same handler objects called directly in a loop,
 *   with no bus, no dispatch list, no invoker indirection. It is not an achievable target; the gap
 *   between the two is the total cost of dispatch (cache lookup, list iteration, invoker call,
 *   exception isolation) and shows how much of [busPost] is delivery machinery vs handler work.
 *
 * ### Handler work
 * Each handler increments a counter **on its own instance**. Handlers therefore do not serialise
 * through one shared memory location (a shared `event.count++` would form a dependent
 * load-add-store chain across handlers and inflate per-handler cost), and the stores cannot be
 * eliminated because the handler objects are reachable from the bus. The event is a single shared
 * immutable instance, so no allocation is measured.
 *
 * Replaces the earlier `directCall` baseline, which only read a field (`bh.consume(event.count)`) and
 * so reported ~0.8 ns for every handler count; it was not a baseline for dispatch.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class PostThroughputBenchmark {

    /** Number of listeners subscribed before each trial. */
    @Param("1", "4", "16", "64")
    var handlerCount: Int = 0

    private lateinit var bus: EventBus
    private lateinit var handlers: Array<CountingSubscriber>
    private val event = PlainEvent()

    @Setup(Level.Trial)
    fun setup() {
        handlers = Array(handlerCount) { CountingSubscriber() }
        bus = EventBus()
        for (handler in handlers) bus.subscribe(handler)
        bus.post(event) // populate the dispatch cache so measurements are warm
    }

    /** Full bus dispatch to [handlerCount] handlers. */
    @Benchmark
    fun busPost(bh: Blackhole) {
        bh.consume(bus.post(event))
    }

    /** Idealised floor: the same handlers invoked directly. See the class documentation. */
    @Benchmark
    fun directHandlerLoop() {
        val handlers = handlers
        for (handler in handlers) handler.on(event)
    }

    class PlainEvent : Event

    class CountingSubscriber {
        @JvmField
        var hits = 0L

        @Subscribe
        fun on(e: PlainEvent) {
            hits++
        }
    }
}
