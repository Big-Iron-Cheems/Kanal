package io.github.bigironcheems.kanal.coroutines

import io.github.bigironcheems.kanal.Event
import io.github.bigironcheems.kanal.EventBus
import io.github.bigironcheems.kanal.isListening
import io.github.bigironcheems.kanal.typed
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies what `nextEvent` / `nextEventOrNull` do when the predicate throws: the call completes
 * exceptionally with the original exception, the subscription is removed, the exception is not
 * also reported to the bus's exception handler, and exactly one outcome wins when a failure,
 * a match and a cancellation race.
 *
 * Real threads and real time are used (not `runTest`) because the race tests need concurrency.
 * Every test is bounded by [withTimeout] so a regression fails instead of hanging the build.
 */
class EventBusNextPredicateFailureTest {

    class SimpleEvent(val value: Int = 0) : Event

    class PredicateFailure(message: String) : RuntimeException(message)

    private suspend fun EventBus.awaitListening() {
        while (!isListening<SimpleEvent>()) delay(1.milliseconds)
    }

    /**
     * True if this throwable is [original] or has it in its cause chain. kotlinx.coroutines stack-trace recovery
     * (active under `-ea`, as in Gradle test tasks) may rethrow a copy of the exception across a coroutine
     * boundary, with the original attached as `cause`.
     */
    private fun Throwable?.isOrWraps(original: Throwable): Boolean =
        generateSequence(this) { it.cause }.any { it === original }

    private fun assertWraps(original: Throwable, actual: Throwable?, message: String? = null) =
        assertTrue(actual.isOrWraps(original), message ?: "expected $original in the cause chain of $actual")

    private fun test(block: suspend CoroutineScope.() -> Unit) =
        runBlocking { withTimeout(30.seconds) { block() } }

    // propagation and cleanup

    @Test
    fun `a throwing predicate completes nextEvent with the original exception and unregisters`() = test {
        val errors = CopyOnWriteArrayList<Throwable>()
        val bus = EventBus { errors += it }
        val failure = PredicateFailure("boom")
        val waiter = async { runCatching { bus.nextEvent<SimpleEvent> { throw failure } } }
        bus.awaitListening()

        bus.post(SimpleEvent())

        assertWraps(failure, waiter.await().exceptionOrNull())
        assertFalse(bus.isListening<SimpleEvent>(), "handler leaked after predicate failure")
        assertTrue(errors.isEmpty(), "predicate failure must not also reach the exception handler: $errors")
    }

    @Test
    fun `a predicate that misses and then throws keeps waiting until it throws`() = test {
        val bus = EventBus()
        val failure = PredicateFailure("second event")
        val waiter = async {
            runCatching {
                bus.nextEvent<SimpleEvent> { if (it.value == 2) throw failure else false }
            }
        }
        bus.awaitListening()

        bus.post(SimpleEvent(1))
        assertTrue(bus.isListening<SimpleEvent>(), "a miss must keep the subscription")
        assertTrue(waiter.isActive)

        bus.post(SimpleEvent(2))

        assertWraps(failure, waiter.await().exceptionOrNull())
        assertFalse(bus.isListening<SimpleEvent>())
    }

    @Test
    fun `nextEventOrNull propagates a predicate exception instead of returning null`() = test {
        val bus = EventBus()
        val failure = PredicateFailure("or-null")
        val waiter = async { runCatching { bus.nextEventOrNull<SimpleEvent>(5.seconds) { throw failure } } }
        bus.awaitListening()

        bus.post(SimpleEvent())

        val result = waiter.await()
        assertTrue(result.isFailure, "expected an exception, got ${result.getOrNull()}")
        assertWraps(failure, result.exceptionOrNull())
        assertFalse(bus.isListening<SimpleEvent>())
    }

    @Test
    fun `a typed bus nextEvent propagates a predicate exception and unregisters`() = test {
        val bus = EventBus()
        val typed = bus.typed<SimpleEvent>()
        val failure = PredicateFailure("typed")
        val waiter = async { runCatching { typed.nextEvent<SimpleEvent> { throw failure } } }
        bus.awaitListening()

        typed.post(SimpleEvent())

        assertWraps(failure, waiter.await().exceptionOrNull())
        assertFalse(bus.isListening<SimpleEvent>())
    }

    @Test
    fun `the predicate is not evaluated again after the call has completed`() = test {
        val bus = EventBus()
        val calls = AtomicInteger()
        val waiter = async {
            runCatching {
                bus.nextEvent<SimpleEvent> { calls.incrementAndGet(); throw PredicateFailure("once") }
            }
        }
        bus.awaitListening()

        bus.post(SimpleEvent(1))
        bus.post(SimpleEvent(2))
        waiter.await()

        assertEquals(1, calls.get())
    }

    // existing behavior stays intact

    @Test
    fun `a predicate that returns true still resumes with the event and unregisters`() = test {
        val bus = EventBus()
        val waiter = async { bus.nextEvent<SimpleEvent> { it.value == 2 } }
        bus.awaitListening()

        bus.post(SimpleEvent(1))
        bus.post(SimpleEvent(2))

        assertEquals(2, waiter.await().value)
        assertFalse(bus.isListening<SimpleEvent>())
    }

    @Test
    fun `cancellation and timeout still unregister with a predicate present`() = test {
        val bus = EventBus()
        val waiter = launch { bus.nextEvent<SimpleEvent> { false } }
        bus.awaitListening()
        waiter.cancelAndJoin()
        assertFalse(bus.isListening<SimpleEvent>(), "handler leaked after cancellation")

        assertNull(bus.nextEventOrNull<SimpleEvent>(50.milliseconds) { false })
        assertFalse(bus.isListening<SimpleEvent>(), "handler leaked after timeout")
    }

    // races

    @Test
    fun `a predicate failure that loses to cancellation reaches the exception handler`() = test {
        val errors = CopyOnWriteArrayList<Throwable>()
        val bus = EventBus { errors += it }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = PredicateFailure("late")
        val waiter = launch {
            bus.nextEvent<SimpleEvent> { started.countDown(); release.await(); throw failure }
        }
        bus.awaitListening()

        // The predicate is mid-evaluation on another thread when the caller is cancelled.
        val poster = launch(Dispatchers.Default) { bus.post(SimpleEvent()) }
        while (started.count > 0) delay(1.milliseconds)
        waiter.cancelAndJoin()
        release.countDown()
        poster.join()

        assertEquals(1, errors.size, "the late failure must be reported exactly once: $errors")
        assertSame(failure, errors.single())
        assertFalse(bus.isListening<SimpleEvent>())
    }

    @Test
    fun `racing a predicate failure against cancellation leaves no handler and one outcome`() = test {
        val errors = CopyOnWriteArrayList<Throwable>()
        val bus = EventBus { errors += it }

        repeat(2_000) { i ->
            val failure = PredicateFailure("iteration $i")
            val waiter = async(Dispatchers.Default) { runCatching { bus.nextEvent<SimpleEvent> { throw failure } } }
            bus.awaitListening()

            val poster = launch(Dispatchers.Default) { bus.post(SimpleEvent(i)) }
            val canceller = launch(Dispatchers.Default) { waiter.cancel() }
            joinAll(poster, canceller)

            // Either the failure won (the awaiter holds our exception) or the cancellation won.
            val outcome = runCatching { waiter.await() }.getOrElse { Result.failure(it) }
            val cause = outcome.exceptionOrNull()
            assertTrue(
                cause.isOrWraps(failure) || cause is CancellationException,
                "iteration $i: unexpected outcome $cause",
            )
            assertFalse(bus.isListening<SimpleEvent>(), "handler leaked at iteration $i")
        }
        // A failure that loses the race has no awaiter left and may reach the exception handler.
        assertTrue(errors.all { it is PredicateFailure }, "unexpected errors: $errors")
    }

    @Test
    fun `racing a match against a predicate failure completes exactly once`() = test {
        val errors = CopyOnWriteArrayList<Throwable>()
        val bus = EventBus { errors += it }

        repeat(2_000) { i ->
            // Even values match, odd values throw. Both are posted concurrently.
            val waiter = async(Dispatchers.Default) {
                runCatching {
                    bus.nextEvent<SimpleEvent> { if (it.value % 2 == 0) true else throw PredicateFailure("odd ${it.value}") }
                }
            }
            bus.awaitListening()

            val matching = launch(Dispatchers.Default) { bus.post(SimpleEvent(2)) }
            val failing = launch(Dispatchers.Default) { bus.post(SimpleEvent(1)) }
            joinAll(matching, failing)

            val outcome = waiter.await()
            val event = outcome.getOrNull()
            val cause = outcome.exceptionOrNull()
            assertTrue(
                (event != null && event.value == 2) || cause is PredicateFailure,
                "iteration $i: unexpected outcome $outcome",
            )
            assertFalse(bus.isListening<SimpleEvent>(), "handler leaked at iteration $i")
        }
        assertTrue(errors.all { it is PredicateFailure }, "unexpected errors: $errors")
    }

    @Test
    fun `a failure while posters run continuously completes every call and leaves no handler`() = test {
        val errors = CopyOnWriteArrayList<Throwable>()
        val bus = EventBus { errors += it }
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        // Posters run continuously so the handler can be invoked before or right after the
        // subscription handle is published inside nextEvent.
        val posters = List(2) {
            launch(Dispatchers.Default) {
                while (running.get()) bus.post(SimpleEvent())
            }
        }
        try {
            repeat(3_000) { i ->
                val failure = PredicateFailure("call $i")
                val cause = runCatching { bus.nextEvent<SimpleEvent> { throw failure } }.exceptionOrNull()
                assertWraps(failure, cause, "call $i did not receive its own predicate failure")
            }
        } finally {
            running.set(false)
            posters.joinAll()
        }
        assertFalse(bus.isListening<SimpleEvent>(), "handler leaked")
        // Failures from evaluations that raced past a completed call are reported, never dropped.
        assertTrue(errors.all { it is PredicateFailure }, "unexpected errors: $errors")
    }
}
