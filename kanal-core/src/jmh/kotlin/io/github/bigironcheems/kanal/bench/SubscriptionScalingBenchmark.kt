package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.*
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * How the cost of changing the subscription set grows with the number of handlers already registered
 * for the same event type ([existing]).
 *
 * - [subscribeCancel]: register one more handler and cancel it. Both steps run under the bus lock and
 *   copy the handler list, and evict the cached dispatch list.
 * - [subscribeCancelThenPost]: the same, then post once. The post rebuilds the evicted dispatch list
 *   (merge and sort), so this is the cost a plugin load or unload imposes on the next event.
 * - [postOnly]: a warm post with [existing] handlers, with no mutation. The anchor: subtract it from
 *   [subscribeCancelThenPost] to isolate mutation plus rebuild.
 *
 * Handlers are lambdas, so the cost is not mixed with annotated-handler registration. All handlers
 * share one priority.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class SubscriptionScalingBenchmark {

    /** Handlers already registered for the event type. */
    @Param("1", "16", "256", "4096")
    var existing: Int = 0

    private lateinit var bus: EventBus
    private val event = PlainEvent()
    private val hits = LongArray(1)
    private val handler: (Event) -> Unit = { _ -> hits[0]++ }

    @Setup(Level.Trial)
    fun setup() {
        bus = EventBus()
        repeat(existing) { bus.subscribe<PlainEvent> { hits[0]++ } }
        bus.post(event)
        check(hits[0] == existing.toLong()) { "handlers not registered" }
    }

    @TearDown(Level.Trial)
    fun teardown() {
        check(hits[0] >= existing.toLong()) { "handlers stopped receiving events" }
        check(bus.isListening(PlainEvent::class.java)) { "the registered handlers are gone" }
    }

    @Benchmark
    fun subscribeCancel(bh: Blackhole) {
        val s: Subscription = bus.subscribe(PlainEvent::class.java, Priority.NORMAL, handler)
        s.cancel()
        bh.consume(s)
    }

    @Benchmark
    fun subscribeCancelThenPost(bh: Blackhole) {
        val s: Subscription = bus.subscribe(PlainEvent::class.java, Priority.NORMAL, handler)
        s.cancel()
        bh.consume(bus.post(event))
    }

    @Benchmark
    fun postOnly(bh: Blackhole) {
        bh.consume(bus.post(event))
    }

    class PlainEvent : Event
}
