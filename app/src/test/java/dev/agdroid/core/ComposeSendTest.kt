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

    @Test fun dropBeforeOnlyCancelsOlderEpochAndKeepsNewerReclaimSend() {
        // отправка на новом attach (epoch=3) не должна отменяться запоздалым сбросом старого reader (epoch=2)
        send.send("echo ok", epoch = 3)
        send.dropBefore(2)
        fire()
        assertEquals(listOf("echo ok", "\r"), wrote)

        // а сброс с большей эпохой (epoch=4) отменяет Enter, поставленный при epoch=3
        send.send("danger", epoch = 3)
        send.dropBefore(4)
        fire()
        assertEquals(listOf("echo ok", "\r", "danger"), wrote)
        assertFalse(send.sending)
    }
}
