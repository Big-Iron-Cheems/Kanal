package io.github.bigironcheems.kanal.coroutines.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.coroutines.nextEvent
import io.github.bigironcheems.kanal.coroutines.nextEventOrNull
import io.github.bigironcheems.kanal.isListening
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Measures the cost of one `nextEvent` / `nextEventOrNull` round: await, event posted, resumed, and
 * (for the hit variants) the subscription removed again.
 *
 * - [nextEventNoFilter]: plain `nextEvent`.
 * - [nextEventWithPredicate]: predicate that matches the first event.
 * - [nextEventWithPredicateSkip]: predicate that rejects the first event and matches the second. A
 *   rejected event simply returns from the handler (the same subscription stays in place); there is no
 *   re-subscription, so this isolates the cost of a predicate miss plus one extra `post`.
 * - [nextEventOrNullHit]: `nextEventOrNull` that is satisfied before its timeout.
 * - [nextEventOrNullMiss]: `nextEventOrNull` that times out. **The score is dominated by the timeout
 *   itself** (1 ms) plus scheduler wake-up latency; read it as "timeout overshoot = score - 1 ms", not as
 *   library overhead.
 *
 * ### Structure
 * Each invocation enters one `runBlocking` and performs [BATCH] rounds inside it
 * (`@OperationsPerInvocation`), so the bridge cost is amortised and the result is per round. The earlier
 * version entered a new `runBlocking` per round.
 *
 * The awaiting coroutine is started with [CoroutineStart.UNDISPATCHED], which runs it inline up to its
 * first suspension; `nextEvent` has subscribed by the time `async` returns, so no readiness barrier
 * (`CompletableDeferred`, `yield`) is needed.
 *
 * ### Isolation and cleanup
 * The bus is created per iteration and per state instance, so nothing carries over between
 * benchmarks or iterations. After every iteration the bus must have no listener left
 * ([verifyNoLeakedHandlers]); a `nextEvent` that leaks its subscription fails the run. The earlier
 * version shared one bus across every operation, and since `nextEvent` used to leak its handler on
 * success, handlers accumulated for the whole iteration.
 */
@Suppress("unused")
@State(Scope.Thread)
@Warmup(iterations = 5, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 6, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 2, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class NextEventBenchmark {

    companion object {
        /** Rounds per invocation for the hit variants. */
        const val BATCH = 128

        /** Rounds per invocation for the timeout variant; each round waits ~1 ms. */
        const val MISS_BATCH = 16
    }

    private lateinit var bus: EventBus
    private val matchingEvent = BenchEvent(value = 200)
    private val nonMatchingEvent = BenchEvent(value = 50)

    @Setup(Level.Iteration)
    fun setup() {
        bus = EventBus()
    }

    @TearDown(Level.Iteration)
    fun verifyNoLeakedHandlers() {
        check(!bus.isListening<BenchEvent>()) { "nextEvent left a handler registered" }
    }

    /** Plain `nextEvent`. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    fun nextEventNoFilter(bh: Blackhole) = runBlocking {
        repeat(BATCH) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { bus.nextEvent<BenchEvent>() }
            bh.consume(bus.post(matchingEvent))
            bh.consume(deferred.await())
        }
    }

    /** `nextEvent` with a predicate that matches the first event. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    fun nextEventWithPredicate(bh: Blackhole) = runBlocking {
        repeat(BATCH) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { bus.nextEvent<BenchEvent> { it.value > 100 } }
            bh.consume(bus.post(matchingEvent))
            bh.consume(deferred.await())
        }
    }

    /** `nextEvent` with a predicate that rejects the first event and matches the second. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    fun nextEventWithPredicateSkip(bh: Blackhole) = runBlocking {
        repeat(BATCH) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { bus.nextEvent<BenchEvent> { it.value > 100 } }
            bh.consume(bus.post(nonMatchingEvent))
            bh.consume(bus.post(matchingEvent))
            bh.consume(deferred.await())
        }
    }

    /** `nextEventOrNull` satisfied before its timeout. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    fun nextEventOrNullHit(bh: Blackhole) = runBlocking {
        repeat(BATCH) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { bus.nextEventOrNull<BenchEvent>(5.seconds) }
            bh.consume(bus.post(matchingEvent))
            bh.consume(deferred.await())
        }
    }

    /** `nextEventOrNull` that times out after 1 ms; dominated by the timeout, see the class documentation. */
    @Benchmark
    @OperationsPerInvocation(MISS_BATCH)
    fun nextEventOrNullMiss(bh: Blackhole) = runBlocking {
        repeat(MISS_BATCH) { bh.consume(bus.nextEventOrNull<BenchEvent>(1.milliseconds)) }
    }

    class BenchEvent(val value: Int = 0) : Event
}
