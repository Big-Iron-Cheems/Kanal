package io.github.bigironcheems.kanal.internal

import io.github.bigironcheems.kanal.*
import java.lang.invoke.LambdaConversionException
import java.lang.invoke.LambdaMetafactory
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.LongAdder
import java.util.function.Consumer

/**
 * Full [EventBus] implementation.
 *
 * ## Dispatch mechanism; LambdaMetafactory with privateLookupIn
 *
 * On JDK 9+ (including JDK 25) [MethodHandles.privateLookupIn] grants a [MethodHandles.Lookup]
 * with *private* access to the target class without requiring `--add-opens`. It succeeds whenever:
 *
 * - The JVM is running without the module system (unnamed module; classpath), **or**
 * - The subscriber's module explicitly `opens` its package to this library's module.
 *
 * If `privateLookupIn` throws [IllegalAccessException] (sealed / strongly encapsulated module),
 * we fall back to a plain [Method.invoke] lambda. The hot path after registration is always a
 * direct `Consumer.accept` call regardless of which path was taken.
 *
 * ## Data structures
 *
 * - `listeners: ConcurrentHashMap<Class<*>, CopyOnWriteArrayList<ListenerEntry>>`; one sorted list per
 *   *registered* event type. COWAL is safe for the concurrent read (post) / occasional write
 *   (subscribe/unsubscribe) pattern. Entries are kept in descending priority order.
 *
 * - `wildcardListeners: CopyOnWriteArrayList<ListenerEntry>`; handlers registered via
 *   [subscribeAll] that fire for **every** posted event regardless of type. Merged into
 *   [buildDispatchList] alongside typed entries and sorted by priority; so a wildcard at
 *   `Priority.HIGHEST` genuinely fires before typed handlers at `Priority.NORMAL`, and
 *   cancellation mid-list stops both wildcard and typed handlers the same way.
 *   Adding/removing a wildcard invalidates [dispatchCache] (same as any other mutation).
 *
 * - `dispatchCache: ConcurrentHashMap<Class<*>, DispatchList>`; keyed by the *concrete*
 *   runtime class of a posted event. On first post of a novel type the cache is populated by
 *   walking the full supertype hierarchy (BFS over superclasses + interfaces), merging all
 *   matching listener lists, and sorting by priority. [DispatchList.hasAnyAsync] is pre-computed
 *   at build time so the hot path never scans entries to decide whether to enter the async branch.
 *   Every subsequent post of the same type is a single `ConcurrentHashMap.get` followed by a
 *   list iteration; no BFS, no sort, no scan.
 *   Typed and instance/static handler mutations invalidate only the cache entries whose
 *   supertype closure includes the affected event type (see [invalidate]); unrelated cached
 *   entries stay warm. Wildcard mutations and [unsubscribeAll] still clear the cache in full,
 *   since [wildcardListeners] contributes to every entry.
 *
 * - `invokerFactoryCache: ConcurrentHashMap<Method, InvokerFactory>`; shared
 *   across all bus instances. [LambdaMetafactory] is paid at most once per [Method] per JVM
 *   lifetime. For instance methods the factory is then called per-subscriber to bind the receiver.
 *
 * - `registeredInstanceMethods: IdentityHashMap<Any, MutableSet<Method>>` and
 *   `registeredStaticMethods: IdentityHashMap<Class<*>, MutableSet<Method>>`; track which
 *   [Method]s have already been registered per subscriber / static class, keyed by true
 *   reference identity via [IdentityHashMap]. This makes [subscribe]/[subscribeStatic] idempotent per object
 *   while allowing multiple distinct instances of the same class to each register their own handlers independently;
 *   two distinct objects are never treated as the same registration key.
 *
 * ## Subscription registration paths
 *
 * | API | Mechanism | Idempotency |
 * |-----|-----------|-------------|
 * | `subscribe(obj)` | reflect scan for `@Subscribe` instance methods | via `registeredInstanceMethods` |
 * | `subscribeStatic(Class)` | reflect scan for `@Subscribe` static methods | via `registeredStaticMethods` |
 * | `subscribe(Class, Int, handler)` | direct `ListenerEntry` insertion | returns `Subscription` token |
 * | `subscribeAll(Int, handler)` | direct insertion into `wildcardListeners` | returns `Subscription` token |
 *
 * ## Thread safety
 *
 * [post] is lock-free on the hot path (reads a `ConcurrentHashMap` snapshot then iterates COWAL).
 * [subscribe]/[unsubscribe] and all mutations are synchronized on [lock].
 */
internal class SimpleEventBus(
    private val asyncExecutor: Executor? = null,
    private val exceptionHandler: (Throwable) -> Unit = Throwable::printStackTrace
) : EventBus {

    companion object {
        /**
         * Shared cache of *unbound* invoker factories, keyed by [Method].
         *
         * - For **static** methods the factory ignores its argument and returns the same
         *   `(Event) -> Unit` on every call.
         * - For **instance** methods the factory accepts the subscriber instance and returns
         *   a `Consumer<Event>` with the receiver already captured; so every distinct
         *   subscriber gets its own bound consumer while paying the [LambdaMetafactory]
         *   cost only once per method per JVM lifetime.
         *
         * Each [InvokerFactory] holds a `(Any?) -> (Event) -> Unit`:
         *   - argument: subscriber instance (ignored for statics)
         *   - return: the ready-to-call invoker lambda
         */
        private val invokerFactoryCache = ConcurrentHashMap<Method, InvokerFactory>()

        /**
         * Immutable "no handlers" result. Never written into [dispatchCache]; see [resolveDispatchList].
         */
        private val EMPTY_DISPATCH = DispatchList(emptyArray(), false, emptyList())

        /**
         * Memoized [computeSupertypes] per class. A class's hierarchy never changes, so this needs no
         * invalidation. A [ClassValue] is used rather than a map so entries are tied to the class's
         * lifetime and do not keep it, or its class loader, reachable after it would otherwise be unloaded.
         * Shared by all buses.
         */
        private val SUPERTYPES = object : ClassValue<List<Class<*>>>() {
            override fun computeValue(type: Class<*>): List<Class<*>> = computeSupertypes(type)
        }

        private fun computeSupertypes(klass: Class<*>): List<Class<*>> {
            val result = mutableListOf<Class<*>>()
            val queue = ArrayDeque<Class<*>>()
            val seen = HashSet<Class<*>>()
            queue.add(klass)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (cur == Any::class.java || !seen.add(cur)) continue
                // Only include types that are subtypes of Event.
                if (Event::class.java.isAssignableFrom(cur)) result.add(cur)
                cur.superclass?.let { queue.add(it) }
                cur.interfaces.forEach { queue.add(it) }
            }
            return result
        }
    }

    //  Internal types

    /**
     * An unbound invoker factory for one [Method].
     *
     * @param create          Maps a subscriber instance (ignored for statics) to the invoker bound to it.
     * @param usesReflection  `true` if [create] dispatches through [Method.invoke] because a
     *                        [LambdaMetafactory] invoker could not be built for the method.
     */
    internal class InvokerFactory(val create: (Any?) -> (Event) -> Unit, val usesReflection: Boolean)

    /**
     * A compiled (or reflection-fallback) entry for a single handler method.
     *
     * @param priority  Dispatch priority; higher fires first.
     * @param instance  The subscriber object, or `null` for static handlers.
     * @param owner     Registration owner for this entry: the subscriber's runtime class for
     *                  `subscribe(obj)` registrations, or the target class for `subscribeStatic`
     *                  registrations. Used for identity / removal (see [unsubscribeStatic]).
     *                  Not necessarily the class that *declared* the handler method -- for an
     *                  inherited handler this is the subscriber's runtime class, which may be
     *                  a subclass of the declaring class.
     * @param async     If `true`, this handler should be dispatched on the bus's executor when available.
     * @param invoke    The actual call: `invoke(event)`. The receiver, if any,
     *                  is bound at registration time by the invoker factory below.
     */
    private class ListenerEntry(
        val priority: Int,
        val instance: Any?,
        val owner: Class<*>,
        val async: Boolean = false,
        val invoke: (Event) -> Unit
    )

    /**
     * Cached result of a dispatch list build for a given concrete event type.
     *
     * [hasAnyAsync] is pre-computed once at cache-build time so [post] and [postAsync]
     * can branch without scanning the list on every call.
     *
     * [entries] is an array, not a `List`: the stdlib returns different list classes for one and for several
     * elements, which made the iteration call sites in [post] polymorphic across event types and prevented the JIT
     * from inlining them. An array loop has no receiver type to profile and allocates no iterator.
     */
    private class DispatchList(
        val entries: Array<ListenerEntry>,
        val hasAnyAsync: Boolean,
        /**
         * Full supertype closure of the concrete event class this list was built for.
         * Used by [invalidate] to evict exactly the entries a mutation affects.
         */
        val supertypesOfConcreteClass: List<Class<*>>,
    ) {
        val isEmpty: Boolean get() = entries.isEmpty()
    }

    /**
     * [Subscription] for a single [ListenerEntry] registered in [list] (either a per-type listener list or [wildcardListeners]).
     * Removal is by reference identity, matching [ListenerEntry]'s equality contract.
     * `cancel()` is idempotent.
     */
    private inner class ListEntrySubscription(
        private val list: CopyOnWriteArrayList<ListenerEntry>,
        private val entry: ListenerEntry,
        /** The event type to scope invalidation to; `null` for wildcard entries (full clear). */
        private val eventType: Class<*>?,
    ) : Subscription {
        private var cancelled = false
        override fun cancel() {
            synchronized(lock) {
                if (cancelled) return
                cancelled = true
                list.remove(entry)
                if (eventType != null) invalidate(setOf(eventType)) else invalidateAll()
            }
        }
    }

    //  State

    // Map from event Class -> sorted list of directly-registered listeners.
    private val listeners = ConcurrentHashMap<Class<*>, CopyOnWriteArrayList<ListenerEntry>>()

    /**
     * Wildcard listeners; fire for **every** posted event regardless of type.
     * Kept in descending priority order, same as typed listener lists.
     * Merged into every [buildDispatchList] result.
     */
    private val wildcardListeners = CopyOnWriteArrayList<ListenerEntry>()

    /**
     * Merged dispatch list cache, keyed by the *concrete* event class posted.
     *
     * On first `post` of a given concrete type we walk its entire supertype
     * hierarchy (superclasses + interfaces), merge all matching listener lists,
     * and cache it here.
     * [DispatchList.hasAnyAsync] is pre-computed at build time so the hot dispatch
     * path never scans the list to determine whether to enter the async branch.
     *
     * Typed/instance/static mutations invalidate only the entries [invalidate] identifies
     * as affected. Wildcard mutations and [unsubscribeAll] clear it in full.
     */
    private val dispatchCache = ConcurrentHashMap<Class<*>, DispatchList>()

    /**
     * Mutation epoch, bumped by every [invalidate]/[invalidateAll] (always under [lock]), after the
     * listener lists have been changed and before cache entries are evicted.
     *
     * [buildDispatchList] reads the listener lists without [lock], so a `post` can snapshot them
     * *before* a concurrent mutation and insert that snapshot into [dispatchCache] *after* the
     * mutation's eviction pass already ran, leaving a stale entry that omits the new handler.
     * [buildAndCache] closes this by sampling the epoch before building and withdrawing its own
     * entry if the epoch moved afterwards; see it for the correctness argument.
     *
     * Written only under [lock]; read lock-free on the cache-miss path only (never on a cache hit).
     */
    @Volatile
    private var epoch = 0L

    // Tracks already-registered methods per subscriber instance, keyed by true reference identity.
    private val registeredInstanceMethods = IdentityHashMap<Any, MutableSet<Method>>()

    // Tracks already-registered methods per static-subscriber class, same identity guarantee.
    private val registeredStaticMethods = IdentityHashMap<Class<*>, MutableSet<Method>>()

    // Guards subscribe / unsubscribe mutations.
    private val lock = Any()

    private val reflectionFallbacks = LongAdder()

    /**
     * Number of registrations on this bus whose handler is dispatched through reflection instead of a
     * [LambdaMetafactory] invoker. Counted per registration, independent of the shared factory cache.
     */
    internal val reflectionFallbackCount: Long get() = reflectionFallbacks.sum()

    //  EventBus

    override fun subscribe(subscriber: Any) {
        val methods = validHandlers(subscriber::class.java, static = false)
        synchronized(lock) {
            val registered = registeredInstanceMethods.getOrPut(subscriber) { mutableSetOf() }
            val touchedTypes = mutableSetOf<Class<*>>()
            for ((method, annotation) in methods) {
                if (!registered.add(method)) continue
                register(method, annotation, subscriber, subscriber::class.java)
                touchedTypes += method.parameterTypes[0]
            }
            invalidate(touchedTypes)
        }
    }

    override fun subscribeStatic(klass: Class<*>) {
        val methods = validHandlers(klass, static = true)
        synchronized(lock) {
            val registered = registeredStaticMethods.getOrPut(klass) { mutableSetOf() }
            val touchedTypes = mutableSetOf<Class<*>>()
            for ((method, annotation) in methods) {
                if (!registered.add(method)) continue
                register(method, annotation, null, klass)
                touchedTypes += method.parameterTypes[0]
            }
            invalidate(touchedTypes)
        }
    }

    override fun subscribe(
        eventClass: Class<out Event>,
        priority: Int,
        async: Boolean,
        handler: (Event) -> Unit
    ): Subscription {
        val entry = ListenerEntry(priority, handler, eventClass, async, handler)
        val list: CopyOnWriteArrayList<ListenerEntry>
        synchronized(lock) {
            list = listeners.getOrPut(eventClass) { CopyOnWriteArrayList() }
            insertSorted(list, entry)
            invalidate(setOf(eventClass))
        }
        return ListEntrySubscription(list, entry, eventClass)
    }

    override fun subscribeAll(priority: Int, handler: (Event) -> Unit): Subscription {
        val entry = ListenerEntry(priority, null, Event::class.java, invoke = handler)
        synchronized(lock) {
            insertSorted(wildcardListeners, entry)
            invalidateAll() // wildcard affects every cached entry; cannot be scoped
        }
        return ListEntrySubscription(wildcardListeners, entry, null)
    }

    override fun unsubscribe(subscriber: Any) {
        synchronized(lock) {
            val touchedTypes = mutableSetOf<Class<*>>()
            listeners.forEach { (eventType, list) ->
                if (list.removeIf { e -> e.instance === subscriber }) touchedTypes += eventType
            }
            registeredInstanceMethods.remove(subscriber)
            invalidate(touchedTypes)
        }
    }

    override fun unsubscribeStatic(klass: Class<*>) {
        synchronized(lock) {
            val touchedTypes = mutableSetOf<Class<*>>()
            listeners.forEach { (eventType, list) ->
                if (list.removeIf { e -> e.instance == null && e.owner == klass }) touchedTypes += eventType
            }
            registeredStaticMethods.remove(klass)
            invalidate(touchedTypes)
        }
    }

    override fun unsubscribeAll() {
        synchronized(lock) {
            listeners.clear()
            wildcardListeners.clear()
            registeredInstanceMethods.clear()
            registeredStaticMethods.clear()
            invalidateAll()
        }
    }

    override fun <T : Event> post(event: T): T {
        val dl = resolveDispatchList(event)
        if (dl.isEmpty) return event

        val executor = asyncExecutor
        return if (executor != null && dl.hasAnyAsync) {
            // One or more handlers are async: build a chained future and block until done.
            // NOTE: this makes `post` a blocking call when async handlers are present.
            // It is safe with virtual-thread executors but can deadlock on bounded platform-thread
            // pools if a handler re-entrantly posts another event on the same pool. See `postAsync`
            // for a non-blocking alternative.
            val guard = (event as? Cancellable)?.let { AsyncCancellableGuard(it) }
            try {
                buildDispatchChain(event, dl.entries, executor, guard).join()
            } catch (e: java.util.concurrent.CompletionException) {
                exceptionHandler(e.cause ?: e)
            }
            guard?.flush()
            event
        } else {
            // Pure sync path, no allocations.
            val cancellable = event as? Cancellable
            for (entry in dl.entries) {
                if (cancellable?.isCancelled == true) break
                invokeEntry(entry, event)
            }
            event
        }
    }

    override fun <T : Event> postAsync(event: T): CompletableFuture<T> {
        val dl = resolveDispatchList(event)
        if (dl.isEmpty) return CompletableFuture.completedFuture(event)

        val executor = asyncExecutor
        return if (executor != null && dl.hasAnyAsync) {
            val guard = (event as? Cancellable)?.let { AsyncCancellableGuard(it) }
            buildDispatchChain(event, dl.entries, executor, guard).thenApply {
                guard?.flush()
                event
            }
        } else {
            // No executor configured, or executor is configured but no handler in this dispatch
            // list has async=true: run synchronously and return an already-completed future.
            // No CompletableFuture chain is built; no allocations beyond the completed future wrapper.
            val cancellable = event as? Cancellable
            for (entry in dl.entries) {
                if (cancellable?.isCancelled == true) break
                invokeEntry(entry, event)
            }
            CompletableFuture.completedFuture(event)
        }
    }

    /**
     * Resolves the [DispatchList] for the given event, returning [EMPTY_DISPATCH] if no handlers exist for it.
     * The empty result is never written into [dispatchCache], so an unlistened event type does not grow the cache.
     */
    private fun resolveDispatchList(event: Event): DispatchList {
        val concreteClass = event::class.java
        val cached = dispatchCache[concreteClass]
        return when {
            cached != null -> cached
            supertypes(concreteClass).any { listeners[it]?.isNotEmpty() == true }
                || wildcardListeners.isNotEmpty() ->
                buildAndCache(concreteClass)

            else -> EMPTY_DISPATCH
        }
    }

    /**
     * Builds and caches the [DispatchList] for [concreteClass], without ever leaving a stale entry behind.
     *
     * Protocol: sample [epoch], build, insert, re-read [epoch]; if it moved, remove our entry.
     * Mutators do: change listener list, bump [epoch], evict entries (all volatile/CHM operations).
     * Suppose our snapshot missed a mutation `M`. Then `M`'s list change came after our list read, so `M`'s
     * epoch bump came after our first epoch sample. Either `M`'s eviction runs after our insert (and evicts
     * the entry), or it ran before our insert, in which case `M`'s bump (which precedes its eviction)
     * is visible to our re-read and we remove the entry ourselves. Either way no stale entry survives.
     * The list returned to *this* post may be stale, which is equivalent to the post having happened just
     * before `M`; subsequent posts rebuild.
     *
     * The re-check can also withdraw a valid entry (an unrelated mutation bumped the epoch); that costs one
     * rebuild on a later post and never affects correctness. Cache hits do not touch [epoch].
     */
    private fun buildAndCache(concreteClass: Class<*>): DispatchList {
        val before = epoch
        val dl = dispatchCache.computeIfAbsent(concreteClass, ::buildDispatchList)
        if (epoch != before) dispatchCache.remove(concreteClass, dl)
        return dl
    }

    /**
     * Builds a chained [CompletableFuture] that dispatches all [entries] in priority order,
     * preserving mutation visibility between handlers. Async entries are submitted to [executor];
     * sync entries that follow an async one are chained via `thenRun` to ensure they observe
     * all mutations from higher-priority async handlers.
     *
     * Cancellation is checked via [guard] (an [AsyncCancellableGuard] wrapping the event's
     * [Cancellable] interface, if present), making cross-thread cancellation visibility automatic.
     *
     * Exceptions from handlers are routed to [exceptionHandler]. The future never completes
     * exceptionally due to handler errors; only infrastructure failures (e.g. executor rejection)
     * propagate exceptionally.
     *
     * @return A [CompletableFuture] that completes when all handlers have finished.
     *         After joining, call [AsyncCancellableGuard.flush] to write the final cancellation
     *         state back to the original event.
     */
    private fun <T : Event> buildDispatchChain(
        event: T,
        entries: Array<ListenerEntry>,
        executor: Executor,
        guard: AsyncCancellableGuard?,
    ): CompletableFuture<*> {
        var chain: CompletableFuture<*> = CompletableFuture.completedFuture(null)
        var hasAsyncInChain = false

        for (entry in entries) {
            // Sync the guard from the event before every check, not just inside chainAsync/chainSync.
            // Handlers invoked directly in the leading sync prefix (the `else` branch below)
            // write to the event directly and never touch the guard on their own.
            // Before the first async submission, all handlers are invoked synchronously
            // and sequentially on the posting thread, so cancellation written by the
            // preceding handler is observed here before the next handler is considered.
            guard?.syncFromDelegate()
            if (guard?.isCancelled == true) break
            chain = when {
                entry.async -> chainAsync(chain, entry, event, guard, executor).also { hasAsyncInChain = true }
                hasAsyncInChain -> chainSync(chain, entry, event, guard)
                else -> {
                    invokeEntry(entry, event); chain
                }
            }
        }
        return chain
    }

    /** Appends an async handler step to [chain], dispatched on [executor]. */
    private fun chainAsync(
        chain: CompletableFuture<*>,
        entry: ListenerEntry,
        event: Event,
        guard: AsyncCancellableGuard?,
        executor: Executor,
    ) = chain.thenRunAsync({
        // Sync the atomic from the delegate under the happens-before edge provided by the
        // prior future's completion, then check before invoking.
        guard?.syncFromDelegate()
        if (guard?.isCancelled != true) invokeEntry(entry, event)
    }, executor)

    /** Appends a sync handler step to [chain] (runs on the completing thread of the prior step). */
    private fun chainSync(
        chain: CompletableFuture<*>,
        entry: ListenerEntry,
        event: Event,
        guard: AsyncCancellableGuard?,
    ) = chain.thenRun {
        guard?.syncFromDelegate()
        if (guard?.isCancelled == true) return@thenRun
        invokeEntry(entry, event)
    }

    /** Invokes [entry] directly, routing any exception to [exceptionHandler]. */
    private fun invokeEntry(entry: ListenerEntry, event: Event) {
        try {
            entry.invoke(event)
        } catch (t: Throwable) {
            try {
                exceptionHandler(t)
            } catch (secondary: Throwable) {
                // A misbehaving exceptionHandler must never violate the "never propagates
                // out of post/postAsync" contract (D5). There is nowhere left to route this,
                // so it goes to stderr as a last resort rather than escaping or being dropped.
                secondary.printStackTrace()
            }
        }
    }

    override fun isListening(eventClass: Class<out Event>): Boolean =
        supertypes(eventClass).any { listeners[it]?.isNotEmpty() == true }

    override fun isListeningAll(): Boolean = wildcardListeners.isNotEmpty()

    //  Dispatch list builder

    /**
     * Merges all listener lists for [eventClass] and every supertype (superclasses
     * + interfaces, excluding [Any]) into a single priority-sorted list.
     * Wildcard listeners from [wildcardListeners] are also merged in, so they
     * participate in the same priority ordering as typed handlers.
     *
     * Called at most once per concrete event type (result is cached in [dispatchCache]).
     */
    private fun buildDispatchList(eventClass: Class<*>): DispatchList {
        val types = supertypes(eventClass)
        val merged = types
            .flatMap { listeners[it].orEmpty() }
            .plus(wildcardListeners)
            .sortedByDescending { it.priority }
        return DispatchList(merged.toTypedArray(), merged.any { it.async }, types)
    }

    /**
     * Evicts only the [dispatchCache] entries whose supertype closure includes any of
     * [eventTypes], leaving unrelated cached dispatch lists warm.
     *
     * A cached entry for concrete class `C` depends on `listeners[t]` for every `t` in
     * `C`'s supertype closure (see [buildDispatchList]); it is stale exactly when one of
     * those `t` is in [eventTypes]. This is necessary and sufficient invalidation for any
     * mutation scoped to specific event types. Wildcard mutations require a full clear
     * instead, since [wildcardListeners] contributes to every cached entry regardless of type.
     *
     * Must be called with [lock] held.
     */
    private fun invalidate(eventTypes: Set<Class<*>>) {
        if (eventTypes.isEmpty()) return
        epoch++ // after the caller's list mutation, before eviction; see [buildAndCache]
        dispatchCache.entries.removeIf { (_, dl) -> dl.supertypesOfConcreteClass.any { it in eventTypes } }
    }

    /**
     * Evicts every [dispatchCache] entry. Same ordering contract as [invalidate]; must be called with
     * [lock] held, after the listener lists have been changed.
     */
    private fun invalidateAll() {
        epoch++
        dispatchCache.clear()
    }

    /**
     * Returns the full supertype hierarchy of [klass] in breadth-first order,
     * including [klass] itself, all superclasses, and all implemented interfaces.
     * [Any] / [Object] is excluded.
     */
    private fun supertypes(klass: Class<*>): List<Class<*>> = SUPERTYPES[klass]

    //  Registration helpers

    /**
     * Inserts [entry] into [list] at the correct position to maintain descending
     * priority order. Equal-priority entries are appended after existing ones,
     * preserving registration order within the same priority level.
     */
    private fun insertSorted(list: CopyOnWriteArrayList<ListenerEntry>, entry: ListenerEntry) {
        var insertAt = list.size
        for (i in list.indices) {
            if (entry.priority > list[i].priority) {
                insertAt = i; break
            }
        }
        list.add(insertAt, entry)
    }

    /**
     * Compiles a [ListenerEntry] for [method] and appends it to the appropriate
     * listener list in [listeners].
     *
     * The invoker factory is looked up (or built) from [invokerFactoryCache] so
     * [LambdaMetafactory] is called at most once per [Method] per JVM lifetime.
     * For instance methods the factory is then called with [instance] to bind
     * the receiver into a `(Event) -> Unit`.
     *
     * Caller must have already validated [method] via [validHandlers].
     *
     * @param method     The handler method to register.
     * @param annotation The [Subscribe] annotation on [method].
     * @param instance   Subscriber object for instance methods; `null` for static.
     * @param owner      Registration owner stored on [ListenerEntry.owner]: the subscriber's
     *                   runtime class for `subscribe(obj)`, or the target class for `subscribeStatic`.
     */
    private fun register(method: Method, annotation: Subscribe, instance: Any?, owner: Class<*>) {
        val eventType = method.parameterTypes[0]
        val factory = invokerFactoryCache.getOrPut(method) { buildInvokerFactory(method) }
        if (factory.usesReflection) reflectionFallbacks.increment()
        val invoker = factory.create(instance)
        val entry = ListenerEntry(annotation.priority, instance, owner, annotation.async, invoker)
        insertSorted(listeners.getOrPut(eventType) { CopyOnWriteArrayList() }, entry)
    }

    //  LambdaMetafactory / reflection invoker

    /**
     * Builds an **unbound** invoker factory for [method] and returns it as a
     * `(instance: Any?) -> (Event) -> Unit`.
     *
     * ### Static methods
     * The returned factory ignores its argument and always returns the same
     * pre-built `(Event) -> Unit`; the receiver-less `Consumer<Event>`
     * produced by [LambdaMetafactory] with a zero-capture `invokedType`.
     *
     * ### Instance methods
     * The returned factory accepts the subscriber instance and calls
     * `site.target.invoke(instance)` to produce a *bound* `(Event) -> Unit`.
     * Each distinct subscriber object therefore gets its own consumer while the
     * [LambdaMetafactory] call (the expensive part) is shared via the cache.
     *
     * ### Type parameters for [LambdaMetafactory]
     * - `samType     = (Object)void`; fully erased so the factory inserts a
     *   checkcast rather than requiring an exact type match at the call site.
     * - `invokedType = ()Consumer` (static) or `(DeclaringClass)Consumer` (instance).
     * - `instantiatedType = handle.type()` (static) or `handle.type()` without the receiver (instance); the
     *   concrete method signature, with the same arity as `samType`.
     *
     * Falls back to [reflectionInvokerFactory] if [LambdaMetafactory] is
     * unavailable (e.g. strongly encapsulated module); see the catch clause for exactly which failures qualify.
     */
    private fun buildInvokerFactory(method: Method): InvokerFactory {
        val isStatic = Modifier.isStatic(method.modifiers)
        return try {
            val callerLookup = MethodHandles.lookup()
            val lookup = try {
                MethodHandles.privateLookupIn(method.declaringClass, callerLookup)
            } catch (_: IllegalAccessException) {
                return reflectionInvokerFactory(method)
            }
            val handle = lookup.unreflect(method)

            if (isStatic) {
                val samType = MethodType.methodType(Void.TYPE, Any::class.java)
                val invokedType = MethodType.methodType(Consumer::class.java)
                val implType = handle.type()
                val site = LambdaMetafactory.metafactory(lookup, "accept", invokedType, samType, handle, implType)

                @Suppress("UNCHECKED_CAST")
                val consumer = site.target.invoke() as Consumer<Event>
                val invoker: (Event) -> Unit = consumer::accept
                InvokerFactory({ _ -> invoker }, usesReflection = false)
            } else {
                val declaringClass = method.declaringClass
                val samType = MethodType.methodType(Void.TYPE, Any::class.java)
                val invokedType = MethodType.methodType(Consumer::class.java, declaringClass)
                // The instantiated type must have the same arity as samType, so it excludes the receiver
                // (handle.type() leads with it for instance methods); the receiver is bound via invokedType.
                val instantiatedType = handle.type().dropParameterTypes(0, 1)
                val site = LambdaMetafactory.metafactory(lookup, "accept", invokedType, samType, handle, instantiatedType)
                val siteTarget = site.target
                InvokerFactory({ inst ->
                    @Suppress("UNCHECKED_CAST")
                    val consumer = siteTarget.invoke(inst) as Consumer<Event>
                    consumer::accept
                }, usesReflection = false)
            }
        } catch (e: Exception) {
            // Only failures meaning "this method cannot get a LambdaMetafactory invoker" fall back.
            // Anything else is a defect and propagates.
            when (e) {
                is IllegalAccessException, is SecurityException, is LambdaConversionException ->
                    reflectionInvokerFactory(method)

                else -> throw e
            }
        }
    }

    /**
     * Reflection-based fallback factory used when [LambdaMetafactory] is unavailable.
     *
     * Sets [Method.isAccessible] to `true` once at factory-build time so the
     * per-call overhead is just [Method.invoke] rather than an access check on
     * every dispatch. [InvocationTargetException] is unwrapped so the original
     * cause reaches the bus's [exceptionHandler], not the wrapper.
     *
     * Returns an [InvokerFactory] with the same shape as [buildInvokerFactory], flagged
     * [InvokerFactory.usesReflection], so callers treat both paths identically.
     */
    internal fun reflectionInvokerFactory(method: Method): InvokerFactory {
        method.isAccessible = true
        return if (Modifier.isStatic(method.modifiers)) {
            val invoker: (Event) -> Unit = { e ->
                try {
                    method.invoke(null, e)
                } catch (ite: InvocationTargetException) {
                    throw ite.cause ?: ite
                }
            }
            InvokerFactory({ _ -> invoker }, usesReflection = true)
        } else {
            InvokerFactory({ inst ->
                { e ->
                    try {
                        method.invoke(inst, e)
                    } catch (ite: InvocationTargetException) {
                        throw ite.cause ?: ite
                    }
                }
            }, usesReflection = true)
        }
    }

    //  Reflection helpers

    /**
     * Returns all declared methods from [klass] and its entire superclass chain,
     * stopping before [Any]. Synthetic and bridge methods are excluded to avoid
     * picking up Kotlin-generated accessor lambdas or Java bridge overrides.
     *
     * **Override deduplication:** if a subclass declares a method with the same name
     * and parameter types as a superclass method, only the subclass version is included.
     * This prevents double-dispatch when both the override and the original are
     * annotated with [@Subscribe][Subscribe] (or when the subclass overrides
     * without re-annotating but the base class has the annotation).
     *
     * Interfaces are intentionally **not** walked here; interface default methods
     * are not valid handler sites, and static `@JvmStatic` methods on Kotlin
     * companion objects are already visible on the companion's class itself.
     */
    private fun allDeclaredMethods(klass: Class<*>): List<Method> =
        generateSequence(klass) { it.superclass }
            .takeWhile { it != Any::class.java }
            .flatMap { it.declaredMethods.asSequence() }
            .filterNot { it.isSynthetic || it.isBridge }
            .distinctBy { it.name to it.parameterTypes.toList() }
            .toList()

    /**
     * Returns handler methods on [klass] satisfying the requirements of [@Subscribe][Subscribe]:
     * annotated, correct staticness, Unit/void return, and exactly one [Event]-assignable parameter,
     * paired with their resolved annotation.
     */
    private fun validHandlers(klass: Class<*>, static: Boolean): List<Pair<Method, Subscribe>> =
        allDeclaredMethods(klass).mapNotNull { method ->
            val annotation = method.getAnnotation(Subscribe::class.java) ?: return@mapNotNull null
            if (Modifier.isStatic(method.modifiers) != static) return@mapNotNull null
            if (method.returnType != Void.TYPE) return@mapNotNull null
            if (method.parameterCount != 1) return@mapNotNull null
            if (!Event::class.java.isAssignableFrom(method.parameterTypes[0])) return@mapNotNull null
            method to annotation
        }
}
