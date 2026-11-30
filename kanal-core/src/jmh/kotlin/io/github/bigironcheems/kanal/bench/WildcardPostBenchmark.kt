package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Priority
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Measures `post` cost with typed handlers, wildcard (`subscribeAll`) handlers, and a mix, at an
 * **equal total handler count** so the three scenarios are directly comparable per handler.
 *
 * Parameterised by [totalHandlers]; every scenario dispatches to exactly that many handlers:
 *
 * - [wildcardOnly]: [totalHandlers] wildcard handlers.
 * - [typedOnly]: [totalHandlers] typed handlers.
 * - [mixedTypedAndWildcard]: half typed (at [Priority.NORMAL]), half wildcard, with the wildcards
 *   alternating between [Priority.HIGHEST] and [Priority.LOWEST] so they interleave around the typed
 *   handlers in the merged, priority-sorted dispatch list.
 *
 * Comparing the mixed row with the other two at the same [totalHandlers] shows whether merging typed
 * and wildcard handlers into one list costs anything beyond the handler count itself.
 *
 * ### Equivalent work
 * - All handlers are registered through the same lambda path, as `(Event) -> Unit`
 *   (`subscribe(eventClass, priority, handler)` for typed, `subscribeAll` for wildcard), so the
 *   invocation mechanism is identical. The reified `subscribe<T> { }` helper is deliberately not
 *   used: it adds a cast wrapper around the handler that the wildcard path does not have.
 * - Each handler increments a counter on its own instance, so handlers do not serialise through a
 *   shared field, and there is no per-handler cast of the event.
 * - A single shared event instance is posted, so no allocation is measured in any scenario.
 *
 * Earlier versions registered typed handlers through annotation scanning and wildcard handlers as
 * lambdas (different invocation paths), allocated a new event per operation, and built the mixed bus
 * with `handlerCount/2 + 1` wildcards at each priority, i.e. more handlers than the parameter
 * claimed (3 total for `handlerCount = 1`, 130 for 64).
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class WildcardPostBenchmark {

    /** Total number of handlers each scenario dispatches to. Even, so the mixed split is exact. */
    @Param("2", "4", "16", "64")
    var totalHandlers: Int = 0

    private lateinit var busWildcardOnly: EventBus
    private lateinit var busTypedOnly: EventBus
    private lateinit var busMixed: EventBus

    private val event = BenchEvent()

    @Setup(Level.Trial)
    fun setup() {
        busWildcardOnly = EventBus()
        busTypedOnly = EventBus()
        busMixed = EventBus()

        repeat(totalHandlers) { i -> busWildcardOnly.addWildcard(i) }
        repeat(totalHandlers) { busTypedOnly.addTyped() }

        val typed = totalHandlers / 2
        val wildcard = totalHandlers - typed
        repeat(typed) { busMixed.addTyped() }
        repeat(wildcard) { i -> busMixed.addWildcard(i) }

        // Populate dispatch caches so measurements are warm.
        busWildcardOnly.post(event)
        busTypedOnly.post(event)
        busMixed.post(event)
    }

    private fun EventBus.addTyped() {
        val counter = Counter()
        subscribe(BenchEvent::class.java, Priority.NORMAL) { _: Event -> counter.hits++ }
    }

    /** Wildcards alternate HIGHEST / LOWEST so they interleave around NORMAL typed handlers. */
    private fun EventBus.addWildcard(index: Int) {
        val counter = Counter()
        val priority = if (index % 2 == 0) Priority.HIGHEST else Priority.LOWEST
        subscribeAll(priority) { counter.hits++ }
    }

    @Benchmark
    fun wildcardOnly(bh: Blackhole) {
        bh.consume(busWildcardOnly.post(event))
    }

    @Benchmark
    fun typedOnly(bh: Blackhole) {
        bh.consume(busTypedOnly.post(event))
    }

    @Benchmark
    fun mixedTypedAndWildcard(bh: Blackhole) {
        bh.consume(busMixed.post(event))
    }

    class BenchEvent : Event

    class Counter {
        @JvmField
        var hits = 0L
    }
}
