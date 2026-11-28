package io.github.bigironcheems.kanal.coroutines.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import io.github.bigironcheems.kanal.coroutines.postSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Compares per-post cost across the posting APIs, at [handlerCount] handlers:
 *
 * - [syncPost]: plain synchronous `post`; baseline with no coroutine machinery.
 * - [suspendPostCallerContext]: `postSuspend` with the default (caller) context; the common usage.
 *   No dispatcher change, so no thread hop.
 * - [suspendPostUnconfined]: `postSuspend` on [Dispatchers.Unconfined]; switches dispatcher but runs
 *   inline on the calling thread.
 * - [suspendPostDefault]: `postSuspend` on [Dispatchers.Default]; includes the hop to the default
 *   pool and the resume back on the caller's event loop.
 * - [asyncPost]: `postAsync` on a virtual-thread executor, joined; reference for the async path.
 *
 * ### Why the suspend variants run in batches
 * `postSuspend` can only be called from a coroutine, and the JMH thread is not one. The earlier version
 * wrapped **every** call in its own `runBlocking`, so each reported number included creating and
 * tearing down an event loop. Now each invocation enters one `runBlocking` and performs [BATCH]
 * `postSuspend` calls inside it (`@OperationsPerInvocation`), so the bridge cost is amortised to
 * `1/BATCH` of one event loop and the result is per `postSuspend`.
 *
 * Handlers increment a counter on their own instance and the event is a single shared immutable
 * instance, so no allocation or shared-field serialisation is measured.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, warmups = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class PostSuspendBenchmark {

    companion object {
        /** `postSuspend` calls per invocation, per `runBlocking`. */
        const val BATCH = 128
    }

    @Param("1", "4", "16")
    var handlerCount: Int = 0

    private lateinit var bus: EventBus
    private lateinit var asyncBus: EventBus
    private lateinit var asyncExecutor: ExecutorService
    private val event = BenchEvent()

    @Setup(Level.Trial)
    fun setup() {
        bus = EventBus()
        asyncExecutor = Executors.newVirtualThreadPerTaskExecutor()
        asyncBus = EventBus(asyncExecutor)
        repeat(handlerCount) {
            bus.subscribe(CountingSub())
            asyncBus.subscribe(CountingSub())
        }
        // warm dispatch caches
        bus.post(event)
        runBlocking { bus.postSuspend(event) }
        asyncBus.postAsync(event).join()
    }

    @TearDown(Level.Trial)
    fun teardown() {
        asyncExecutor.shutdown()
    }

    /** Baseline: plain synchronous post, no coroutines. */
    @Benchmark
    fun syncPost(bh: Blackhole) {
        bh.consume(bus.post(event))
    }

    /** `postSuspend` with the caller's context: no dispatcher change, no thread hop. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    fun suspendPostCallerContext(bh: Blackhole) = runBlocking {
        repeat(BATCH) { bh.consume(bus.postSuspend(event)) }
    }

    /** `postSuspend` on [Dispatchers.Unconfined]: dispatcher switch, but inline on the calling thread. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    fun suspendPostUnconfined(bh: Blackhole) = runBlocking {
        repeat(BATCH) { bh.consume(bus.postSuspend(event, Dispatchers.Unconfined)) }
    }

    /** `postSuspend` on [Dispatchers.Default]: hop to the default pool and back to the caller's loop. */
    @Benchmark
    @OperationsPerInvocation(BATCH)
    fun suspendPostDefault(bh: Blackhole) = runBlocking {
        repeat(BATCH) { bh.consume(bus.postSuspend(event, Dispatchers.Default)) }
    }

    /** `postAsync` on a virtual-thread executor, blocked on with `join()`; reference for the async path. */
    @Benchmark
    fun asyncPost(bh: Blackhole) {
        bh.consume(asyncBus.postAsync(event).join())
    }

    class BenchEvent : Event

    class CountingSub {
        @JvmField
        var hits = 0L

        @Subscribe
        fun on(e: BenchEvent) {
            hits++
        }
    }
}
