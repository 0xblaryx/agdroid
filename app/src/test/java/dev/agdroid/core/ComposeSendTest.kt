package dev.agdroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ComposeSendTest {
    private val wrote = mutableListOf<String>()
    private val timers = mutableListOf<() -> Unit>()
    private val send = ComposeSend(paste = { wrote += it }, enter = { wrote += "\r" }, later = { _, action ->
        var live = true
        timers += { if (live) action() }
        ({ live = false })
    })

    private fun fire() = timers.toList().also { timers.clear() }.forEach { it() }

    @Test fun enterGoesSeparatelyAfterThePasteAndNotOnceInputClosed() {
        send.send("hi")
        assertEquals(listOf("hi"), wrote)
        // второй «Отправить», пока Enter первого не ушёл, не вставляет текст ещё раз
        assertFalse(send.send("hi"))
        fire()
        assertEquals(listOf("hi", "\r"), wrote)

        send.send("rm -rf build")
        send.drop() // мак забрал панель до Enter
        fire()
        assertEquals(listOf("hi", "\r", "rm -rf build"), wrote)
        assertFalse(send.sending)
    }

    @Test fun sendDeliveredClearsDeliveredPasteEvenAfterDropWhileSuppressingReturn() {
        var settledCallback: ((Boolean) -> Unit)? = null
        var doneResult: Boolean? = null
        var enterCalled = false
        send.sendDelivered(
            pasteAsync = { cb -> settledCallback = cb },
            enterAction = { enterCalled = true },
            done = { doneResult = it },
        )
        // Leadership lost after paste flushed on wire, before Main runs callback:
        send.drop()
        settledCallback!!.invoke(true)
        fire()
        // Confirmed paste delivery STILL reports true (so delivered draft clears once), while Return is suppressed!
        org.junit.Assert.assertEquals(true, doneResult)
        assertFalse(enterCalled)
        assertFalse(send.sending)

        // Rejected/discarded paste reports false and does NOT arm Return.
        var rejectedDone: Boolean? = null
        send.sendDelivered(
            pasteAsync = { cb -> cb(false) },
            enterAction = { enterCalled = true },
            done = { rejectedDone = it },
        )
        fire()
        org.junit.Assert.assertEquals(false, rejectedDone)
        assertFalse(enterCalled)
        assertFalse(send.sending)
    }
}
