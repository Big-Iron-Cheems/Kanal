package io.github.bigironcheems.kanal.coroutines.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import io.github.bigironcheems.kanal.coroutines.SuspendHandlerBehaviour
import io.github.bigironcheems.kanal.coroutines.suspendHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Measures `post` to handlers registered with [suspendHandler] under each [SuspendHandlerBehaviour],
 * **including the execution of the launched handlers**, in bounded batches, and reports how much work
 * was actually executed vs. discarded.
 *
 * Each invocation posts [BATCH] events, then waits on a barrier until the single-thread handler
 * executor has finished everything that was launched, so no backlog survives into the next invocation.
 * The result is per posted event. The earlier version posted continuously at nanosecond rate onto the
 * single-thread executor without waiting: `Parallel` queued an unbounded number of coroutines (so the
 * measurement depended on queue growth and GC), and for `DiscardIfBusy` / `ReplaceLatest` it silently
 * did far less work than the number of posts implied.
 *
 * ### Barrier
 * The barrier is a no-op task submitted to the same single-thread executor the handlers run on. The
 * executor is FIFO and handler bodies do not suspend, so when the barrier returns every launched
 * coroutine has completed (or, if cancelled before it started, has been skipped). Its cost
 * (a few microseconds) is amortised over [BATCH] posts.
 *
 * ### Work accounting
 * Auxiliary counters, reported per iteration by JMH next to the timing, show for each behaviour:
 * - `attempts`: handler invocations the bus delivered to the suspend handlers (`BATCH x handlerCount` per
 *   invocation);
 * - `executed`: handler bodies that actually ran;
 * - `notExecuted`: `attempts - executed`, i.e. work discarded by `DiscardIfBusy` or cancelled by
 *   `ReplaceLatest` before it ran.
 *
 * A benchmark score is only comparable between behaviours together with these counters:
 * `DiscardIfBusy` and `ReplaceLatest` can show a lower time per post precisely because they did less
 * work. `Parallel` must execute every attempt; the benchmark fails if it does not.
 *
 * - [baselineDirectSubscribe]: plain synchronous `@Subscribe` handler with the same counter and the
 *   same batch loop (no barrier needed); the delta isolates coroutine launch and execution cost.
 *
 * The event is a single shared immutable instance. [handlerCount] controls how many suspend handlers
 * are registered per bus.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 8, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 10, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(SuspendHandlerThroughputBenchmark.BATCH)
open class SuspendHandlerThroughputBenchmark {

    companion object {
        /** Posts per invocation. Large enough to amortise the barrier; bounds the backlog to BATCH x handlerCount. */
        const val BATCH = 512
    }

    @Param("1", "4")
    var handlerCount: Int = 0

    private lateinit var parallelBus: EventBus
    private lateinit var discardBus: EventBus
    private lateinit var replaceBus: EventBus
    private lateinit var baselineBus: EventBus
    private lateinit var supervisorJob: Job
    private lateinit var scope: CoroutineScope
    private lateinit var executor: ExecutorService

    private val parallelExecuted = AtomicLong()
    private val discardExecuted = AtomicLong()
    private val replaceExecuted = AtomicLong()
    private val baselineExecuted = AtomicLong()
    private val event = BenchEvent()

    /** Work-accounting counters, reported by JMH as secondary results (summed per iteration). */
    @State(Scope.Thread)
    @AuxCounters(AuxCounters.Type.EVENTS)
    open class Accounting {
        @JvmField
        var attempts = 0L

        @JvmField
        var executed = 0L

        @JvmField
        var notExecuted = 0L

        @Setup(Level.Iteration)
        fun reset() {
            attempts = 0
            executed = 0
            notExecuted = 0
        }

        fun record(attempted: Long, ran: Long) {
            attempts += attempted
            executed += ran
            notExecuted += attempted - ran
        }
    }

    @Setup(Level.Trial)
    fun setup() {
        executor = Executors.newSingleThreadExecutor()
        supervisorJob = SupervisorJob()
        scope = CoroutineScope(executor.asCoroutineDispatcher() + supervisorJob)

        parallelBus = EventBus()
        discardBus = EventBus()
        replaceBus = EventBus()
        baselineBus = EventBus()

        repeat(handlerCount) {
            parallelBus.suspendHandler<BenchEvent>(
                behaviour = SuspendHandlerBehaviour.Parallel,
                scope = scope
            ) { parallelExecuted.incrementAndGet() }

            discardBus.suspendHandler<BenchEvent>(
                behaviour = SuspendHandlerBehaviour.DiscardIfBusy,
                scope = scope
            ) { discardExecuted.incrementAndGet() }

            replaceBus.suspendHandler<BenchEvent>(
                behaviour = SuspendHandlerBehaviour.ReplaceLatest,
                scope = scope
            ) { replaceExecuted.incrementAndGet() }

            baselineBus.subscribe(BaselineSub(baselineExecuted))
        }

        // warm dispatch caches, then drain so no priming work is in flight
        parallelBus.post(event)
        discardBus.post(event)
        replaceBus.post(event)
        baselineBus.post(event)
        barrier()
        parallelExecuted.set(0)
        discardExecuted.set(0)
        replaceExecuted.set(0)
        baselineExecuted.set(0)
    }

    @TearDown(Level.Trial)
    fun teardown() {
        supervisorJob.cancel()
        executor.shutdown()
    }

    /** Waits until everything already queued on the handler executor has run. */
    private fun barrier() {
        executor.submit { }.get()
    }

    /** Posts [BATCH] events to [bus], drains, and returns how many handler bodies ran. */
    private fun postBatch(bus: EventBus, executed: AtomicLong, bh: Blackhole): Long {
        val before = executed.get()
        repeat(BATCH) { bh.consume(bus.post(event)) }
        barrier()
        return executed.get() - before
    }

    /** Baseline: plain synchronous handler with the same counter; no coroutines, no barrier. */
    @Benchmark
    fun baselineDirectSubscribe(bh: Blackhole) {
        repeat(BATCH) { bh.consume(baselineBus.post(event)) }
    }

    /** [SuspendHandlerBehaviour.Parallel]: a new coroutine per event; every attempt must execute. */
    @Benchmark
    fun parallelDispatch(bh: Blackhole, accounting: Accounting) {
        val attempted = BATCH.toLong() * handlerCount
        val ran = postBatch(parallelBus, parallelExecuted, bh)
        check(ran == attempted) { "Parallel executed $ran of $attempted attempts" }
        accounting.record(attempted, ran)
    }

    /** [SuspendHandlerBehaviour.DiscardIfBusy]: skips an event while the previous coroutine is active. */
    @Benchmark
    fun discardIfBusyDispatch(bh: Blackhole, accounting: Accounting) {
        accounting.record(BATCH.toLong() * handlerCount, postBatch(discardBus, discardExecuted, bh))
    }

    /** [SuspendHandlerBehaviour.ReplaceLatest]: cancels the previous coroutine and launches a new one. */
    @Benchmark
    fun replaceLatestDispatch(bh: Blackhole, accounting: Accounting) {
        accounting.record(BATCH.toLong() * handlerCount, postBatch(replaceBus, replaceExecuted, bh))
    }

    class BenchEvent : Event

    class BaselineSub(private val executed: AtomicLong) {
        @Subscribe
        fun on(e: BenchEvent) {
            executed.incrementAndGet()
        }
    }
}
