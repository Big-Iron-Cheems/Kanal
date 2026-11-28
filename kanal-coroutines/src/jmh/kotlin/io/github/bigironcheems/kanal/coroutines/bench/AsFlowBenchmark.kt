package io.github.bigironcheems.kanal.coroutines.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import io.github.bigironcheems.kanal.coroutines.asFlow
import io.github.bigironcheems.kanal.isListening
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Measures the costs of [asFlow], with no per-operation `runBlocking`:
 *
 * - [directSubscribe]: [eventCount] posts to a plain `@Subscribe` handler; the raw dispatch baseline
 *   for the same batch size as [flowDelivery].
 * - [asFlowSubscribeCancel]: starting a flow collector and cancelling it; registration plus cleanup.
 *   No events are posted.
 * - [flowDelivery]: post [eventCount] events to a bus with an active collector, then wait until the
 *   collector has observed all of them. This is post + `trySend` + hand-off to the collector +
 *   `onEach`, for a batch of [eventCount].
 *
 * ### Subscribe + cancel
 * The collector is launched in a [Dispatchers.Unconfined] scope, so `asFlow` registers its handler and
 * cancellation unregisters it on the calling thread, synchronously. No `runBlocking` or `join()` is
 * needed; the benchmark asserts the job is complete after `cancel()` and fails if not. The earlier
 * version wrapped every operation in `runBlocking`, which dominated the reported ~7 µs.
 *
 * ### Delivery
 * The earlier `postToActiveFlow` posted into a collector running on another thread without waiting, at
 * nanosecond rate. `asFlow` uses a bounded buffer (64) and silently drops events when it is full, so
 * after the first few invocations that benchmark was timing a failed `trySend`, not delivery. Here every
 * batch is fully observed by the collector before the next begins (`DeliveryCounter`), the batch size
 * stays below the buffer capacity, and a dropped event makes the wait time out and fail the run.
 *
 * Events are a single shared immutable instance and handlers count on their own instance.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, warmups = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class AsFlowBenchmark {

    /** Events per invocation for [directSubscribe] and [flowDelivery]; must stay below the flow buffer (64). */
    @Param("1", "4", "16")
    var eventCount: Int = 0

    private lateinit var baselineBus: EventBus
    private lateinit var subscribeBus: EventBus
    private lateinit var subscribeScope: CoroutineScope
    private lateinit var activeFlowBus: EventBus
    private lateinit var activeFlowScope: CoroutineScope
    private lateinit var deliveryCounter: DeliveryCounter

    private val event = BenchEvent()

    @Setup(Level.Trial)
    fun setupTrial() {
        baselineBus = EventBus()
        baselineBus.subscribe(BaselineSub())
        baselineBus.post(event)
    }

    @Setup(Level.Iteration)
    fun setupIteration() {
        subscribeBus = EventBus()
        subscribeScope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())

        deliveryCounter = DeliveryCounter()
        activeFlowBus = EventBus()
        activeFlowScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        activeFlowBus.asFlow<BenchEvent>()
            .onEach { deliveryCounter.onDelivered() }
            .launchIn(activeFlowScope)

        // asFlow registers its handler inside the collector coroutine: wait until it is registered.
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!activeFlowBus.isListening<BenchEvent>()) {
            check(System.nanoTime() < deadline) { "flow collector did not register in time" }
            Thread.onSpinWait()
        }
    }

    @TearDown(Level.Iteration)
    fun teardownIteration() {
        activeFlowScope.cancel()
        subscribeScope.cancel()
    }

    /** Baseline: [eventCount] posts to a plain synchronous `@Subscribe` handler. */
    @Benchmark
    fun directSubscribe(bh: Blackhole) {
        repeat(eventCount) { bh.consume(baselineBus.post(event)) }
    }

    /** Start a flow collector and cancel it: subscription registration plus cleanup. No events posted. */
    @Benchmark
    fun asFlowSubscribeCancel(bh: Blackhole) {
        val job = subscribeBus.asFlow<BenchEvent>().launchIn(subscribeScope)
        job.cancel()
        check(job.isCompleted) { "collector did not complete synchronously on Unconfined" }
        bh.consume(job)
    }

    /** Post [eventCount] events to an active collector and wait until it has observed all of them. */
    @Benchmark
    fun flowDelivery(bh: Blackhole) {
        repeat(eventCount) { bh.consume(activeFlowBus.post(event)) }
        deliveryCounter.awaitMore(eventCount)
    }

    class BenchEvent : Event

    class BaselineSub {
        @JvmField
        var hits = 0L

        @Subscribe
        fun on(e: BenchEvent) {
            hits++
        }
    }
}
