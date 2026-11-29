package io.github.bigironcheems.kanal.coroutines.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.coroutines.asFlow
import io.github.bigironcheems.kanal.isListening
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit

/**
 * Cost of starting an [asFlow] collector and cancelling it: registration plus cleanup, no events posted.
 *
 * Split out of `AsFlowBenchmark`, where it shared an `eventCount` axis it does not use (identical results
 * for 1/4/16 events).
 *
 * The collector is launched in a [Dispatchers.Unconfined] scope, so `asFlow` registers its handler and
 * cancellation unregisters it on the calling thread, synchronously. No `runBlocking` or `join()` is
 * needed; the benchmark asserts the job is complete after `cancel()` and that nothing stays registered.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, warmups = 1)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
open class AsFlowLifecycleBenchmark {

    private lateinit var bus: EventBus
    private lateinit var scope: CoroutineScope

    @Setup(Level.Iteration)
    fun setupIteration() {
        bus = EventBus()
        scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
    }

    @TearDown(Level.Iteration)
    fun teardownIteration() {
        scope.cancel()
        check(!bus.isListening<BenchEvent>()) { "asFlow subscription leaked after cancel" }
    }

    @Benchmark
    fun asFlowSubscribeCancel(bh: Blackhole) {
        val job = bus.asFlow<BenchEvent>().launchIn(scope)
        job.cancel()
        check(job.isCompleted) { "collector did not complete synchronously on Unconfined" }
        bh.consume(job)
    }

    class BenchEvent : Event
}
