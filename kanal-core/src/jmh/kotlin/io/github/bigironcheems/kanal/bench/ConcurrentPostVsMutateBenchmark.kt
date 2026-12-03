package io.github.bigironcheems.kanal.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.Subscribe
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.LongAdder
import java.util.concurrent.locks.LockSupport

/**
 * Effect of subscription changes on concurrent posting. `post` is lock-free on a cache hit, while mutations take one
 * global lock and evict dispatch-cache entries; this benchmark measures what posting threads pay for that.
 *
 * One JMH group with 3 poster threads and 1 mutator thread against a shared bus. The mutator behaviour is the
 * [mutator] parameter:
 * - `NONE`: the mutator thread only parks. Control: same thread count, no mutation.
 * - `RARE_DISJOINT` / `RARE_SAME`: one subscribe+unsubscribe, then park for [parkMicros]. The default of 1 ms gives at
 *   most about 1000 pairs per second; sweep it with `-p parkMicros=1000,10000,100000` to see how the effect scales.
 *   Far above realistic rates (plugin loads, GUI toggles), so a negligible effect here means a negligible effect in
 *   practice.
 * - `SATURATED_DISJOINT` / `SATURATED_SAME`: mutate back to back. A stress test, not a workload.
 *
 * `DISJOINT` mutates [TypeB] while posters post [TypeA]; the posted type's cached dispatch list is not evicted.
 * `SAME` mutates [TypeA], so every mutation evicts the list posters read and the next post rebuilds it.
 *
 * ### Reading the results
 * Compare `postThroughput` between parameter values; JMH's group primary score also adds mutator operations, so use
 * the per-method secondary results. `mutateThroughput` is reported so the achieved mutation rate is visible.
 *
 * ### Pinning
 * Run with `taskset -c 4-7` on the i7-1355U: one 4-core E-core cluster, so 4 threads get 4 CPUs sharing an L2 and the
 * OS cannot move threads between clusters. The earlier layout (5 threads on 8 E-cores) showed 35-70% fork-to-fork
 * spread that tracked thread placement, not the bus. On other machines pin the 4 threads to one cache domain, or the
 * absolute numbers and the spread are not comparable.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 4, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 4, warmups = 0)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
open class ConcurrentPostVsMutateBenchmark {

    enum class Mutator { NONE, RARE_DISJOINT, RARE_SAME, SATURATED_DISJOINT, SATURATED_SAME }

    @Param("NONE", "RARE_DISJOINT", "RARE_SAME", "SATURATED_DISJOINT", "SATURATED_SAME")
    var mutator: Mutator = Mutator.NONE

    /** Pause after each `NONE` / `RARE_*` step, in microseconds. 1000 is about 900 mutations per second. */
    @Param("1000")
    var parkMicros: Long = 1000

    private lateinit var bus: EventBus
    private val postedEvent = TypeA()
    private val sink = LongAdder()

    @Setup(Level.Trial)
    fun setup() {
        bus = EventBus()
        // Seed one steady-state handler per type so post() does real dispatch-list work.
        bus.subscribe(TypeAHandler())
        bus.subscribe(TypeBHandler())
        bus.post(postedEvent)

        // Delivery check on a counting handler: proves posts reach handlers on this bus before anything is timed.
        val counting = CountingHandler(sink)
        bus.subscribe(counting)
        bus.post(postedEvent)
        check(sink.sum() == 1L) { "bus did not deliver to the counting handler" }
        bus.unsubscribe(counting)
        bus.post(postedEvent) // re-warm the posted type's dispatch list
    }

    @TearDown(Level.Trial)
    fun teardown() {
        // Mutations must have netted out to the seeded handlers: a counting handler added now sees exactly one post.
        val before = sink.sum()
        val counting = CountingHandler(sink)
        bus.subscribe(counting)
        bus.post(postedEvent)
        check(sink.sum() == before + 1) { "dispatch state is inconsistent after the run" }
        bus.unsubscribe(counting)
    }

    @Benchmark
    @Group("mixed")
    @GroupThreads(3)
    fun postThroughput(bh: Blackhole) {
        bh.consume(bus.post(postedEvent))
    }

    @Benchmark
    @Group("mixed")
    @GroupThreads(1)
    fun mutateThroughput(bh: Blackhole) {
        when (mutator) {
            Mutator.NONE -> LockSupport.parkNanos(parkMicros * 1000)
            Mutator.RARE_DISJOINT -> { mutateDisjoint(); LockSupport.parkNanos(parkMicros * 1000) }
            Mutator.RARE_SAME -> { mutateSame(); LockSupport.parkNanos(parkMicros * 1000) }
            Mutator.SATURATED_DISJOINT -> mutateDisjoint()
            Mutator.SATURATED_SAME -> mutateSame()
        }
        bh.consume(mutator)
    }

    private fun mutateDisjoint() {
        val handler = TypeBHandler()
        bus.subscribe(handler)
        bus.unsubscribe(handler)
    }

    private fun mutateSame() {
        val handler = TypeAHandler()
        bus.subscribe(handler)
        bus.unsubscribe(handler)
    }

    class TypeA : Event
    class TypeB : Event

    class TypeAHandler {
        @Subscribe
        fun on(e: TypeA) {
            // No-op; measures dispatch-list traversal cost only.
        }
    }

    class TypeBHandler {
        @Subscribe
        fun on(e: TypeB) {
            // No-op.
        }
    }

    class CountingHandler(private val sink: LongAdder) {
        @Subscribe
        fun on(e: TypeA) {
            sink.increment()
        }
    }
}
