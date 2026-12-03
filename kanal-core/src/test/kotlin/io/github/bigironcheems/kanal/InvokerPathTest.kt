package io.github.bigironcheems.kanal

import io.github.bigironcheems.kanal.internal.SimpleEventBus
import kotlin.test.*

/**
 * Annotated handlers are dispatched through a `LambdaMetafactory` invoker, with reflection only as a
 * fallback. A failure to build the invoker falls back silently and is invisible to behavioural tests, so
 * these tests assert on the bus's fallback counter for every supported handler shape, and exercise the
 * fallback factory directly.
 */
class InvokerPathTest {

    class Ev : Event

    // Handler shapes

    class PublicInstance {
        var hits = 0

        @Subscribe
        fun on(e: Ev) {
            hits++
        }
    }

    class PrivateMethod {
        var hits = 0

        @Subscribe
        private fun on(e: Ev) {
            hits++
        }
    }

    private class PrivateClass {
        var hits = 0

        @Subscribe
        fun on(e: Ev) {
            hits++
        }
    }

    abstract class Base {
        var hits = 0

        @Subscribe
        fun on(e: Ev) {
            hits++
        }
    }

    class Derived : Base()

    object KotlinObject {
        var hits = 0

        @Subscribe
        fun on(e: Ev) {
            hits++
        }
    }

    object StaticInObject {
        var hits = 0

        @JvmStatic
        @Subscribe
        fun on(e: Ev) {
            hits++
        }
    }

    private fun fallbacks(bus: EventBus): Long = (bus as SimpleEventBus).reflectionFallbackCount

    // Supported shapes never fall back

    @Test
    fun `public instance handler uses an invoker`() {
        val bus = EventBus()
        val h = PublicInstance()
        bus.subscribe(h)
        bus.post(Ev())
        assertEquals(1, h.hits)
        assertEquals(0, fallbacks(bus))
    }

    @Test
    fun `private handler method uses an invoker`() {
        val bus = EventBus()
        val h = PrivateMethod()
        bus.subscribe(h)
        bus.post(Ev())
        assertEquals(1, h.hits)
        assertEquals(0, fallbacks(bus))
    }

    @Test
    fun `private handler class uses an invoker`() {
        val bus = EventBus()
        val h = PrivateClass()
        bus.subscribe(h)
        bus.post(Ev())
        assertEquals(1, h.hits)
        assertEquals(0, fallbacks(bus))
    }

    @Test
    fun `handler inherited from a base class uses an invoker`() {
        val bus = EventBus()
        val h = Derived()
        bus.subscribe(h)
        bus.post(Ev())
        assertEquals(1, h.hits)
        assertEquals(0, fallbacks(bus))
    }

    @Test
    fun `anonymous object handler uses an invoker`() {
        val bus = EventBus()
        var hits = 0
        bus.subscribe(object {
            @Subscribe
            fun on(e: Ev) {
                hits++
            }
        })
        bus.post(Ev())
        assertEquals(1, hits)
        assertEquals(0, fallbacks(bus))
    }

    @Test
    fun `kotlin object instance handler uses an invoker`() {
        val bus = EventBus()
        KotlinObject.hits = 0
        bus.subscribe(KotlinObject)
        bus.post(Ev())
        assertEquals(1, KotlinObject.hits)
        assertEquals(0, fallbacks(bus))
    }

    @Test
    fun `static handler uses an invoker`() {
        val bus = EventBus()
        StaticInObject.hits = 0
        bus.subscribeStatic(StaticInObject::class.java)
        bus.post(Ev())
        assertEquals(1, StaticInObject.hits)
        assertEquals(0, fallbacks(bus))
    }

    @Test
    fun `counter is per bus and independent of the shared factory cache`() {
        // Same Method on a second bus: the factory is already cached, the count must still be per bus.
        val a = EventBus()
        val b = EventBus()
        a.subscribe(PublicInstance())
        b.subscribe(PublicInstance())
        assertEquals(0, fallbacks(a))
        assertEquals(0, fallbacks(b))
    }

    // The reflection fallback itself

    private val method = PublicInstance::class.java.getDeclaredMethod("on", Ev::class.java)

    @Test
    fun `reflection factory is flagged and invokes an instance handler`() {
        val factory = SimpleEventBus().reflectionInvokerFactory(method)
        assertTrue(factory.usesReflection)

        val h = PublicInstance()
        factory.create(h)(Ev())
        assertEquals(1, h.hits)
    }

    @Test
    fun `reflection factory invokes a static handler`() {
        val m = StaticInObject::class.java.getDeclaredMethod("on", Ev::class.java)
        val factory = SimpleEventBus().reflectionInvokerFactory(m)
        assertTrue(factory.usesReflection)

        StaticInObject.hits = 0
        factory.create(null)(Ev())
        assertEquals(1, StaticInObject.hits)
    }

    class Thrower {
        @Subscribe
        fun on(e: Ev): Unit = throw IllegalStateException("boom")
    }

    @Test
    fun `reflection factory unwraps the handler's exception`() {
        val m = Thrower::class.java.getDeclaredMethod("on", Ev::class.java)
        val invoker = SimpleEventBus().reflectionInvokerFactory(m).create(Thrower())
        val e = assertFailsWith<IllegalStateException> { invoker(Ev()) }
        assertEquals("boom", e.message)
    }
}
