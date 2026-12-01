package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.*
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

/**
 * Warm `post` cost to [handlerCount] handlers, by the way the handlers were registered.
 *
 * The handler body is identical in every case: increment a counter owned by that handler. Only the
 * route from the dispatch list to that body differs:
 * - [Path.ANNOTATED]: `subscribe(Any)` on an object with an `@Subscribe` method.
 * - [Path.FUNCTION]: the `(Event) -> Unit` overload, a lambda that does not cast.
 * - [Path.CONSUMER]: the `Consumer<T>` overload (the Java-style overload), which wraps the handler
 *   in a cast.
 * - [Path.REIFIED]: the Kotlin `subscribe<T> { }` extension, which wraps the handler in a cast.
 *
 * Every path registers [handlerCount] handlers of **one class** with distinct captured state, so the
 * dispatch call site sees one receiver type and no two handlers share a memory location. Heterogeneous
 * handler classes are measured separately (`HeterogeneousHandlersBenchmark`).
 *
 * Purpose: other post benchmarks register handlers in different ways, so their per-handler costs are
 * not comparable until the cost of the registration route itself is known.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class RegistrationPathBenchmark {

    enum class Path { ANNOTATED, FUNCTION, CONSUMER, REIFIED }

    @Param("ANNOTATED", "FUNCTION", "CONSUMER", "REIFIED")
    var path: Path = Path.ANNOTATED

    @Param("1", "4", "16")
    var handlerCount: Int = 0

    private lateinit var bus: EventBus
    private lateinit var counters: Array<Counter>
    private val event = PlainEvent()

    @Setup(Level.Trial)
    fun setup() {
        bus = EventBus()
        counters = Array(handlerCount) { Counter() }
        for (c in counters) {
            when (path) {
                Path.ANNOTATED -> bus.subscribe(AnnotatedHandler(c))
                Path.FUNCTION -> {
                    val handler: (Event) -> Unit = { _ -> c.hits++ }
                    bus.subscribe(PlainEvent::class.java, Priority.NORMAL, handler)
                }

                Path.CONSUMER -> bus.subscribe(
                    PlainEvent::class.java,
                    Priority.NORMAL,
                    Consumer<PlainEvent> { _ -> c.hits++ },
                )

                Path.REIFIED -> bus.subscribe<PlainEvent> { c.hits++ }
            }
        }
        bus.post(event) // populate the dispatch cache
        check(counters.all { it.hits == 1L }) { "handler not registered for path $path" }
    }

    @TearDown(Level.Trial)
    fun teardown() {
        check(counters.all { it.hits > 1L }) { "handlers stopped receiving events for path $path" }
    }

    @Benchmark
    fun post(bh: Blackhole) {
        bh.consume(bus.post(event))
    }

    class PlainEvent : Event

    class Counter {
        @JvmField
        var hits = 0L
    }

    class AnnotatedHandler(private val counter: Counter) {
        @Subscribe
        fun on(e: PlainEvent) {
            counter.hits++
        }
    }
}
