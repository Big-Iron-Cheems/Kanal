package io.github.bigironcheems.kanal.coroutines.bench

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.TypedEventBus
import io.github.bigironcheems.kanal.isListening
import io.github.bigironcheems.kanal.coroutines.*
import io.github.bigironcheems.kanal.typed
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * Compares the raw [EventBus] against the [TypedEventBus] adapter for the coroutines extensions.
 *
 * Each raw/typed pair runs the same operation on identical, separate buses; in the typed variant the
 * calls in the **measured path** go through the adapter. Any delta is the adapter's delegation cost.
 *
 * ### Flow and suspend-handler pairs (`*FlowDelivery`, `*SuspendHandlerDelivery`)
 * Each invocation posts [BATCH] events through the bus under test and then waits until the
 * consumer (flow collector, or the coroutines launched by `suspendHandler`) has observed all of them
 * ([DeliveryCounter]); the result is per event. This measures post **plus** hand-off to the consumer
 * and its execution, and it
 * - never lets a backlog build up (a producer posting at nanosecond rate against a coroutine consumer
 *   would otherwise fill the flow's bounded buffer and silently drop events, or queue unbounded
 *   coroutines on the handler's executor);
 * - fails loudly if an event is dropped (the wait times out) instead of reporting a number for a
 *   different workload;
 * - stays within the default flow buffer ([BATCH] < 64).
 *
 * Because the consumer hand-off dominates, the adapter's cost is expected to be far below the
 * resolution of these benchmarks. The typed-adapter `post` itself is measured in isolation by
 * `TypedEventBusBenchmark` in `kanal-core`.
 *
 * The earlier versions of these pairs posted the typed variants through the **underlying** bus, so the
 * adapter was only touched during untimed setup and both variants measured the same operation.
 *
 * ### nextEvent pairs
 * Same structure as `NextEventBenchmark`: one `runBlocking` per invocation with [BATCH]
 * `nextEvent` / `nextEventOrNull` rounds inside it (the awaiting coroutine is started `UNDISPATCHED`, so
 * it has subscribed when `async` returns), reported per round. The typed variants post and await through
 * the typed bus. Each iteration verifies that no handler is left registered.
 */
@Suppress("unused")
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
@Fork(value = 3, warmups = 0)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
open class TypedBusCoroutinesBenchmark {

    companion object {
        /** Events per invocation for the flow and suspend-handler pairs; below the default flow buffer (64). */
        const val BATCH = 32
    }

    sealed interface DomainEvent : Event
    class PacketEvent(val value: Int = 1) : DomainEvent

    // handler buses - stable across iterations
    private lateinit var rawHandlerBus: EventBus
    private lateinit var typedHandlerUnderlying: EventBus
    private lateinit var typedHandlerBus: TypedEventBus<DomainEvent>
    private lateinit var supervisorJob: Job
    private lateinit var scope: CoroutineScope
    private lateinit var executor: java.util.concurrent.ExecutorService

    // nextEvent buses - recreated per iteration
    private lateinit var rawNextBus: EventBus
    private lateinit var typedNextUnderlying: EventBus
    private lateinit var typedNextBus: TypedEventBus<DomainEvent>

    // active flow buses - set up in setupIteration with sleep barrier
    private lateinit var rawFlowBus: EventBus
    private lateinit var typedFlowUnderlying: EventBus
    private lateinit var typedFlowBus: TypedEventBus<DomainEvent>
    private lateinit var flowScope: CoroutineScope

    private lateinit var rawHandlerCounter: DeliveryCounter
    private lateinit var typedHandlerCounter: DeliveryCounter
    private lateinit var rawFlowCounter: DeliveryCounter
    private lateinit var typedFlowCounter: DeliveryCounter

    private val event = PacketEvent()

    @Setup(Level.Trial)
    fun setupTrial() {
        executor = Executors.newSingleThreadExecutor()
        supervisorJob = SupervisorJob()
        scope = CoroutineScope(executor.asCoroutineDispatcher() + supervisorJob)

        rawHandlerBus = EventBus()
        typedHandlerUnderlying = EventBus()
        typedHandlerBus = typedHandlerUnderlying.typed()

        rawHandlerCounter = DeliveryCounter()
        typedHandlerCounter = DeliveryCounter()

        rawHandlerBus.suspendHandler<PacketEvent>(
            behaviour = SuspendHandlerBehaviour.Parallel,
            scope = scope
        ) { rawHandlerCounter.onDelivered() }

        typedHandlerBus.suspendHandler<PacketEvent>(
            behaviour = SuspendHandlerBehaviour.Parallel,
            scope = scope
        ) { typedHandlerCounter.onDelivered() }

        // Prime both paths and wait for the primed events, so counters start in sync.
        rawHandlerBus.post(event)
        rawHandlerCounter.awaitMore(1)
        typedHandlerBus.post(event)
        typedHandlerCounter.awaitMore(1)
    }

    @Setup(Level.Iteration)
    fun setupIteration() {
        rawNextBus = EventBus()
        typedNextUnderlying = EventBus()
        typedNextBus = typedNextUnderlying.typed()

        rawFlowBus = EventBus()
        typedFlowUnderlying = EventBus()
        typedFlowBus = typedFlowUnderlying.typed()

        rawFlowCounter = DeliveryCounter()
        typedFlowCounter = DeliveryCounter()

        flowScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        rawFlowBus.asFlow<PacketEvent>().onEach { rawFlowCounter.onDelivered() }.launchIn(flowScope)
        typedFlowBus.asFlow<PacketEvent>().onEach { typedFlowCounter.onDelivered() }.launchIn(flowScope)

        // asFlow registers its handler inside the collector coroutine: wait until both are registered.
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!(rawFlowBus.isListening<PacketEvent>() && typedFlowUnderlying.isListening<PacketEvent>())) {
            check(System.nanoTime() < deadline) { "flow collectors did not register in time" }
            Thread.onSpinWait()
        }
    }

    @TearDown(Level.Iteration)
    fun teardownIteration() {
        flowScope.cancel()
        // nextEvent must not leave handlers behind; a leak would make later rounds slower and fail here.
        check(!rawNextBus.isListening<PacketEvent>()) { "raw nextEvent left a handler registered" }
        check(!typedNextUnderlying.isListening<PacketEvent>()) { "typed nextEvent left a handler registered" }
    }

    @TearDown(Level.Trial)
    fun teardownTrial() {
        supervisorJob.cancel()
        executor.shutdown()
    }

    // - asFlow delivery (collector already active); per event, batch posted then fully observed

    @Benchmark
    @OperationsPerInvocation(BATCH)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    fun rawFlowDelivery(bh: Blackhole) {
        repeat(BATCH) { bh.consume(rawFlowBus.post(event)) }
        rawFlowCounter.awaitMore(BATCH)
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    fun typedFlowDelivery(bh: Blackhole) {
        repeat(BATCH) { bh.consume(typedFlowBus.post(event)) }
        typedFlowCounter.awaitMore(BATCH)
    }

    // - nextEvent / nextEventOrNull hit; one runBlocking per invocation, BATCH rounds inside it

    @Benchmark
    @OperationsPerInvocation(BATCH)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    fun rawNextEvent(bh: Blackhole) = runBlocking {
        repeat(BATCH) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { rawNextBus.nextEvent<PacketEvent>() }
            bh.consume(rawNextBus.post(event))
            bh.consume(deferred.await())
        }
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    fun typedNextEvent(bh: Blackhole) = runBlocking {
        repeat(BATCH) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { typedNextBus.nextEvent<PacketEvent>() }
            bh.consume(typedNextBus.post(event))
            bh.consume(deferred.await())
        }
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    fun rawNextEventOrNull(bh: Blackhole) = runBlocking {
        repeat(BATCH) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { rawNextBus.nextEventOrNull<PacketEvent>(5.seconds) }
            bh.consume(rawNextBus.post(event))
            bh.consume(deferred.await())
        }
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    fun typedNextEventOrNull(bh: Blackhole) = runBlocking {
        repeat(BATCH) {
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { typedNextBus.nextEventOrNull<PacketEvent>(5.seconds) }
            bh.consume(typedNextBus.post(event))
            bh.consume(deferred.await())
        }
    }

    // - suspendHandler delivery; per event, batch posted then every launched handler completed

    @Benchmark
    @OperationsPerInvocation(BATCH)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    fun rawSuspendHandlerDelivery(bh: Blackhole) {
        repeat(BATCH) { bh.consume(rawHandlerBus.post(event)) }
        rawHandlerCounter.awaitMore(BATCH)
    }

    @Benchmark
    @OperationsPerInvocation(BATCH)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    fun typedSuspendHandlerDelivery(bh: Blackhole) {
        repeat(BATCH) { bh.consume(typedHandlerBus.post(event)) }
        typedHandlerCounter.awaitMore(BATCH)
    }
}
