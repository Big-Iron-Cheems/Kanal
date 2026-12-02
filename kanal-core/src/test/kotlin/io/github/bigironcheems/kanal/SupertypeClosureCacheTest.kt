package io.github.bigironcheems.kanal

import kotlin.test.*

/**
 * The supertype closure of an event class is memoized process-wide. These tests pin down that
 * memoization never leaks listener state: handler visibility must follow subscribe/unsubscribe
 * for classes whose closure was already computed by an earlier post.
 */
class SupertypeClosureCacheTest {

    interface Base : Event
    class Child : Base

    @Test
    fun `post of an unlistened type, then subscribe to its supertype, delivers`() {
        val bus = EventBus()
        bus.post(Child())

        var hits = 0
        bus.subscribe<Base> { hits++ }
        bus.post(Child())

        assertEquals(1, hits)
    }

    @Test
    fun `unsubscribing a supertype handler stops delivery after the closure was cached`() {
        val bus = EventBus()
        var hits = 0
        val sub = bus.subscribe<Base> { hits++ }
        bus.post(Child())
        sub.cancel()
        bus.post(Child())

        assertEquals(1, hits)
        assertFalse(bus.isListening(Child::class.java))
    }

    @Test
    fun `closure is shared across buses without sharing listeners`() {
        val a = EventBus()
        val b = EventBus()
        var hits = 0
        a.subscribe<Base> { hits++ }
        a.post(Child())
        b.post(Child())

        assertEquals(1, hits)
        assertTrue(a.isListening(Child::class.java))
        assertFalse(b.isListening(Child::class.java))
    }

    @Test
    fun `wildcard registered after the closure was cached delivers, and stops after cancel`() {
        val bus = EventBus()
        bus.post(Child())

        var hits = 0
        val sub = bus.subscribeAll(Priority.NORMAL) { hits++ }
        bus.post(Child())
        sub.cancel()
        bus.post(Child())

        assertEquals(1, hits)
    }
}
