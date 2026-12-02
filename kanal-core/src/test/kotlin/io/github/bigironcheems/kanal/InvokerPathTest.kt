package io.github.bigironcheems.kanal

import kotlin.test.*

/**
 * Annotated handlers are meant to be dispatched through a `LambdaMetafactory` invoker, with reflection only
 * as a fallback. A failure to build the invoker is swallowed and silently falls back, so it is invisible
 * to behavioural tests; these check the stack of a throwing handler for reflection frames instead.
 */
class InvokerPathTest {

    class Ev : Event

    class InstanceHandler {
        @Subscribe
        fun on(e: Ev): Unit = throw IllegalStateException("boom")
    }

    object StaticHandler {
        @JvmStatic
        @Subscribe
        fun on(e: Ev): Unit = throw IllegalStateException("boom")
    }

    /**
     * Only the frames between the handler and the bus's `invokeEntry` are inspected; frames below it
     * belong to the test runner, which may itself use reflection.
     */
    private fun usesReflection(t: Throwable): Boolean = t.stackTrace.takeWhile { it.methodName != "invokeEntry" }.any {
        it.className == "java.lang.reflect.Method" ||
            it.className.startsWith("jdk.internal.reflect.") ||
            it.className.contains("reflectionInvokerFactory")
    }

    @Test
    fun `instance handler is not dispatched through reflection`() {
        var caught: Throwable? = null
        val bus = EventBus { caught = it }
        bus.subscribe(InstanceHandler())
        bus.post(Ev())

        val t = checkNotNull(caught) { "handler exception not routed" }
        assertIs<IllegalStateException>(t)
        assertFalse(usesReflection(t), t.stackTrace.joinToString("\n"))
    }

    @Test
    fun `static handler is not dispatched through reflection`() {
        var caught: Throwable? = null
        val bus = EventBus { caught = it }
        bus.subscribeStatic(StaticHandler::class.java)
        bus.post(Ev())

        val t = checkNotNull(caught) { "handler exception not routed" }
        assertIs<IllegalStateException>(t)
        assertFalse(usesReflection(t), t.stackTrace.joinToString("\n"))
    }
}
