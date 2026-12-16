package io.github.bigironcheems.kanal.coroutines

import io.github.bigironcheems.kanal.*
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration

/**
 * Suspends until the next event of type [T] matching [predicate] is posted,
 * then resumes with that event.
 *
 * The handler is registered synchronously inside the coroutine body before
 * the first suspension point. In a [kotlinx.coroutines.runBlocking] +
 * [kotlinx.coroutines.launch] context, use [kotlinx.coroutines.Dispatchers.Unconfined]
 * to ensure the coroutine body executes and registers the subscription before
 * any event is posted. In a real coroutine scope that is already running,
 * no special dispatcher is needed.
 *
 * ```kotlin
 * val packet = bus.nextEvent<PacketReceived>()
 * val packet = bus.nextEvent<PacketReceived> { it.bytes.size > 100 }
 * ```
 *
 * The subscription is removed on every exit path: on the first matching event, when [predicate]
 * throws, on cancellation of the calling coroutine, and (for [nextEventOrNull]) on timeout.
 * Exactly one of these outcomes completes the call.
 *
 * ### Predicate failures
 * If [predicate] returns `false` the call keeps waiting. If it throws, the call completes
 * exceptionally with that exception and the subscription is removed; the exception is
 * not additionally reported to the bus's exception handler. When kotlinx.coroutines stack-trace
 * recovery is active (it is enabled with JVM assertions), the caller may receive a copy of the
 * exception whose `cause` chain contains the original. An exception thrown by a predicate
 * evaluation that loses a race against another outcome (for example a concurrent cancellation) has
 * no awaiting caller left, so it is reported to the bus's exception handler instead.
 *
 * @param priority  Dispatch priority; defaults to [Priority.NORMAL].
 * @param predicate Filter applied to incoming events; defaults to always true.
 */
public suspend inline fun <reified T : Event> EventBus.nextEvent(
    priority: Int = Priority.NORMAL,
    crossinline predicate: (T) -> Boolean = { true }
): T = suspendCancellableCoroutine { cont ->
    // Set by whichever outcome (match, predicate failure, cancellation) completes the call first.
    val claimed = AtomicBoolean(false)
    val published = AtomicReference<Subscription?>(null)
    val sub = subscribe<T>(priority) { event ->
        if (claimed.get()) return@subscribe
        val matched = try {
            predicate(event)
        } catch (t: Throwable) {
            // Another outcome already completed the call: nobody is left to receive the exception,
            // so let it reach the bus's exception handler instead of dropping it.
            if (!claimed.compareAndSet(false, true)) throw t
            published.get()?.cancel()
            cont.resumeWithException(t)
            return@subscribe
        }
        if (!matched) return@subscribe
        if (claimed.compareAndSet(false, true)) {
            // Unregister before resuming so the awaiting coroutine observes a clean bus.
            published.get()?.cancel()
            cont.resume(event)
        }
    }
    published.set(sub)
    // An outcome may have won the claim on another thread before `published` was set, in which
    // case it could not cancel the subscription. Either this check or that outcome's own cancel sees
    // the other's write (both are atomics); both may run, which is safe because
    // Subscription.cancel() is idempotent.
    if (claimed.get()) sub.cancel()
    cont.invokeOnCancellation {
        claimed.set(true)
        sub.cancel()
    }
}

/**
 * Suspends until the next event of type [T] matching [predicate] is posted,
 * or until [timeout] elapses, whichever comes first.
 *
 * Returns `null` if the timeout elapses before a matching event arrives. An exception thrown by
 * [predicate] is not converted to `null`: it propagates to the caller as in [nextEvent].
 *
 * ```kotlin
 * val packet = bus.nextEventOrNull<PacketReceived>(5.seconds)
 * val packet = bus.nextEventOrNull<PacketReceived>(5.seconds) { it.bytes.size > 100 }
 * ```
 *
 * @param timeout   Maximum duration to wait for a matching event.
 * @param priority  Dispatch priority; defaults to [Priority.NORMAL].
 * @param predicate Filter applied to incoming events; defaults to always true.
 */
public suspend inline fun <reified T : Event> EventBus.nextEventOrNull(
    timeout: Duration,
    priority: Int = Priority.NORMAL,
    crossinline predicate: (T) -> Boolean = { true }
): T? = withTimeoutOrNull(timeout) { nextEvent<T>(priority, predicate) }

/**
 * Suspends until the next event of type [T] matching [predicate] is posted
 * on this [TypedEventBus], then resumes with that event.
 *
 * Cleanup, predicate failure and cancellation semantics are those of [EventBus.nextEvent].
 *
 * @param priority  Dispatch priority; defaults to [Priority.NORMAL].
 * @param predicate Filter applied to incoming events; defaults to always true.
 */
public suspend inline fun <reified T : Event> TypedEventBus<in T>.nextEvent(
    priority: Int = Priority.NORMAL,
    crossinline predicate: (T) -> Boolean = { true }
): T = delegate.nextEvent<T>(priority, predicate)

/**
 * Suspends until the next event of type [T] matching [predicate] is posted
 * on this [TypedEventBus], or until [timeout] elapses.
 *
 * Returns `null` if the timeout elapses before a matching event arrives. An exception thrown by
 * [predicate] propagates to the caller as in [nextEvent].
 *
 * @param timeout   Maximum duration to wait for a matching event.
 * @param priority  Dispatch priority; defaults to [Priority.NORMAL].
 * @param predicate Filter applied to incoming events; defaults to always true.
 */
public suspend inline fun <reified T : Event> TypedEventBus<in T>.nextEventOrNull(
    timeout: Duration,
    priority: Int = Priority.NORMAL,
    crossinline predicate: (T) -> Boolean = { true }
): T? = delegate.nextEventOrNull<T>(timeout, priority, predicate)
