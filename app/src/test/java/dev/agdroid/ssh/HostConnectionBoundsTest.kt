package dev.agdroid.ssh

import com.termux.terminal.RemotePty
import dev.agdroid.R
import dev.agdroid.core.CatalogEndpoint
import dev.agdroid.core.CatalogPane
import dev.agdroid.core.UiText
import org.apache.sshd.client.future.DefaultOpenFuture
import org.apache.sshd.client.future.OpenFuture
import org.apache.sshd.common.channel.Channel
import org.apache.sshd.common.channel.ChannelFactory
import org.apache.sshd.common.channel.RequestHandler
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import dev.agdroid.core.ComposeSend
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * End-to-end bounded command tests against real Apache MINA sshd + injected-clock backoff, presence isolation,
 * retry epoch, retired-attach fencing, and HostWatch gating tests.
 */
class HostConnectionBoundsTest {
    private val expectedSchedule = listOf(
        1_000L, 2_000L, 4_000L, 8_000L, 16_000L,
        30_000L, 30_000L, 30_000L, 256_000L, 300_000L, 300_000L,
    )

    private val toClose = mutableListOf<AutoCloseable>()
    private val outerPool = Executors.newCachedThreadPool { r -> Thread(r, "test-outer").apply { isDaemon = true } }

    @After fun tearDown() {
        toClose.asReversed().forEach { runCatching { it.close() } }
        toClose.clear()
        outerPool.shutdownNow()
    }

    /** Runs [block] under an independent outer deadline so a hung call fails fast instead of stalling the JVM suite. */
    private fun <T> withOuterBound(maxMs: Long = 5_000, what: String = "operation", block: () -> T): T {
        val future = outerPool.submit<T> { block() }
        return try {
            future.get(maxMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            throw AssertionError("$what exceeded independent outer bound of ${maxMs}ms")
        }
    }

    /** Controllable Apache MINA sshd for open/exec/stdin/stdout/stderr/exit stalls, EOF-before-exit, and exact sizes. */
    private class FaultySshd : AutoCloseable {
        val hostKey = ecKeyPair()
        val phoneKey = ecKeyPair()
        val hostKeyLine = ecOpenSsh(hostKey)
        val executed = CopyOnWriteArrayList<String>()
        val channelsClosed = AtomicInteger()
        val destroyedCommands = AtomicInteger()
        val liveSshSessions = AtomicInteger()
        val authAttempts = AtomicInteger()
        val attaches = CopyOnWriteArrayList<String>()
        val lastAttachChannel = AtomicReference<FaultyChannel?>(null)
        val lastAttachInput = AtomicReference<InputStream?>(null)

        @Volatile var holdNextOpen: CountDownLatch? = null
        @Volatile var holdOpens: ((Int) -> CountDownLatch?)? = null
        @Volatile var holdNextAuth: CountDownLatch? = null
        val authEntered = CountDownLatch(1)
        val openAttempts = AtomicInteger()
        @Volatile var openDelayMs: Long = 0L
        @Volatile var execDelayMs: Long = 0L
        @Volatile var holdExecReply: Boolean = false
        @Volatile var refuseNextExec: Boolean = false
        val execRefusedCount = AtomicInteger()
        @Volatile var execReceived = CountDownLatch(1)

        /** Attach controls for pre-attach presence, grid screen drop, and EOF-with-held-exit tests. */
        @Volatile var presenceBehavior: (Int) -> Boolean = { true }
        val presenceCalls = AtomicInteger()
        @Volatile var screenBehavior: (Int) -> String = { "ok:78 142 56 2 9 0\nprompt" } // "drop" | "bad" | "ok:<text>"
        val screenCalls = AtomicInteger()
        @Volatile var attachBehavior: ((attempt: Int, nonce: String, output: OutputStream, error: OutputStream, exit: ExitCallback, channel: ChannelSession, alive: AtomicBoolean) -> Unit)? = null

        val server: SshServer = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            CoreModuleProperties.WINDOW_SIZE.set(this, 32 * 1024L)
            keyPairProvider = KeyPairProvider.wrap(hostKey)
            passwordAuthenticator = null
            keyboardInteractiveAuthenticator = null
            val allowed = ecOpenSsh(phoneKey)
            setPublickeyAuthenticator { _, key, _ ->
                authAttempts.incrementAndGet()
                holdNextAuth?.also { holdNextAuth = null }?.let { gate ->
                    authEntered.countDown()
                    gate.await(10, TimeUnit.SECONDS)
                }
                PublicKeyEntry.toString(key) == allowed
            }
            addSessionListener(object : SessionListener {
                override fun sessionCreated(session: org.apache.sshd.common.session.Session) { liveSshSessions.incrementAndGet() }
                override fun sessionClosed(session: org.apache.sshd.common.session.Session) { liveSshSessions.decrementAndGet() }
            })
            channelFactories = listOf(object : ChannelFactory {
                override fun getName() = "session"
                override fun createChannel(session: org.apache.sshd.common.session.Session): Channel = FaultyChannel()
            })
            setCommandFactory { _, command -> FaultyCommand(command) }
            start()
        }

        fun connect(): HostConnection = HostConnection.open(
            "127.0.0.1", server.port, "me", HostCheck.Pinned(hostKeyLine), HostConnection.Auth.Key(phoneKey),
        )

        override fun close() = server.stop(true)

        inner class FaultyChannel : ChannelSession() {
            override fun doInit(buffer: Buffer): OpenFuture {
                val n = openAttempts.incrementAndGet()
                val gate = holdOpens?.invoke(n) ?: holdNextOpen?.also { holdNextOpen = null }
                val delay = openDelayMs
                if (gate != null || delay > 0L) {
                    val future = DefaultOpenFuture(this, this)
                    thread(name = "sshd-delayed-open", isDaemon = true) {
                        if (gate != null) gate.await(10, TimeUnit.SECONDS)
                        else Thread.sleep(delay)
                        try {
                            if (!isClosing && !isClosed && session.isOpen) {
                                signalChannelOpenSuccess()
                                future.setOpened()
                                notifyStateChanged("doInit")
                            }
                        } catch (t: Throwable) {
                            future.setException(t)
                        }
                    }
                    return future
                }
                return super.doInit(buffer)
            }

            override fun handleExec(type: String, buffer: Buffer, wantReply: Boolean): RequestHandler.Result {
                if (refuseNextExec) {
                    refuseNextExec = false
                    execRefusedCount.incrementAndGet()
                    if (wantReply) {
                        val reply = session.createBuffer(org.apache.sshd.common.SshConstants.SSH_MSG_CHANNEL_FAILURE, 5)
                        reply.putUInt(recipient)
                        session.writePacket(reply)
                    }
                    return RequestHandler.Result.Replied
                }
                if (holdExecReply) {
                    holdExecReply = false
                    execReceived.countDown()
                    return RequestHandler.Result.Replied
                }
                val delay = execDelayMs
                if (delay > 0L) Thread.sleep(delay)
                return super.handleExec(type, buffer, wantReply)
            }

            fun emitEof() {
                sendEof().verify(5, TimeUnit.SECONDS)
            }

            override fun closeImmediately0() {
                channelsClosed.incrementAndGet()
                super.closeImmediately0()
            }
        }

        private inner class FaultyCommand(private val command: String) : Command {
            private lateinit var input: InputStream
            private lateinit var output: OutputStream
            private lateinit var error: OutputStream
            private lateinit var exit: ExitCallback
            private val alive = AtomicBoolean(true)
            @Volatile private var worker: Thread? = null

            override fun setInputStream(`in`: InputStream) { input = `in` }
            override fun setOutputStream(out: OutputStream) { output = out }
            override fun setErrorStream(err: OutputStream) { error = err }
            override fun setExitCallback(callback: ExitCallback) { exit = callback }

            override fun destroy(channel: ChannelSession) {
                alive.set(false)
                destroyedCommands.incrementAndGet()
                worker?.interrupt()
            }

            override fun start(channel: ChannelSession, env: Environment) {
                executed += command
                worker = thread(name = "faulty-cmd", isDaemon = true) {
                    try {
                        when {
                            command == "echo-sibling" -> {
                                val reader = input.bufferedReader()
                                while (alive.get()) {
                                    val line = reader.readLine() ?: break
                                    output.write(("echo:$line\n").toByteArray())
                                    output.flush()
                                }
                                exit.onExit(0)
                            }
                            command == "ok" -> {
                                output.write("ok\n".toByteArray())
                                output.flush()
                                exit.onExit(0)
                            }
                            command.contains("question presence") -> {
                                val ok = presenceBehavior(presenceCalls.incrementAndGet())
                                output.write((if (ok) """{"ok":true}""" else """{"ok":false}""").toByteArray())
                                output.write('\n'.code)
                                output.flush()
                                exit.onExit(if (ok) 0 else 1)
                            }
                            command.contains("' 'screen' '") -> {
                                val call = screenCalls.incrementAndGet()
                                val mode = screenBehavior(call)
                                when {
                                    mode == "drop" -> channel.session.close(true)
                                    mode == "bad" -> {
                                        output.write("not-a-grid\n".toByteArray())
                                        output.flush()
                                        exit.onExit(0)
                                    }
                                    mode.startsWith("ok:") -> {
                                        output.write((mode.removePrefix("ok:") + "\n").toByteArray())
                                        output.flush()
                                        exit.onExit(0)
                                    }
                                    else -> exit.onExit(1)
                                }
                            }
                            command.contains("' 'attach' '") -> {
                                attaches += command
                                lastAttachChannel.set(channel as FaultyChannel)
                                lastAttachInput.set(input)
                                val attempt = attaches.size
                                val nonce = Regex("'ZMX_MANAGED=([0-9a-f]+)'").find(command)!!.groupValues[1]
                                val custom = attachBehavior
                                if (custom != null) {
                                    custom(attempt, nonce, output, error, exit, channel, alive)
                                } else {
                                    output.write("hello\u001b]2;zmx-role;$nonce:leader:$attempt\u001b\\".toByteArray())
                                    output.flush()
                                    while (alive.get() && input.read() >= 0) {}
                                }
                            }
                            command == "cumulative-slow" -> {
                                Thread.sleep(90)
                                output.write("part\n".toByteArray())
                                output.flush()
                                Thread.sleep(90)
                                if (alive.get()) exit.onExit(0)
                            }
                            command == "stall-stdin" -> {
                                while (alive.get()) Thread.sleep(50)
                            }
                            command == "stall-stdout" -> {
                                output.write("partial".toByteArray())
                                output.flush()
                                while (alive.get()) Thread.sleep(50)
                            }
                            command == "stall-stderr" -> {
                                error.write("partial-err".toByteArray())
                                error.flush()
                                while (alive.get()) Thread.sleep(50)
                            }
                            command == "missing-exit" -> {
                                output.write("finished-body\n".toByteArray())
                                output.flush()
                                (channel as FaultyChannel).emitEof()
                                while (alive.get()) Thread.sleep(50)
                            }
                            command == "stderr-saturation" -> {
                                val errChunk = ByteArray(16 * 1024) { 'E'.code.toByte() }
                                val outChunk = ByteArray(8 * 1024) { 'O'.code.toByte() }
                                repeat(8) {
                                    repeat(4) {
                                        error.write(errChunk)
                                        error.flush()
                                    }
                                    output.write(outChunk)
                                    output.flush()
                                }
                                exit.onExit(0)
                            }
                            command.startsWith("bytes:") -> {
                                val count = command.removePrefix("bytes:").toInt()
                                val chunk = ByteArray(16 * 1024) { 'a'.code.toByte() }
                                var left = count
                                while (left > 0 && alive.get()) {
                                    val n = minOf(left, chunk.size)
                                    output.write(chunk, 0, n)
                                    left -= n
                                }
                                output.flush()
                                if (alive.get()) exit.onExit(0)
                            }
                            else -> {
                                output.write("unknown\n".toByteArray())
                                output.flush()
                                exit.onExit(0)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    private fun openSibling(conn: HostConnection): Pair<com.trilead.ssh2.Session, (String) -> String> {
        val sibling = conn.open("echo-sibling")
        val reader = sibling.stdout.bufferedReader()
        val writer = sibling.stdin
        val roundTrip: (String) -> String = { msg ->
            withOuterBound(3_000, "sibling echo($msg)") {
                writer.write((msg + "\n").toByteArray())
                writer.flush()
                reader.readLine() ?: throw AssertionError("sibling channel closed unexpectedly")
            }
        }
        assertEquals("echo:ping-before", roundTrip("ping-before"))
        return sibling to roundTrip
    }

    private fun assertFailsPromptlyWithTimeout(timeoutMs: Long = 250, block: () -> Unit) {
        val startNanos = System.nanoTime()
        withOuterBound(timeoutMs + 2_000, "bounded command timeout") {
            try {
                block()
                fail("expected CommandTimeoutException")
            } catch (e: CommandTimeoutException) {
                assertEquals(R.string.command_timed_out, e.text.id)
            }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertTrue("took ${elapsedMs}ms for ${timeoutMs}ms deadline", elapsedMs < timeoutMs + 1500)
    }

    @Test fun blockedOpenFailsPromptlyPreservesSiblingAndDoesNotBlockCloseWhileOpenStillHeld() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        val (sibling, echo) = openSibling(conn)
        toClose += AutoCloseable { runCatching { sibling.close() } }

        val gate1 = CountDownLatch(1)
        val gate2 = CountDownLatch(1)
        try {
            sshd.holdNextOpen = gate1
            val closedBefore = sshd.channelsClosed.get()
            assertFailsPromptlyWithTimeout(timeoutMs = 200) {
                conn.run("late-never-run", timeoutMs = 200)
            }
            assertEquals("echo:while-open-held", echo("while-open-held"))
            // Second overlapping run() while gate1 is still held also fails promptly (bounded admission).
            assertFailsPromptlyWithTimeout(timeoutMs = 150) {
                conn.run("second-while-held", timeoutMs = 150)
            }
            assertEquals("echo:still-alive-held", echo("still-alive-held"))

            // Request-scoped connection: timeout + close() returns promptly and aborts its socket while gate2 is held.
            val reqConn = sshd.connect()
            sshd.holdNextOpen = gate2
            withOuterBound(2_000, "request timeout + close while open still held") {
                assertFailsPromptlyWithTimeout(timeoutMs = 200) {
                    try {
                        reqConn.run("req-never-run", timeoutMs = 200)
                    } finally {
                        reqConn.close()
                    }
                }
            }

            gate1.countDown()
            gate2.countDown()
            val deadline = System.currentTimeMillis() + 3000
            while (sshd.channelsClosed.get() <= closedBefore && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue("late channel should have closed", sshd.channelsClosed.get() > closedBefore)
            assertEquals("ok\n", withOuterBound(3_000) { conn.run("ok", timeoutMs = 3000).stdout })
            assertFalse("abandoned command must never execute: ${sshd.executed}", "late-never-run" in sshd.executed)
            assertFalse("second command must never execute: ${sshd.executed}", "second-while-held" in sshd.executed)
            assertFalse("request command must never execute: ${sshd.executed}", "req-never-run" in sshd.executed)
        } finally {
            gate1.countDown()
            gate2.countDown()
        }
    }

    @Test fun retiringMultipleStuckOpenConnectionsFreesWorkersSocketsAndAllowsHealthyLinkProgress() {
        val stuckSshd = FaultySshd().also { toClose += it }
        val healthySshd = FaultySshd().also { toClose += it }
        val healthyConn = healthySshd.connect().also { toClose += it }
        val heldGates = List(5) { CountDownLatch(1) }
        val gateIdx = AtomicInteger(0)
        stuckSshd.holdOpens = { heldGates[gateIdx.getAndIncrement() % heldGates.size] }

        try {
            // Open 5 fresh connections whose OPEN never answers, time out each, and retire each WITHOUT releasing any gate.
            repeat(5) { i ->
                val c = stuckSshd.connect()
                assertFailsPromptlyWithTimeout(timeoutMs = 150) {
                    try {
                        c.run("stuck-$i", timeoutMs = 150)
                    } finally {
                        c.close()
                    }
                }
            }

            // BEFORE releasing any held server gate: all 5 retired sockets must have closed on the server and both
            // ioPool and closePool must drain back to 0 active workers!
            val deadline = System.currentTimeMillis() + 3000
            while ((stuckSshd.liveSshSessions.get() > 0 || HostConnection.activeIoWorkers() > 0 || HostConnection.activeCloseWorkers() > 0) &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(20)
            }
            assertEquals("all 5 retired sockets must close before gate release", 0, stuckSshd.liveSshSessions.get())
            assertEquals("ioPool must not leak open workers", 0, HostConnection.activeIoWorkers())
            assertEquals("closePool must not leak close workers", 0, HostConnection.activeCloseWorkers())

            // Unrelated healthy link makes immediate progress while all 5 server gates are still held.
            assertEquals("ok\n", withOuterBound(3_000) { healthyConn.run("ok", timeoutMs = 3_000).stdout })
            assertTrue("no stuck command executed: ${stuckSshd.executed}", stuckSshd.executed.isEmpty())
        } finally {
            heldGates.forEach { it.countDown() }
        }
    }

    @Test fun blockedExecFailsWithinDeadlineClosesChannelAndPreservesSibling() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        val (sibling, echo) = openSibling(conn)
        toClose += AutoCloseable { runCatching { sibling.close() } }

        sshd.holdExecReply = true
        val closedBefore = sshd.channelsClosed.get()
        assertFailsPromptlyWithTimeout(timeoutMs = 200) {
            conn.run("blocked-exec", timeoutMs = 200)
        }
        assertTrue(sshd.execReceived.await(2, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 3000
        while (sshd.channelsClosed.get() <= closedBefore && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("exec channel should close on timeout", sshd.channelsClosed.get() > closedBefore)
        assertEquals("echo:after-exec-timeout", echo("after-exec-timeout"))
        assertEquals("ok\n", withOuterBound(3_000) { conn.run("ok", timeoutMs = 3000).stdout })
    }

    @Test fun lateExecAfterTimeoutNeverWritesStdinBytesEvenWhileCloseIsGated() {
        val execEntered = CountDownLatch(1)
        val releaseExec = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val closeEntered = CountDownLatch(1)
        val runnerDone = CountDownLatch(1)
        val stdinBytes = ByteArrayOutputStream()

        val rawExecPool = Executors.newCachedThreadPool { r -> Thread(r, "late-exec-test").apply { isDaemon = true } }
        val execPool: ExecutorService = object : AbstractExecutorService() {
            override fun execute(command: Runnable) {
                rawExecPool.execute {
                    try {
                        command.run()
                    } finally {
                        runnerDone.countDown()
                    }
                }
            }
            override fun shutdown() = rawExecPool.shutdown()
            override fun shutdownNow() = rawExecPool.shutdownNow()
            override fun isShutdown() = rawExecPool.isShutdown
            override fun isTerminated() = rawExecPool.isTerminated
            override fun awaitTermination(timeout: Long, unit: TimeUnit) = rawExecPool.awaitTermination(timeout, unit)
        }
        toClose += AutoCloseable { rawExecPool.shutdownNow() }

        val ch = object : HostConnection.RunChannel {
            override fun exec(command: String) {
                execEntered.countDown()
                // Ignore interrupts just like sshlib's waitForChannelRequestResult, until test releases exec.
                while (true) {
                    try {
                        releaseExec.await(10, TimeUnit.SECONDS)
                        break
                    } catch (_: InterruptedException) {
                    }
                }
            }
            override val stdin: OutputStream = object : OutputStream() {
                override fun write(b: Int) { synchronized(stdinBytes) { stdinBytes.write(b) } }
                override fun write(b: ByteArray, off: Int, len: Int) { synchronized(stdinBytes) { stdinBytes.write(b, off, len) } }
            }
            override val stdout: InputStream = ByteArrayInputStream(ByteArray(0))
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitForExit(timeoutMs: Long): Boolean = false
            override val exitStatus: Int = 0
            override fun close() {
                closeEntered.countDown()
                releaseClose.await(10, TimeUnit.SECONDS)
            }
        }

        try {
            // 1) Let timeout reach caller while both exec and close are gated.
            assertFailsPromptlyWithTimeout(timeoutMs = 150) {
                HostConnection.runBounded(
                    openChannel = { ch },
                    command = "question answer",
                    stdin = "secret-answer\n",
                    timeoutMs = 150,
                    executor = execPool,
                )
            }
            assertTrue("exec entered", execEntered.await(2, TimeUnit.SECONDS))
            assertTrue("close entered and gated", closeEntered.await(2, TimeUnit.SECONDS))

            // 2) Release exec FIRST while close is STILL gated; await ACTUAL runner task completion before asserting 0 stdin bytes!
            releaseExec.countDown()
            assertTrue("runner worker actually completed", runnerDone.await(3, TimeUnit.SECONDS))
            assertEquals("zero stdin bytes may be written after timeout", 0, synchronized(stdinBytes) { stdinBytes.size() })
        } finally {
            releaseExec.countDown()
            releaseClose.countDown()
        }
    }

    @Test fun blockedStdinStdoutStderrAndMissingExitAllFailWithinDeadline() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        val (sibling, echo) = openSibling(conn)
        toClose += AutoCloseable { runCatching { sibling.close() } }

        assertFailsPromptlyWithTimeout(timeoutMs = 250) {
            conn.run("stall-stdin", stdin = "x".repeat(128 * 1024), timeoutMs = 250)
        }
        assertEquals("echo:after-stdin", echo("after-stdin"))

        assertFailsPromptlyWithTimeout(timeoutMs = 250) {
            conn.run("stall-stdout", timeoutMs = 250)
        }
        assertEquals("echo:after-stdout", echo("after-stdout"))

        assertFailsPromptlyWithTimeout(timeoutMs = 250) {
            conn.run("stall-stderr", timeoutMs = 250)
        }
        assertEquals("echo:after-stderr", echo("after-stderr"))

        assertFailsPromptlyWithTimeout(timeoutMs = 250) {
            conn.run("missing-exit", timeoutMs = 250)
        }
        assertEquals("echo:after-missing-exit", echo("after-missing-exit"))

        val deadline = System.currentTimeMillis() + 3000
        while (sshd.destroyedCommands.get() < 4 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("expected >=4 destroyed commands, got ${sshd.destroyedCommands.get()}", sshd.destroyedCommands.get() >= 4)
        assertEquals("ok\n", withOuterBound(3_000) { conn.run("ok", timeoutMs = 3000).stdout })
    }

    @Test fun cumulativeMultiPhaseDelayEnforcesSingleOverallDeadline() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        sshd.openDelayMs = 90
        sshd.execDelayMs = 90
        assertFailsPromptlyWithTimeout(timeoutMs = 200) {
            conn.run("cumulative-slow", timeoutMs = 200)
        }
    }

    @Test fun stuckChannelCloseOnOneCommandDoesNotBlockOtherCommandDeadlinesOrCaller() {
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        try {
            val stuckCloseChannel = object : HostConnection.RunChannel {
                override fun exec(command: String) {}
                override val stdin: OutputStream = OutputStream.nullOutputStream()
                override val stdout: InputStream = object : InputStream() {
                    override fun read(): Int {
                        try { Thread.sleep(60_000) } catch (_: InterruptedException) {}
                        return -1
                    }
                }
                override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
                override fun waitForExit(timeoutMs: Long): Boolean = true
                override val exitStatus: Int? = null
                override fun close() {
                    closeEntered.countDown()
                    releaseClose.await(10, TimeUnit.SECONDS)
                }
            }

            assertFailsPromptlyWithTimeout(timeoutMs = 150) {
                HostConnection.runBounded({ stuckCloseChannel }, "cmd-a", timeoutMs = 150)
            }
            assertTrue("command A close() should have started off-timer", closeEntered.await(2, TimeUnit.SECONDS))

            val cmdBChannel = object : HostConnection.RunChannel {
                private val closed = AtomicBoolean(false)
                override fun exec(command: String) {}
                override val stdin: OutputStream = OutputStream.nullOutputStream()
                override val stdout: InputStream = object : InputStream() {
                    override fun read(): Int {
                        while (!closed.get()) {
                            try { Thread.sleep(20) } catch (_: InterruptedException) { return -1 }
                        }
                        return -1
                    }
                }
                override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
                override fun waitForExit(timeoutMs: Long): Boolean = true
                override val exitStatus: Int? = null
                override fun close() { closed.set(true) }
            }
            assertFailsPromptlyWithTimeout(timeoutMs = 150) {
                HostConnection.runBounded({ cmdBChannel }, "cmd-b", timeoutMs = 150)
            }
        } finally {
            releaseClose.countDown()
        }
    }

    @Test fun completedWorkerReuseIsNotInterruptedByStaleCommandTimeoutAndCallerIsNotInterrupted() {
        // Use a dedicated 2-thread pool: runnerA holds 1 thread, stdinA + stderrA finish on the 2nd thread,
        // then runnerB is guaranteed to reuse that EXACT completed worker thread!
        val reusePool = Executors.newFixedThreadPool(2) { r -> Thread(r, "reuse-pool").apply { isDaemon = true } }
        toClose += AutoCloseable { reusePool.shutdownNow() }

        val stdinFinished = CountDownLatch(1)
        val stderrFinished = CountDownLatch(1)
        val aStdinThread = AtomicReference<Thread?>(null)
        val bWorkerThread = AtomicReference<Thread?>(null)
        val bStarted = CountDownLatch(1)
        val allowBFinish = CountDownLatch(1)
        val bInterrupted = AtomicBoolean(false)
        val callerInterruptedAfterTimeout = AtomicBoolean(false)

        val channelA = object : HostConnection.RunChannel {
            override fun exec(command: String) {}
            override val stdin: OutputStream = object : OutputStream() {
                override fun write(b: Int) { aStdinThread.set(Thread.currentThread()) }
                override fun write(b: ByteArray, off: Int, len: Int) { aStdinThread.set(Thread.currentThread()) }
                override fun close() { stdinFinished.countDown() }
            }
            override val stdout: InputStream = ByteArrayInputStream("ok".toByteArray())
            override val stderr: InputStream = object : InputStream() {
                override fun read(): Int { stderrFinished.countDown(); return -1 }
                override fun read(b: ByteArray, off: Int, len: Int): Int { stderrFinished.countDown(); return -1 }
            }
            override fun waitForExit(timeoutMs: Long): Boolean {
                try { Thread.sleep(timeoutMs) } catch (_: InterruptedException) {}
                return true
            }
            override val exitStatus: Int? = null
            override fun close() {}
        }

        val channelB = object : HostConnection.RunChannel {
            override fun exec(command: String) {
                bWorkerThread.set(Thread.currentThread())
                bStarted.countDown()
                try {
                    allowBFinish.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    bInterrupted.set(true)
                }
            }
            override val stdin: OutputStream = OutputStream.nullOutputStream()
            override val stdout: InputStream = ByteArrayInputStream("from-b".toByteArray())
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitForExit(timeoutMs: Long): Boolean = false
            override val exitStatus: Int = 0
            override fun close() {}
        }

        try {
            // Invoke runBounded DIRECTLY on futureA's thread (no wrapper resubmit) so we check the actual caller thread!
            val futureA = outerPool.submit {
                try {
                    HostConnection.runBounded({ channelA }, "cmd-a", stdin = "payload", timeoutMs = 250, executor = reusePool)
                    fail("expected CommandTimeoutException")
                } catch (_: CommandTimeoutException) {
                    callerInterruptedAfterTimeout.set(Thread.currentThread().isInterrupted)
                }
            }
            assertTrue("A's stdin task completed", stdinFinished.await(2, TimeUnit.SECONDS))
            assertTrue("A's stderr task completed", stderrFinished.await(2, TimeUnit.SECONDS))

            // Start B on the SAME 2-thread pool while A's runner still holds the other thread -> B MUST reuse aStdinThread!
            val futureB = outerPool.submit<HostConnection.Result> {
                HostConnection.runBounded({ channelB }, "cmd-b", timeoutMs = 3_000, executor = reusePool)
            }
            assertTrue("B started on reused worker", bStarted.await(2, TimeUnit.SECONDS))
            assertSame("B must actually reuse A's completed worker thread", aStdinThread.get(), bWorkerThread.get())

            // Wait for A to time out while B is actively running on A's former stdin worker thread.
            futureA.get(3, TimeUnit.SECONDS)
            assertFalse("actual thread invoking runBounded must not be left interrupted", callerInterruptedAfterTimeout.get())

            allowBFinish.countDown()
            val resB = futureB.get(3, TimeUnit.SECONDS)
            assertFalse("B on reused worker must not be interrupted by A's timeout", bInterrupted.get())
            assertEquals("from-b", resB.stdout)
            assertEquals(0, resB.status)
        } finally {
            allowBFinish.countDown()
        }
    }

    @Test fun failedStdinWriteIsNotTreatedAsSuccess() {
        val brokenStdinChannel = object : HostConnection.RunChannel {
            override fun exec(command: String) {}
            override val stdin: OutputStream = object : OutputStream() {
                override fun write(b: Int) = throw IOException("broken pipe")
                override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("broken pipe")
            }
            override val stdout: InputStream = ByteArrayInputStream("""{"ok":true}""".toByteArray())
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitForExit(timeoutMs: Long): Boolean = false
            override val exitStatus: Int = 0
            override fun close() {}
        }
        try {
            HostConnection.runBounded({ brokenStdinChannel }, "question answer", stdin = "answer\n", timeoutMs = 2_000)
            fail("expected failed stdin write to throw ConnectionFailedException")
        } catch (e: ConnectionFailedException) {
            assertEquals(R.string.link_dropped, e.text.id)
        }
    }

    @Test fun stderrSaturationAlongsideStdoutDoesNotDeadlockAndStaysBounded() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        val r = withOuterBound(8_000, "stderr saturation") { conn.run("stderr-saturation", timeoutMs = 5_000) }
        assertEquals(0, r.status)
        assertEquals(64 * 1024, r.stdout.length)
        assertTrue(r.stdout.all { it == 'O' })
        assertEquals(HostConnection.MAX_STDERR_BYTES, r.stderr.toByteArray(Charsets.UTF_8).size)
    }

    @Test fun exactStdoutBoundaryAccepts1MiBRejectsNextByteAndKeepsSiblingIntact() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        val (sibling, echo) = openSibling(conn)
        toClose += AutoCloseable { runCatching { sibling.close() } }

        val exact = withOuterBound(12_000, "1 MiB stdout") { conn.run("bytes:${HostConnection.MAX_STDOUT_BYTES}", timeoutMs = 10_000) }
        assertEquals(0, exact.status)
        assertEquals(HostConnection.MAX_STDOUT_BYTES, exact.stdout.toByteArray(Charsets.UTF_8).size)

        val closedBefore = sshd.channelsClosed.get()
        withOuterBound(12_000, "1 MiB + 1 byte overflow") {
            try {
                conn.run("bytes:${HostConnection.MAX_STDOUT_BYTES + 1}", timeoutMs = 10_000)
                fail("expected CommandOverflowException on 1,048,577th byte")
            } catch (e: CommandOverflowException) {
                assertEquals(R.string.command_output_too_long, e.text.id)
            }
        }
        val deadline = System.currentTimeMillis() + 3000
        while (sshd.channelsClosed.get() <= closedBefore && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("overflowed channel must close", sshd.channelsClosed.get() > closedBefore)
        assertEquals("echo:after-overflow", echo("after-overflow"))
        assertEquals("ok\n", withOuterBound(3_000) { conn.run("ok", timeoutMs = 3000).stdout })
    }

    @Test fun happyEyeballsDualStackStaggersAndConnectsInBothFamilyOrders() {
        val v6First = listOf(InetAddress.getByName("2001:db8::1"), InetAddress.getByName("198.51.100.1"))
        val v4First = listOf(InetAddress.getByName("198.51.100.1"), InetAddress.getByName("2001:db8::1"))

        for (addrs in listOf(v6First, v4First)) {
            val sshd = FaultySshd().also { toClose += it }
            val firstFamily = addrs[0]
            val secondFamily = addrs[1]
            val firstStarted = CountDownLatch(1)
            val releaseFirst = CountDownLatch(1)
            val losingSocket = AtomicReference<Socket?>(null)
            val firstUnwound = CountDownLatch(1)

            try {
                val conn = withOuterBound(4_000, "Happy Eyeballs connect (${firstFamily.hostAddress} first)") {
                    HostConnection.openWithDialer(
                        host = "dualstack.example.test",
                        port = sshd.server.port,
                        user = "me",
                        check = HostCheck.Pinned(sshd.hostKeyLine),
                        auth = HostConnection.Auth.Key(sshd.phoneKey),
                        connectTimeoutMs = 5_000,
                        staggerMs = 100,
                        resolve = { addrs },
                        dialAddress = { socket, addr, port, timeout ->
                            if (addr == firstFamily) {
                                losingSocket.set(socket)
                                firstStarted.countDown()
                                try {
                                    // Simulate blackholed first family until either socket is closed or gate releases.
                                    releaseFirst.await(10, TimeUnit.SECONDS)
                                    if (socket.isClosed) throw IOException("socket closed")
                                    socket.connect(InetSocketAddress("127.0.0.1", port), timeout)
                                } finally {
                                    firstUnwound.countDown()
                                }
                            } else {
                                assertEquals(secondFamily, addr)
                                socket.connect(InetSocketAddress("127.0.0.1", port), timeout)
                            }
                        },
                    )
                }
                toClose += conn

                // Winning second family completed real SSH pinned handshake + auth BEFORE releasing first family!
                assertTrue("first family attempt started", firstStarted.await(2, TimeUnit.SECONDS))
                assertEquals("ok\n", withOuterBound(3_000) { conn.run("ok", timeoutMs = 3_000).stdout })
                assertEquals("only the winning socket performs SSH handshake", 1, sshd.liveSshSessions.get())
                assertTrue("losing socket was closed immediately on win", losingSocket.get()!!.isClosed)

                // Release the held first family late: must unwind cleanly and stay closed without creating a 2nd session.
                releaseFirst.countDown()
                assertTrue("first family worker unwound cleanly", firstUnwound.await(2, TimeUnit.SECONDS))
                assertTrue("late losing socket remains closed", losingSocket.get()!!.isClosed)
                assertEquals("still only 1 SSH session", 1, sshd.liveSshSessions.get())
                conn.close()
            } finally {
                releaseFirst.countDown()
            }
        }
    }

    @Test fun happyEyeballsInterruptedCallerExitsPromptlyWithInterruptPreservedAndZeroFallbackDials() {
        val v6 = InetAddress.getByName("2001:db8::1")
        val v4 = InetAddress.getByName("198.51.100.1")
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val fallbackDials = AtomicInteger()
        val firstSocket = AtomicReference<Socket?>(null)
        val callerInterruptedFlag = AtomicBoolean(false)
        val caught = AtomicReference<Throwable?>(null)
        val callerThreadRef = AtomicReference<Thread?>(null)
        val callerDone = CountDownLatch(1)

        try {
            val worker = thread(name = "he-interrupt-caller", isDaemon = true) {
                callerThreadRef.set(Thread.currentThread())
                try {
                    HostConnection.connectHappyEyeballs(
                        addresses = listOf(v6, v4),
                        port = 22,
                        connectTimeoutMs = 10_000,
                        staggerMs = 2_000,
                        dialAddress = { s, addr, _, _ ->
                            if (addr == v6) {
                                firstSocket.set(s)
                                firstStarted.countDown()
                                releaseFirst.await(10, TimeUnit.SECONDS)
                                throw IOException("aborted")
                            } else {
                                fallbackDials.incrementAndGet()
                            }
                        },
                    )
                } catch (t: Throwable) {
                    caught.set(t)
                    callerInterruptedFlag.set(Thread.currentThread().isInterrupted)
                } finally {
                    callerDone.countDown()
                }
            }
            assertTrue("first dial started", firstStarted.await(2, TimeUnit.SECONDS))
            val startNanos = System.nanoTime()
            worker.interrupt()
            assertTrue("interrupted caller exited promptly", callerDone.await(2, TimeUnit.SECONDS))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("exit took ${elapsedMs}ms", elapsedMs < 1_000)
            assertTrue("expected InterruptedIOException, got ${caught.get()}", caught.get() is InterruptedIOException)
            assertTrue("caller interrupt flag must be preserved", callerInterruptedFlag.get())
            assertTrue("first in-flight socket must be closed", firstSocket.get()!!.isClosed)
            assertEquals("zero fallback dials may launch after interrupt", 0, fallbackDials.get())
        } finally {
            releaseFirst.countDown()
        }
    }

    @Test fun happyEyeballsInterruptAfterElectionBeforeHandoffClosesWinnerAndAdoptsNothing() {
        val sshd = FaultySshd().also { toClose += it }
        val v6 = InetAddress.getByName("2001:db8::1")
        val v4 = InetAddress.getByName("127.0.0.1")
        val releaseFirst = CountDownLatch(1)
        val createdSockets = CopyOnWriteArrayList<Socket>()
        val callerInterrupted = AtomicBoolean(false)
        val caught = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        val attemptsDone = CountDownLatch(2)

        try {
            thread(name = "he-post-election-interrupt", isDaemon = true) {
                try {
                    HostConnection.openWithDialer(
                        host = "mac.example.ts.net",
                        port = sshd.server.port,
                        user = "me",
                        check = HostCheck.Pinned(sshd.hostKeyLine),
                        auth = HostConnection.Auth.Key(sshd.phoneKey),
                        connectTimeoutMs = 5_000,
                        staggerMs = 40,
                        resolve = { listOf(v6, v4) },
                        socketFactory = { Socket().also { createdSockets += it } },
                        dialAddress = { s, addr, p, timeout ->
                            if (addr == v6) {
                                releaseFirst.await(5, TimeUnit.SECONDS)
                                throw IOException("held v6")
                            } else {
                                // v4 wins election immediately against real sshd socket.
                                s.connect(InetSocketAddress(addr, p), timeout)
                            }
                        },
                        beforeHandoff = {
                            // Interrupt caller AFTER worker elected v4 winner and BEFORE committed handoff!
                            Thread.currentThread().interrupt()
                        },
                        onAttemptFinished = { attemptsDone.countDown() },
                    )
                    fail("expected openWithDialer to fail when interrupted before handoff")
                } catch (t: Throwable) {
                    caught.set(t)
                    callerInterrupted.set(Thread.currentThread().isInterrupted)
                } finally {
                    done.countDown()
                }
            }

            assertTrue("caller finished promptly", done.await(3, TimeUnit.SECONDS))
            releaseFirst.countDown()
            assertTrue("both dial workers finished", attemptsDone.await(3, TimeUnit.SECONDS))
            assertTrue("expected IOException/InterruptedIOException, got ${caught.get()}", caught.get() is IOException)
            assertTrue("caller interrupt flag must be preserved", callerInterrupted.get())
            assertTrue("at least 2 sockets were created", createdSockets.size >= 2)
            assertTrue("ALL sockets (including elected winner) must be closed: $createdSockets", createdSockets.all { it.isClosed })
            assertEquals("zero SSH auth attempts when handoff is aborted", 0, sshd.authAttempts.get())
            val closedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (sshd.liveSshSessions.get() != 0 && System.nanoTime() < closedDeadline) {
                Thread.yield()
            }
            assertEquals("zero SSH sessions may remain when handoff is aborted", 0, sshd.liveSshSessions.get())
        } finally {
            releaseFirst.countDown()
        }
    }

    @Test fun happyEyeballsSingleAddressInterruptAfterConnectClosesSocket() {
        val addr = InetAddress.getByName("127.0.0.1")
        val created = AtomicReference<Socket?>(null)
        val caught = AtomicReference<Throwable?>(null)
        val interruptedAfter = AtomicBoolean(false)
        val done = CountDownLatch(1)

        thread(name = "he-single-interrupt", isDaemon = true) {
            try {
                HostConnection.connectHappyEyeballs(
                    addresses = listOf(addr),
                    port = 22,
                    connectTimeoutMs = 3_000,
                    socketFactory = {
                        object : Socket() {
                            private val closed = AtomicBoolean(false)
                            override fun close() { closed.set(true) }
                            override fun isClosed(): Boolean = closed.get()
                        }.also { created.set(it) }
                    },
                    dialAddress = { _, _, _, _ ->
                        // Interrupt arrives while single-address connect completes.
                        Thread.currentThread().interrupt()
                    },
                )
            } catch (t: Throwable) {
                caught.set(t)
                interruptedAfter.set(Thread.currentThread().isInterrupted)
            } finally {
                done.countDown()
            }
        }

        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertTrue("expected InterruptedIOException, got ${caught.get()}", caught.get() is InterruptedIOException)
        assertTrue("interrupt flag preserved", interruptedAfter.get())
        assertTrue("single-address socket must be closed on post-connect interrupt", created.get()!!.isClosed)
    }

    @Test fun happyEyeballsLateSuccessAfterDeadlineIsDiscardedAndClosed() {
        val v6 = InetAddress.getByName("2001:db8::1")
        val v4 = InetAddress.getByName("198.51.100.1")
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val lateWorkerFinished = CountDownLatch(1)
        val lateCloseCount = AtomicInteger()
        val lateSocket = AtomicReference<Socket?>(null)

        try {
            try {
                HostConnection.connectHappyEyeballs(
                    addresses = listOf(v6, v4),
                    port = 22,
                    connectTimeoutMs = 120,
                    staggerMs = 500,
                    dialAddress = { s, addr, _, _ ->
                        if (addr == v6) {
                            lateSocket.set(s)
                            firstStarted.countDown()
                            releaseFirst.await(10, TimeUnit.SECONDS)
                            // Return normally AFTER deadline expired (simulating late TCP connect success).
                        } else {
                            throw ConnectException("refused")
                        }
                    },
                    socketFactory = {
                        object : Socket() {
                            private val closedFlag = AtomicBoolean(false)
                            override fun close() { closedFlag.set(true); lateCloseCount.incrementAndGet() }
                            override fun isClosed(): Boolean = closedFlag.get()
                        }
                    },
                    onAttemptFinished = { idx -> if (idx == 0) lateWorkerFinished.countDown() },
                )
                fail("expected timeout")
            } catch (_: SocketTimeoutException) {
            }
            assertTrue("first dial started", firstStarted.await(2, TimeUnit.SECONDS))
            val closesBeforeRelease = lateCloseCount.get()
            assertEquals("late worker must still be blocked before release", 1L, lateWorkerFinished.count)
            releaseFirst.countDown()
            assertTrue("late worker finished discard path", lateWorkerFinished.await(2, TimeUnit.SECONDS))
            assertTrue("late worker discard closed socket itself", lateCloseCount.get() > closesBeforeRelease)
            assertTrue("late socket must be closed", lateSocket.get()!!.isClosed)
        } finally {
            releaseFirst.countDown()
        }
    }

    @Test fun happyEyeballsRespectsConfiguredStaggerAndFastFailsImmediately() {
        val v6 = InetAddress.getByName("2001:db8::1")
        val v4 = InetAddress.getByName("198.51.100.1")

        // 1) Configured stagger: 2nd attempt must NOT launch before staggerMs (~180ms) while 1st is pending.
        val firstAt = AtomicReference<Long>(0L)
        val secondAt = AtomicReference<Long>(0L)
        val releaseSlow = CountDownLatch(1)
        try {
            val winner = HostConnection.connectHappyEyeballs(
                addresses = listOf(v6, v4),
                port = 22,
                connectTimeoutMs = 3_000,
                staggerMs = 180,
                dialAddress = { _, addr, _, _ ->
                    if (addr == v6) {
                        firstAt.set(System.nanoTime())
                        releaseSlow.await(5, TimeUnit.SECONDS)
                        throw IOException("held")
                    } else {
                        secondAt.set(System.nanoTime())
                    }
                },
            )
            winner.close()
            val gapMs = TimeUnit.NANOSECONDS.toMillis(secondAt.get() - firstAt.get())
            assertTrue("expected stagger >= 140ms, got ${gapMs}ms", gapMs >= 140L)
        } finally {
            releaseSlow.countDown()
        }

        // 2) Fast-fail advance: when 1st fails immediately, 2nd launches immediately without waiting 2000ms stagger.
        val startNanos = System.nanoTime()
        val fastWinner = HostConnection.connectHappyEyeballs(
            addresses = listOf(v6, v4),
            port = 22,
            connectTimeoutMs = 3_000,
            staggerMs = 2_000,
            dialAddress = { _, addr, _, _ ->
                if (addr == v6) throw ConnectException("immediate refusal")
            },
        )
        val fastElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        fastWinner.close()
        assertTrue("fast-fail should advance well before 2000ms stagger, took ${fastElapsedMs}ms", fastElapsedMs < 800L)
    }

    @Test fun liveLeaderEofWithHeldExitImmediatelyLeavesLiveAndBlocksInputAndDrafts() {
        val sshd = FaultySshd().also { toClose += it }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val allowEof = CountDownLatch(1)
        val eofSent = CountDownLatch(1)
        val releaseExit = CountDownLatch(1)
        val receivedBytes = CopyOnWriteArrayList<Byte>()

        sshd.attachBehavior = { attempt, nonce, output, _, exit, channel, alive ->
            output.write("ready\u001b]2;zmx-role;$nonce:leader:$attempt\u001b\\".toByteArray())
            output.flush()
            val inp = sshd.lastAttachInput.get()!!
            val reader = thread(name = "eof-test-stdin-reader", isDaemon = true) {
                runCatching {
                    while (alive.get()) {
                        val b = inp.read()
                        if (b < 0) break
                        receivedBytes += b.toByte()
                    }
                }
            }
            allowEof.await(5, TimeUnit.SECONDS)
            (channel as FaultySshd.FaultyChannel).emitEof()
            eofSent.countDown()
            releaseExit.await(5, TimeUnit.SECONDS)
            if (alive.get()) exit.onExit(0)
            reader.join(500)
        }

        val typedCalls = AtomicInteger()
        val controllerRef = AtomicReference<PaneController?>()
        try {
            val controller = PaneController(
                connect = { sshd.connect() },
                pane = pane,
                agent = false,
                redrawDelayMs = 50,
                presenceEveryMs = 60_000,
                backoffMs = { 50 },
            )
            controller.onTyped = { typedCalls.incrementAndGet() }
            controllerRef.set(controller)
            toClose += AutoCloseable { controller.close() }

            val liveLatch = CountDownLatch(1)
            val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
            controller.start(80, 24, object : RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach {
                        controllerRef.get()?.onRoleReport(it.groupValues[1])
                        if (controllerRef.get()?.state?.value == PaneController.Phase.Live) liveLatch.countDown()
                    }
                }
                override fun onExit(code: Int) {}
            })

            assertTrue("reached Live", liveLatch.await(5, TimeUnit.SECONDS))
            assertTrue(controller.presenceOk)

            // Trigger EOF while holding EXIT_STATUS on server.
            allowEof.countDown()
            assertTrue("EOF sent on wire", eofSent.await(3, TimeUnit.SECONDS))

            // BEFORE releasing exit: PaneController must ALREADY have left Phase.Live & cleared presenceOk!
            val waitNotLive = System.currentTimeMillis() + 3000
            while (controller.state.value == PaneController.Phase.Live && System.currentTimeMillis() < waitNotLive) Thread.sleep(10)
            assertFalse("pane must leave Phase.Live immediately on EOF before EXIT_STATUS arrives", controller.state.value == PaneController.Phase.Live)
            assertFalse("presenceOk must clear immediately on EOF", controller.presenceOk)

            // Both direct Insert and Send in a stale frame (after EOF) must be rejected, keep draft, arm 0 Return, and send 0 wire bytes/status.clear!
            val insertResult = AtomicReference<PaneController.WriteOutcome?>(null)
            val insertDone = CountDownLatch(1)
            assertFalse(controller.pasteTracked("stale-insert", bracketedPaste = false) { a -> insertResult.set(a); insertDone.countDown() })
            assertTrue(insertDone.await(2, TimeUnit.SECONDS))
            assertEquals(PaneController.WriteOutcome.Discarded, insertResult.get())

            var enterArmed = false
            val sendDeliveredResult = AtomicBoolean(true)
            val sendDone = CountDownLatch(1)
            val composeSend = ComposeSend(
                paste = {},
                enter = { enterArmed = true },
                later = { _, action -> enterArmed = true; { enterArmed = false } },
            )
            composeSend.sendDelivered(
                pasteAsync = { settled -> controller.pasteTracked("stale-send", bracketedPaste = true) { settled(it is PaneController.WriteOutcome.Delivered) } },
                done = { ok -> sendDeliveredResult.set(ok); sendDone.countDown() },
            )
            assertTrue(sendDone.await(2, TimeUnit.SECONDS))
            assertFalse("stale Send must report not delivered so draft is kept", sendDeliveredResult.get())
            assertFalse("stale Send must never arm delayed Return", enterArmed)
            assertEquals("onTyped must not fire when session is retired", 0, typedCalls.get())
            assertTrue("zero bytes received on wire: $receivedBytes", receivedBytes.isEmpty())

            // Releasing exit status 0 still classifies cleanly as Phase.Gone!
            releaseExit.countDown()
            val waitGone = System.currentTimeMillis() + 3000
            while (controller.state.value !is PaneController.Phase.Gone && System.currentTimeMillis() < waitGone) Thread.sleep(20)
            assertTrue("final Gone classification preserved: ${controller.state.value}", controller.state.value is PaneController.Phase.Gone)
            assertTrue("still zero bytes on wire", receivedBytes.isEmpty())
        } finally {
            allowEof.countDown()
            releaseExit.countDown()
        }
    }

    @Test fun queuedComposeWriteDiscardedAtWriterDequeueAfterEofKeepsDraftAndSendsZeroWireBytesOrStatusClear() {
        val sshd = FaultySshd().also { toClose += it }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val allowEof = CountDownLatch(1)
        val eofSent = CountDownLatch(1)
        val releaseExit = CountDownLatch(1)
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        val receivedBytes = CopyOnWriteArrayList<Byte>()

        sshd.attachBehavior = { attempt, nonce, output, _, exit, channel, alive ->
            output.write("ready\u001b]2;zmx-role;$nonce:leader:$attempt\u001b\\".toByteArray())
            output.flush()
            val inp = sshd.lastAttachInput.get()!!
            val reader = thread(name = "queued-eof-reader", isDaemon = true) {
                runCatching {
                    while (alive.get()) {
                        val b = inp.read()
                        if (b < 0) break
                        receivedBytes += b.toByte()
                    }
                }
            }
            allowEof.await(5, TimeUnit.SECONDS)
            (channel as FaultySshd.FaultyChannel).emitEof()
            eofSent.countDown()
            releaseExit.await(5, TimeUnit.SECONDS)
            if (alive.get()) exit.onExit(0)
            reader.join(500)
        }

        val typedCalls = AtomicInteger()
        val controllerRef = AtomicReference<PaneController?>()
        try {
            val controller = PaneController(
                connect = { sshd.connect() },
                pane = pane,
                agent = false,
                redrawDelayMs = 50,
                presenceEveryMs = 60_000,
                backoffMs = { 50 },
            )
            controller.onTyped = { typedCalls.incrementAndGet() }
            controller.beforeWriterDequeue = {
                writerEntered.countDown()
                releaseWriter.await(5, TimeUnit.SECONDS)
            }
            controllerRef.set(controller)
            toClose += AutoCloseable { controller.close() }

            val liveLatch = CountDownLatch(1)
            val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
            controller.start(80, 24, object : RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach {
                        controllerRef.get()?.onRoleReport(it.groupValues[1])
                        if (controllerRef.get()?.state?.value == PaneController.Phase.Live) liveLatch.countDown()
                    }
                }
                override fun onExit(code: Int) {}
            })
            assertTrue("reached Live", liveLatch.await(5, TimeUnit.SECONDS))

            // Admit Send while STILL Live, with the writer thread parked before dequeue!
            var enterArmed = false
            val sendDelivered = AtomicBoolean(true)
            val sendSettled = CountDownLatch(1)
            val composeSend = ComposeSend(
                paste = {},
                enter = { enterArmed = true },
                later = { _, _ -> enterArmed = true; { enterArmed = false } },
            )
            composeSend.sendDelivered(
                pasteAsync = { settled -> controller.pasteTracked("queued-draft", bracketedPaste = true) { settled(it is PaneController.WriteOutcome.Delivered) } },
                done = { ok -> sendDelivered.set(ok); sendSettled.countDown() },
            )
            assertTrue("writer dequeued task before EOF", writerEntered.await(3, TimeUnit.SECONDS))

            // Now EOF retires the attempt while the queued paste is still held before I/O!
            allowEof.countDown()
            assertTrue("EOF sent", eofSent.await(3, TimeUnit.SECONDS))
            val waitRetired = System.currentTimeMillis() + 3000
            while (controller.state.value == PaneController.Phase.Live && System.currentTimeMillis() < waitRetired) Thread.sleep(10)

            // Release the held writer: dequeue fence MUST discard the queued write!
            releaseWriter.countDown()
            assertTrue("send settled", sendSettled.await(3, TimeUnit.SECONDS))
            assertFalse("discarded queued paste must report not delivered (keeps draft)", sendDelivered.get())
            assertFalse("discarded queued paste must never arm Return", enterArmed)
            assertEquals("discarded queued paste must not invoke onTyped/status.clear", 0, typedCalls.get())
            assertTrue("zero wire bytes may reach retired channel: $receivedBytes", receivedBytes.isEmpty())
            releaseExit.countDown()
        } finally {
            releaseWriter.countDown()
            allowEof.countDown()
            releaseExit.countDown()
        }
    }

    @Test fun slowRedrawProbeFromEarlierAttemptNeverRedrawsOrSendsCtrlLToReplacement() {
        val sshd = FaultySshd().also { toClose += it }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val probe1Entered = CountDownLatch(1)
        val releaseProbe1 = CountDownLatch(1)
        val redraw1Finished = CountDownLatch(1)
        val probe2Entered = CountDownLatch(1)
        val probeCalls = AtomicInteger()
        val redraws = AtomicInteger()
        val firstAttachInput = CopyOnWriteArrayList<Int>()
        val secondAttachInput = CopyOnWriteArrayList<Int>()
        val sentinelArrived = CountDownLatch(1)

        sshd.attachBehavior = { attempt, nonce, output, _, _, _, alive ->
            output.write("a$attempt\u001b]2;zmx-role;$nonce:leader:$attempt\u001b\\".toByteArray())
            output.flush()
            val inp = sshd.lastAttachInput.get()!!
            while (alive.get()) {
                val b = inp.read()
                if (b < 0) break
                if (attempt == 1) firstAttachInput += b
                else {
                    secondAttachInput += b
                    if (b == 'Q'.code) sentinelArrived.countDown()
                }
            }
        }

        val controllerRef = AtomicReference<PaneController?>()
        try {
            val controller = PaneController(
                connect = { sshd.connect() },
                pane = pane,
                agent = false,
                redrawDelayMs = 20,
                presenceEveryMs = 60_000,
                backoffMs = { 50 },
            )
            controller.onRedraw = { eligible -> if (eligible()) redraws.incrementAndGet() }
            controller.onRedrawTaskDone = { attempt, _ -> if (attempt == 1L) redraw1Finished.countDown() }
            controller.agentProbe = {
                val n = probeCalls.incrementAndGet()
                if (n == 1) {
                    probe1Entered.countDown()
                    releaseProbe1.await(5, TimeUnit.SECONDS)
                    true // attempt 1's slow probe returns true AFTER takeBack replaced the PTY!
                } else {
                    probe2Entered.countDown()
                    false
                }
            }
            controllerRef.set(controller)
            toClose += AutoCloseable { controller.close() }

            val secondLive = CountDownLatch(1)
            val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
            controller.start(80, 24, object : RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach {
                        val rep = it.groupValues[1]
                        controllerRef.get()?.onRoleReport(rep)
                        if (rep.endsWith(":2")) secondLive.countDown()
                    }
                }
                override fun onExit(code: Int) {}
            })

            assertTrue("attempt 1 probe entered", probe1Entered.await(5, TimeUnit.SECONDS))

            // Take Back on the same connection while attempt 1's probe is still held -> attempt 2 reaches Live.
            controller.takeBack()
            assertTrue("attempt 2 reached Live", secondLive.await(5, TimeUnit.SECONDS))
            assertTrue("attempt 2 probe ran", probe2Entered.await(5, TimeUnit.SECONDS))

            // Release attempt 1's slow probe and await ACTUAL completion of attempt 1's redraw task!
            releaseProbe1.countDown()
            assertTrue("attempt 1 redraw task completed", redraw1Finished.await(3, TimeUnit.SECONDS))

            // Send sentinel byte on attempt 2 through the single-threaded writer queue and assert arrival!
            assertTrue(controller.writeTracked("Q".toByteArray()))
            assertTrue("sentinel byte Q arrived on attempt 2", sentinelArrived.await(3, TimeUnit.SECONDS))
            assertEquals("slow old probe must never invoke onRedraw on replacement", 0, redraws.get())
            assertFalse("slow old probe must never send Ctrl+L to attempt 1: $firstAttachInput", 0x0c in firstAttachInput)
            assertFalse("slow old probe must never send Ctrl+L to attempt 2: $secondAttachInput", 0x0c in secondAttachInput)
        } finally {
            releaseProbe1.countDown()
        }
    }

    @Test fun paneControllerQueuedReturnInvalidatedByPresenceLossAndHigherGenLeaderRegain() {
        val sshd = FaultySshd().also { toClose += it }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val received = CopyOnWriteArrayList<Int>()
        val attachOutRef = AtomicReference<OutputStream?>(null)
        val attachNonceRef = AtomicReference<String?>(null)
        val sentinelArrived = CountDownLatch(1)
        val presenceAllow = AtomicBoolean(true)
        sshd.presenceBehavior = { presenceAllow.get() }
        sshd.attachBehavior = { attempt, nonce, output, _, _, _, alive ->
            attachOutRef.set(output)
            attachNonceRef.set(nonce)
            output.write("ready\u001b]2;zmx-role;$nonce:leader:$attempt\u001b\\".toByteArray())
            output.flush()
            val inp = sshd.lastAttachInput.get()!!
            while (alive.get()) {
                val b = inp.read()
                if (b < 0) break
                received += b
                if (b == 'Z'.code) sentinelArrived.countDown()
            }
        }

        val holdWriter = AtomicReference<CountDownLatch?>(null)
        val writerHeld = AtomicReference<CountDownLatch?>(null)
        val redraw1ProbeEntered = CountDownLatch(1)
        val releaseRedraw1Probe = CountDownLatch(1)
        val redraw1Done = CountDownLatch(1)
        val redraw2Done = CountDownLatch(1)
        val probeCalls = AtomicInteger()
        val redraws = AtomicInteger()
        val controllerRef = AtomicReference<PaneController?>()

        try {
            val controller = PaneController(
                connect = { sshd.connect() },
                pane = pane,
                agent = false,
                redrawDelayMs = 15,
                presenceEveryMs = 30,
                backoffMs = { 50 },
            )
            controller.onRedraw = { eligible -> if (eligible()) redraws.incrementAndGet() }
            controller.onRedrawTaskDone = { _, lg ->
                if (lg == 2L) redraw1Done.countDown()
                else if (lg > 2L) redraw2Done.countDown()
            }
            controller.agentProbe = {
                val n = probeCalls.incrementAndGet()
                if (n == 1) {
                    redraw1ProbeEntered.countDown()
                    releaseRedraw1Probe.await(5, TimeUnit.SECONDS)
                    true
                } else {
                    false
                }
            }
            controller.beforeWriterDequeue = {
                val gate = holdWriter.get()
                if (gate != null) {
                    writerHeld.get()?.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                }
            }
            controllerRef.set(controller)
            toClose += AutoCloseable { controller.close() }

            val liveLatch = CountDownLatch(1)
            val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
            controller.start(80, 24, object : RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach {
                        controllerRef.get()?.onRoleReport(it.groupValues[1])
                        if (controllerRef.get()?.state?.value == PaneController.Phase.Live) liveLatch.countDown()
                    }
                }
                override fun onExit(code: Int) {}
            })
            assertTrue("reached Live", liveLatch.await(5, TimeUnit.SECONDS))
            assertTrue("redraw 1 probe entered", redraw1ProbeEntered.await(5, TimeUnit.SECONDS))

            // Part A: Presence loss -> recovery on the SAME attach must invalidate a queued Return!
            val gen1Ref = AtomicReference<Long?>(null)
            val paste1Done = CountDownLatch(1)
            assertTrue(controller.pasteTracked("A", bracketedPaste = false) { o -> gen1Ref.set((o as? PaneController.WriteOutcome.Delivered)?.inputGen); paste1Done.countDown() })
            assertTrue(paste1Done.await(3, TimeUnit.SECONDS))
            val gen1 = gen1Ref.get()!!

            val gate1 = CountDownLatch(1)
            val held1 = CountDownLatch(1)
            holdWriter.set(gate1)
            writerHeld.set(held1)
            val ret1Settled = AtomicReference<PaneController.WriteOutcome?>(null)
            val ret1Done = CountDownLatch(1)
            assertTrue(controller.writeTracked("\r".toByteArray(), expectedInputGen = gen1) { o -> ret1Settled.set(o); ret1Done.countDown() })
            assertTrue("writer parked before Return 1", held1.await(3, TimeUnit.SECONDS))

            // Lose presence, then recover presence on the SAME attach (same Session!).
            presenceAllow.set(false)
            val waitLoss = System.currentTimeMillis() + 3000
            while (controller.presenceOk && System.currentTimeMillis() < waitLoss) Thread.sleep(10)
            assertFalse("presence lost", controller.presenceOk)
            presenceAllow.set(true)
            val waitGain = System.currentTimeMillis() + 3000
            while (!controller.presenceOk && System.currentTimeMillis() < waitGain) Thread.sleep(10)
            assertTrue("presence recovered on same attach", controller.presenceOk)
            assertEquals("still single attach", 1, sshd.attaches.size)

            holdWriter.set(null)
            gate1.countDown()
            assertTrue("Return 1 settled", ret1Done.await(3, TimeUnit.SECONDS))
            assertEquals("Return 1 must be discarded after presence loss->recovery", PaneController.WriteOutcome.Discarded, ret1Settled.get())

            // Part B: Higher-generation LEADER -> LEADER regain on the SAME attach invalidates queued Return AND old redraw!
            val gen2Ref = AtomicReference<Long?>(null)
            val paste2Done = CountDownLatch(1)
            assertTrue(controller.pasteTracked("B", bracketedPaste = false) { o -> gen2Ref.set((o as? PaneController.WriteOutcome.Delivered)?.inputGen); paste2Done.countDown() })
            assertTrue(paste2Done.await(3, TimeUnit.SECONDS))
            val gen2 = gen2Ref.get()!!

            val gate2 = CountDownLatch(1)
            val held2 = CountDownLatch(1)
            holdWriter.set(gate2)
            writerHeld.set(held2)
            val ret2Settled = AtomicReference<PaneController.WriteOutcome?>(null)
            val ret2Done = CountDownLatch(1)
            assertTrue(controller.writeTracked("\r".toByteArray(), expectedInputGen = gen2) { o -> ret2Settled.set(o); ret2Done.countDown() })
            assertTrue("writer parked before Return 2", held2.await(3, TimeUnit.SECONDS))

            // Deliver higher-gen LEADER report on the SAME attach (gen 1 -> gen 2).
            val out = attachOutRef.get()!!
            synchronized(out) {
                out.write("\u001b]2;zmx-role;${attachNonceRef.get()}:leader:2\u001b\\".toByteArray())
                out.flush()
            }
            assertTrue("regain redraw 2 completed", redraw2Done.await(3, TimeUnit.SECONDS))

            // Release queued Return 2 AND old redraw 1 probe -> BOTH must be rejected!
            holdWriter.set(null)
            gate2.countDown()
            releaseRedraw1Probe.countDown()
            assertTrue("Return 2 settled", ret2Done.await(3, TimeUnit.SECONDS))
            assertTrue("old redraw 1 completed", redraw1Done.await(3, TimeUnit.SECONDS))
            assertEquals("Return 2 must be discarded after higher-gen LEADER regain", PaneController.WriteOutcome.Discarded, ret2Settled.get())

            // Flush writer queue with sentinel byte Z and assert neither CR nor Ctrl+L ever reached the PTY!
            assertTrue(controller.writeTracked("Z".toByteArray()))
            assertTrue("sentinel Z arrived", sentinelArrived.await(3, TimeUnit.SECONDS))
            assertEquals("old redraw must not run after leadership regain", 0, redraws.get())
            assertFalse("no CR may reach PTY after presence/leader invalidation: $received", '\r'.code in received)
            assertFalse("no Ctrl+L from old leadGen may reach PTY: $received", 0x0c in received)
            assertEquals("still single attach throughout", 1, sshd.attaches.size)
        } finally {
            holdWriter.get()?.countDown()
            releaseRedraw1Probe.countDown()
        }
    }

    @Test fun paneControllerPasteTrackedRejectsEmptyAfterSanitizationInBothModes() {
        val sshd = FaultySshd().also { toClose += it }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val received = CopyOnWriteArrayList<Int>()
        val sentinelArrived = CountDownLatch(1)
        sshd.attachBehavior = { attempt, nonce, output, _, _, _, alive ->
            output.write("ok\u001b]2;zmx-role;$nonce:leader:$attempt\u001b\\".toByteArray())
            output.flush()
            val inp = sshd.lastAttachInput.get()!!
            while (alive.get()) {
                val b = inp.read()
                if (b < 0) break
                received += b
                if (b == '!'.code) sentinelArrived.countDown()
            }
        }

        val typedCalls = AtomicInteger()
        val controllerRef = AtomicReference<PaneController?>()
        val controller = PaneController(
            connect = { sshd.connect() },
            pane = pane,
            agent = false,
            redrawDelayMs = 50,
            presenceEveryMs = 60_000,
        )
        controller.onTyped = { typedCalls.incrementAndGet() }
        controllerRef.set(controller)
        toClose += AutoCloseable { controller.close() }

        val liveLatch = CountDownLatch(1)
        val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
        controller.start(80, 24, object : RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {
                osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach {
                    controllerRef.get()?.onRoleReport(it.groupValues[1])
                    if (controllerRef.get()?.state?.value == PaneController.Phase.Live) liveLatch.countDown()
                }
            }
            override fun onExit(code: Int) {}
        })
        assertTrue("reached Live", liveLatch.await(5, TimeUnit.SECONDS))

        for (bracketed in listOf(false, true)) {
            var enterArmed = false
            val settledVal = AtomicReference<PaneController.WriteOutcome?>(null)
            val send = ComposeSend(
                paste = {},
                enter = { enterArmed = true },
                later = { _, _ -> enterArmed = true; { enterArmed = false } },
            )
            var doneResult: Boolean? = null
            send.sendDelivered(
                pasteAsync = { cb ->
                    assertFalse(
                        "ESC/C1-only text must be rejected (bracketed=$bracketed)",
                        controller.pasteTracked("\u001b\u0080\u0085\u009f", bracketedPaste = bracketed) { o ->
                            settledVal.set(o)
                            cb(o is PaneController.WriteOutcome.Delivered)
                        },
                    )
                },
                done = { doneResult = it },
            )
            assertEquals("onSettled must receive Discarded (bracketed=$bracketed)", PaneController.WriteOutcome.Discarded, settledVal.get())
            assertEquals("sendDelivered must report false (bracketed=$bracketed)", false, doneResult)
            assertFalse("must never arm Return for empty-after-sanitization (bracketed=$bracketed)", enterArmed)
        }

        assertEquals("zero onTyped/status.clear before sentinel", 0, typedCalls.get())
        assertTrue(controller.writeTracked("!".toByteArray()))
        assertTrue("sentinel arrived", sentinelArrived.await(3, TimeUnit.SECONDS))
        assertEquals("only the sentinel byte may appear on wire", listOf('!'.code), received.toList())
    }

    @Test fun hostWatchDoesNotReuseOldAwayResultInNewCatalogSession() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val alerts = java.util.concurrent.LinkedBlockingQueue<dev.agdroid.core.AlertRules.Alert>()
        val tickGate = AtomicReference<CountDownLatch?>(null)
        val tickHeld = CountDownLatch(1)
        val probeCompletedInB = CountDownLatch(1)
        val awaitingBProbe = AtomicBoolean(false)

        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 30 },
        )
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = { alerts += it },
            awayEveryMs = 40,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        watch.onAwayTick = {
            val gate = tickGate.get()
            if (gate != null) {
                tickHeld.countDown()
                gate.await(5, TimeUnit.SECONDS)
            }
        }
        watch.onProbeFinished = { epoch ->
            if (awaitingBProbe.get() && epoch > 0L) probeCompletedInB.countDown()
        }
        toClose += AutoCloseable {
            tickGate.get()?.countDown()
            watch.stop()
        }
        watch.start()

        val waitA = System.currentTimeMillis() + 5000
        while ((stream.state.value.status != CatalogStream.Status.Live || stream.state.value.rows.isEmpty()) && System.currentTimeMillis() < waitA) Thread.sleep(20)
        val epochA = stream.state.value.liveEpoch
        val items = stream.state.value.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>()
        val s1 = items[0].session
        val s2 = items[1].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) In catalog A: Mac is away -> blocked S1 triggers an alert (confirming awayEpoch == epochA).
        mac.awayReply = "agdroid-away 1 0 none"
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        val alertA = alerts.poll(5, TimeUnit.SECONDS)
        assertEquals("catalog A alert for S1", s1.id, alertA?.sessionId)

        // 2) Hold the ENTIRE away tick BEFORE disconnecting A so no ordinary tick can clear awayEpoch during reconnect!
        val gate = CountDownLatch(1)
        tickGate.set(gate)
        assertTrue("away tick parked before disconnect", tickHeld.await(3, TimeUnit.SECONDS))
        mac.awayReply = "agdroid-away 0 3 none"
        mac.closeCatalog!!()

        // 3) Wait for catalog B (liveEpoch > epochA) and mark S2 blocked while awayEpoch STILL holds epochA!
        val waitB = System.currentTimeMillis() + 5000
        while ((stream.state.value.status != CatalogStream.Status.Live || !stream.state.value.fresh || stream.state.value.liveEpoch == epochA) && System.currentTimeMillis() < waitB) {
            Thread.sleep(20)
        }
        assertTrue("catalog B has a fresh liveEpoch", stream.state.value.liveEpoch > epochA)
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s2.id}","name":"${s2.name}","primary":"${s2.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")

        // Wait until B's collector has evaluated blocked S2 (waiting on awayEpoch != epochB) -> ZERO false alert!
        assertEquals("old catalog A away=true must NOT trigger alert in catalog B while tick is held", null, alerts.poll(200, TimeUnit.MILLISECONDS))

        // 4) Release away tick with Mac busy (away=false) and wait for B's probe to finish -> still ZERO alert.
        awaitingBProbe.set(true)
        tickGate.set(null)
        gate.countDown()
        assertTrue("catalog B away probe finished", probeCompletedInB.await(3, TimeUnit.SECONDS))
        assertEquals("busy Mac in catalog B must not alert", null, alerts.poll(150, TimeUnit.MILLISECONDS))

        // 5) Now Mac genuinely becomes away in catalog B -> valid B alert MUST fire for S2 (episode was NOT consumed)!
        mac.awayReply = "agdroid-away 1 0 none"
        val alertB = alerts.poll(5, TimeUnit.SECONDS)
        assertEquals("valid catalog B away probe must alert S2", s2.id, alertB?.sessionId)
    }

    @Test fun hostWatchHeldCollectorNeverAlertsDepartedCatalogARowInCatalogB() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val alerts = CopyOnWriteArrayList<dev.agdroid.core.AlertRules.Alert>()
        val settled = CopyOnWriteArrayList<Set<String>>()
        val holdCollector = AtomicReference<CountDownLatch?>(null)
        val collectorHeld = CountDownLatch(1)
        val expectedEpochB = java.util.concurrent.atomic.AtomicLong(-1L)
        val probeBEvaluated = CountDownLatch(1)
        val settledBReceived = CountDownLatch(1)
        val awaitingSettledB = AtomicBoolean(false)

        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 30 },
        )
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = { alerts += it },
            awayEveryMs = 35,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
            onSettled = {
                settled += it
                if (awaitingSettledB.get()) settledBReceived.countDown()
            },
        )
        watch.beforeCollect = { st ->
            val gate = holdCollector.get()
            if (gate != null && st.status == CatalogStream.Status.Live && st.fresh) {
                collectorHeld.countDown()
                gate.await(5, TimeUnit.SECONDS)
            }
        }
        // Bound strictly to B's liveEpoch, and fires AFTER finishAwayProbe evaluation and publication!
        watch.onProbeFinished = { epoch ->
            val bEpoch = expectedEpochB.get()
            if (bEpoch > 0L && epoch == bEpoch) probeBEvaluated.countDown()
        }
        toClose += AutoCloseable {
            holdCollector.get()?.countDown()
            watch.stop()
        }
        watch.start()

        val stA = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() }
            }
        }
        val epochA = stA.liveEpoch
        val itemsA = stA.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>()
        val s1 = itemsA[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) In catalog A with Mac busy: mark S1 blocked so AlertRules tracks S1 with needsAwayCheck = true.
        val probeAFinished = CountDownLatch(1)
        val origFinished = watch.onProbeFinished
        watch.onProbeFinished = { epoch ->
            if (epoch == epochA) probeAFinished.countDown()
            origFinished?.invoke(epoch)
        }
        mac.awayReply = "agdroid-away 0 3 none"
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("catalog A probe evaluated", probeAFinished.await(3, TimeUnit.SECONDS))
        assertTrue("no alert while Mac is busy", alerts.isEmpty())

        // 2) Hold the collector on A's next blocked emission BEFORE disconnecting A.
        val gate = CountDownLatch(1)
        holdCollector.set(gate)
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("collector held on catalog A snapshot", collectorHeld.await(3, TimeUnit.SECONDS))

        // 3) Reconnect to catalog B where S1 is NOT blocked (fresh fixture) AND Mac is now away!
        mac.awayReply = "agdroid-away 1 0 none"
        mac.closeCatalog!!()
        val stB = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.liveEpoch > epochA }
            }
        }
        val epochB = stB.liveEpoch
        expectedEpochB.set(epochB)
        assertTrue("catalog B is live with fresh epoch", epochB > epochA)

        // Wait for B's away probe to finish evaluation AND publication for epochB BEFORE releasing the held collector!
        assertTrue("catalog B away probe evaluated for epochB while collector still held", probeBEvaluated.await(3, TimeUnit.SECONDS))
        assertTrue("B away probe must NEVER alert departed catalog A row S1: $alerts", alerts.isEmpty())

        // 4) Release the held collector -> superseded A snapshot must NOT alert or publish stale onSettled(S1)!
        val settledCountBeforeRelease = settled.size
        awaitingSettledB.set(true)
        holdCollector.set(null)
        gate.countDown()
        assertTrue("expected B settlement after collector resumed", settledBReceived.await(3, TimeUnit.SECONDS))
        assertTrue("no alerts after collector resumes: $alerts", alerts.isEmpty())
        val afterRelease = settled.drop(settledCountBeforeRelease)
        assertTrue("held obsolete A snapshot must never publish S1 to onSettled: $afterRelease", afterRelease.all { s1.id !in it })
    }

    @Test fun hostWatchHeldClockAcrossReconnectDoesNotConsumeReplacementNotification() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val alerts = java.util.concurrent.LinkedBlockingQueue<dev.agdroid.core.AlertRules.Alert>()
        val holdClock = AtomicReference<CountDownLatch?>(null)
        val clockEnteredForA = CountDownLatch(1)
        val holdArmed = AtomicBoolean(false)

        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 30 },
        )
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = { alerts += it },
            assumeAway = true,
            awayEveryMs = 60_000,
            clock = {
                if (holdArmed.compareAndSet(true, false)) {
                    clockEnteredForA.countDown()
                    holdClock.get()?.await(5, TimeUnit.SECONDS)
                }
                100_000L
            },
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            holdClock.get()?.countDown()
            watch.stop()
        }
        watch.start()

        val stA = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() }
            }
        }
        val epochA = stA.liveEpoch
        val s1 = stA.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // Hold clock() AFTER A's blocked snapshot passes the initial ownership check.
        val gate = CountDownLatch(1)
        holdClock.set(gate)
        holdArmed.set(true)
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("clock entered for catalog A blocked snapshot", clockEnteredForA.await(3, TimeUnit.SECONDS))

        // While A is parked in clock(), reconnect to catalog B and mark the SAME session S1 blocked!
        mac.closeCatalog!!()
        val stB = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.liveEpoch > epochA }
            }
        }
        assertTrue(stB.liveEpoch > epochA)
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking {
            withTimeout(5_000) {
                stream.state.first { st ->
                    st.liveEpoch == stB.liveEpoch && st.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>().any { it.session.id == s1.id && it.session.needsYou }
                }
            }
        }

        // Release clock() for A -> A must discard WITHOUT consuming S1's episode/cooldown, so B alerts S1 cleanly!
        gate.countDown()
        val alert = alerts.poll(5, TimeUnit.SECONDS)
        assertEquals("catalog B must still receive alert for S1 after A was discarded", s1.id, alert?.sessionId)
    }

    @Test fun hostWatchSameEpochReplacementDuringBatchStopsStaleQuestionAndEmitsFreshQuestion() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val alerts = java.util.concurrent.LinkedBlockingQueue<dev.agdroid.core.AlertRules.Alert>()
        val holdCollector = AtomicReference<CountDownLatch?>(null)
        val collectorHeldOnS1 = CountDownLatch(1)
        val streamRef = AtomicReference<CatalogStream?>(null)
        val s1Ref = AtomicReference<dev.agdroid.core.CatalogSession?>(null)
        val s2Ref = AtomicReference<dev.agdroid.core.CatalogSession?>(null)
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        val replacedInCallback = AtomicBoolean(false)

        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 30 },
        ).also { streamRef.set(it) }

        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = {},
            deliverAlert = { a, gate ->
                val delivered = gate.admit { alerts += a }
                if (delivered) gate.onDelivered()
                // After S1's linearized admission releases stateLock (and before alert 2 of the batch),
                // replace S2's question with q2 on the same epoch!
                if (delivered && a.sessionId == s1Ref.get()?.id && replacedInCallback.compareAndSet(false, true)) {
                    val s2 = s2Ref.get()!!
                    val before = streamRef.get()!!.state.value
                    mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":5,"session":{"id":"${s2.id}","name":"${s2.name}","primary":"${s2.primary}","lifecycle":"live","question":{"pane":"${s2.primary}","ask":{"buttons":[{"id":"yes","label":"Yes"}],"id":"q2","title":"Fresh Q2"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
                    runBlocking {
                        withTimeout(5_000) {
                            streamRef.get()!!.state.first { it !== before }
                        }
                    }
                }
                delivered
            },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        watch.beforeCollect = { st ->
            val gate = holdCollector.get()
            if (gate != null && st.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>().any { it.session.id == s1Ref.get()?.id && it.session.needsYou }) {
                collectorHeldOnS1.countDown()
                gate.await(5, TimeUnit.SECONDS)
            }
        }
        toClose += AutoCloseable {
            holdCollector.get()?.countDown()
            watch.stop()
        }
        watch.start()

        val st0 = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.size >= 2 }
            }
        }
        val items = st0.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>()
        val s1 = items[0].session.also { s1Ref.set(it) }
        val s2 = items[1].session.also { s2Ref.set(it) }

        // Pause collector on rev 3 (S1 blocked), then push rev 4 (S2 has q1) so when released, StateFlow delivers
        // ONE snapshot containing BOTH S1(blocked) and S2(q1)!
        val gate = CountDownLatch(1)
        holdCollector.set(gate)
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("collector held on rev 3", collectorHeldOnS1.await(3, TimeUnit.SECONDS))
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s2.id}","name":"${s2.name}","primary":"${s2.primary}","lifecycle":"live","question":{"pane":"${s2.primary}","ask":{"buttons":[{"id":"yes","label":"Yes"}],"id":"q1","title":"Stale Q1"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking {
            withTimeout(5_000) {
                stream.state.first { st ->
                    st.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>().any { it.session.id == s2.id && it.session.question != null }
                }
            }
        }

        // Release collector: evaluates batch [S1, S2(q1)], callback on S1 replaces snapshot with S2(q2).
        holdCollector.set(null)
        gate.countDown()

        val first = alerts.poll(5, TimeUnit.SECONDS)
        val second = alerts.poll(5, TimeUnit.SECONDS)
        assertEquals(s1.id, first?.sessionId)
        assertEquals(s2.id, second?.sessionId)
        assertEquals("superseded q1 must NOT be emitted; fresh q2 must be emitted", "q2", second?.questionId)
    }

    @Test fun runBoundedRejectsLateSuccessPastDeadlineWhenTimerIsDelayed() {
        val nowNanos = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)
        val delayedTimerFuture = java.util.concurrent.CompletableFuture<Unit>()
        val channelClosed = CountDownLatch(1)
        val ch = object : HostConnection.RunChannel {
            override fun exec(command: String) {}
            override val stdin: OutputStream = ByteArrayOutputStream()
            override val stdout: InputStream = ByteArrayInputStream("late-ok\n".toByteArray())
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override val exitStatus: Int = 0
            override fun waitForExit(timeoutMs: Long): Boolean = false
            override fun close() { channelClosed.countDown() }
        }

        try {
            HostConnection.runBounded(
                openChannel = { ch },
                command = "mutating-cmd",
                timeoutMs = 100L,
                nanoClock = { nowNanos.get() },
                // Timer never fires (simulating delayed timer delivery)
                scheduleDeadline = { _, _ -> delayedTimerFuture },
                // Clock passes deadline right before success commit
                beforeCommitSuccess = { nowNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(150L)) },
            )
            fail("expected CommandTimeoutException for late success past deadline")
        } catch (_: CommandTimeoutException) {
            // Expected: monotonic deadline check at settlement rejects late result atomically.
        }
        assertTrue("channel closed on late timeout", channelClosed.await(2, TimeUnit.SECONDS))
    }

    @Test fun runBoundedCommittedSuccessSurvivesContendingCallerTimeout() {
        val callerThread = Thread.currentThread()
        val callerClockReads = AtomicInteger()
        val workerCommitted = CountDownLatch(1)
        val allowCallerTimeoutCheck = CountDownLatch(1)
        val ch = object : HostConnection.RunChannel {
            override fun exec(command: String) {}
            override val stdin: OutputStream = ByteArrayOutputStream()
            override val stdout: InputStream = ByteArrayInputStream("committed\n".toByteArray())
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override val exitStatus: Int = 0
            override fun waitForExit(timeoutMs: Long): Boolean = false
            override fun close() { workerCommitted.countDown() }
        }

        // Worker commits Success at t+50ms (before 100ms deadline), and then caller's wait check sees expired
        // clock (left <= 0) and directly contends with settleFailure(RUN_TIMED_OUT): committed Result MUST win!
        val result = HostConnection.runBounded(
            openChannel = { ch },
            command = "mutating-cmd",
            timeoutMs = 100L,
            nanoClock = {
                if (Thread.currentThread() === callerThread) {
                    val read = callerClockReads.incrementAndGet()
                    if (read == 1) {
                        1_000_000_000L // deadlineNanos = 1_100_000_000L
                    } else {
                        // Wait until worker has committed Success (ch.close() queued after settleSuccess),
                        // then report clock PAST deadline so caller invokes settleFailure(RUN_TIMED_OUT)!
                        assertTrue("worker committed before caller timeout check", workerCommitted.await(3, TimeUnit.SECONDS))
                        allowCallerTimeoutCheck.countDown()
                        1_200_000_000L
                    }
                } else {
                    1_050_000_000L // worker always sees t+50ms (< deadline)
                }
            },
            scheduleDeadline = { _, _ -> java.util.concurrent.CompletableFuture<Unit>() },
        )
        assertTrue(allowCallerTimeoutCheck.await(2, TimeUnit.SECONDS))
        assertEquals(0, result.status)
        assertEquals("committed\n", result.stdout)
    }

    @Test fun openWithDialerTimesOutHeldResolutionPastDeadlineWithZeroDialAttempts() {
        val sshd = FaultySshd().also { toClose += it }
        val resolveEntered = CountDownLatch(1)
        val releaseResolve = CountDownLatch(1)
        val dialAttempts = AtomicInteger()
        try {
            val startNanos = System.nanoTime()
            try {
                HostConnection.openWithDialer(
                    host = "mac.example.ts.net",
                    port = sshd.server.port,
                    user = "me",
                    check = HostCheck.Pinned(sshd.hostKeyLine),
                    auth = HostConnection.Auth.Key(sshd.phoneKey),
                    connectTimeoutMs = 150,
                    resolve = {
                        resolveEntered.countDown()
                        releaseResolve.await(10, TimeUnit.SECONDS)
                        listOf(InetAddress.getByName("127.0.0.1"))
                    },
                    dialAddress = { _, _, _, _ -> dialAttempts.incrementAndGet() },
                )
                fail("expected connection timeout on held DNS resolution")
            } catch (e: ConnectionFailedException) {
                assertEquals(UiText.of(R.string.conn_timed_out), e.text)
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("resolve entered", resolveEntered.await(1, TimeUnit.SECONDS))
            assertTrue("held DNS must fail promptly near 150ms, took ${elapsedMs}ms", elapsedMs < 1_500L)
            assertEquals("zero TCP dials after resolution timeout", 0, dialAttempts.get())
        } finally {
            releaseResolve.countDown()
        }
    }

    @Test fun openWithDialerRejectsExpiredHandoffInSingleAndMultiAddressPathsAndClosesSocket() {
        val sshd = FaultySshd().also { toClose += it }
        val singleAddrs = listOf(InetAddress.getByName("127.0.0.1"))
        val multiAddrs = listOf(InetAddress.getByName("2001:db8::1"), InetAddress.getByName("127.0.0.1"))

        for (addrs in listOf(singleAddrs, multiAddrs)) {
            val extraOffsetNanos = java.util.concurrent.atomic.AtomicLong(0L)
            val createdSockets = CopyOnWriteArrayList<Socket>()
            val releaseV6 = CountDownLatch(1)
            try {
                try {
                    HostConnection.openWithDialer(
                        host = "mac.example.ts.net",
                        port = sshd.server.port,
                        user = "me",
                        check = HostCheck.Pinned(sshd.hostKeyLine),
                        auth = HostConnection.Auth.Key(sshd.phoneKey),
                        connectTimeoutMs = 200,
                        staggerMs = 20,
                        resolve = { addrs },
                        socketFactory = { Socket().also { createdSockets += it } },
                        dialAddress = { s, addr, p, timeout ->
                            if (addr.hostAddress?.contains(':') == true) {
                                releaseV6.await(5, TimeUnit.SECONDS)
                                throw IOException("held v6")
                            } else {
                                s.connect(InetSocketAddress(addr, p), timeout)
                            }
                        },
                        beforeHandoff = {
                            // Expire monotonic deadline right before handoff!
                            extraOffsetNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(500L))
                        },
                        nanoClock = { System.nanoTime() + extraOffsetNanos.get() },
                        scheduleHandshakeDeadline = { _, _ -> java.util.concurrent.CompletableFuture<Unit>() },
                    )
                    fail("expected timeout on expired handoff for ${addrs.size} addresses")
                } catch (e: ConnectionFailedException) {
                    assertEquals(UiText.of(R.string.conn_timed_out), e.text)
                }
                releaseV6.countDown()
                assertTrue("all sockets closed on expired handoff (${addrs.size} addrs)", createdSockets.isNotEmpty() && createdSockets.all { it.isClosed })
                assertEquals("zero SSH auth attempts on expired handoff", 0, sshd.authAttempts.get())
                val closedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (sshd.liveSshSessions.get() != 0 && System.nanoTime() < closedDeadline) {
                    Thread.yield()
                }
                assertEquals("zero live SSH sessions remain on expired handoff", 0, sshd.liveSshSessions.get())
            } finally {
                releaseV6.countDown()
            }
        }
    }

    @Test fun openWithDialerClosesLateSocketWhenServerHoldsBanner() {
        val serverSocket = ServerSocket(0)
        toClose += serverSocket
        val accepted = CopyOnWriteArrayList<Socket>()
        val clientSocket = AtomicReference<Socket?>(null)
        val bannerAccepted = CountDownLatch(1)
        val acceptThread = thread(name = "silent-banner-server", isDaemon = true) {
            runCatching {
                val s = serverSocket.accept()
                accepted += s
                bannerAccepted.countDown()
                // Hold TCP connection open without writing any SSH banner!
                s.getInputStream().read()
            }
        }
        try {
            val startNanos = System.nanoTime()
            try {
                HostConnection.openWithDialer(
                    host = "mac.example.ts.net",
                    port = serverSocket.localPort,
                    user = "me",
                    check = HostCheck.Pinned(ecOpenSsh(ecKeyPair())),
                    auth = HostConnection.Auth.Key(ecKeyPair()),
                    connectTimeoutMs = 200,
                    resolve = { listOf(InetAddress.getByName("127.0.0.1")) },
                    socketFactory = { Socket().also { clientSocket.set(it) } },
                    dialAddress = { s, addr, p, timeout ->
                        // Consume part of the connect budget before returning a late socket to sshlib's banner read.
                        Thread.sleep(90)
                        s.connect(InetSocketAddress(addr, p), timeout)
                    },
                )
                fail("expected timeout when server holds SSH banner")
            } catch (e: ConnectionFailedException) {
                assertEquals(UiText.of(R.string.conn_timed_out), e.text)
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("silent banner server accepted TCP", bannerAccepted.await(2, TimeUnit.SECONDS))
            assertTrue("held banner must time out promptly near 200ms, took ${elapsedMs}ms", elapsedMs < 1_500L)
            assertTrue("captured client socket must be closed on banner timeout", clientSocket.get()!!.isClosed)
        } finally {
            accepted.forEach { runCatching { it.close() } }
            runCatching { serverSocket.close() }
            acceptThread.join(1_000)
        }
    }

    @Test fun openWithDialerRejectsLateKexPastAbsoluteDeadlineWithWithheldWatchdogAndZeroAuth() {
        val sshd = FaultySshd().also { toClose += it }
        val nowNanos = java.util.concurrent.atomic.AtomicLong(10_000_000_000L)
        val clientSocket = AtomicReference<Socket?>(null)
        try {
            HostConnection.openWithDialer(
                host = "mac.example.ts.net",
                port = sshd.server.port,
                user = "me",
                check = HostCheck.Pinned(sshd.hostKeyLine),
                auth = HostConnection.Auth.Key(sshd.phoneKey),
                connectTimeoutMs = 200,
                resolve = { listOf(InetAddress.getByName("127.0.0.1")) },
                socketFactory = { Socket().also { clientSocket.set(it) } },
                nanoClock = { nowNanos.get() },
                // Watchdog withheld so valid KEX completes cleanly, then deadline expires before commit!
                scheduleHandshakeDeadline = { _, _ -> java.util.concurrent.CompletableFuture<Unit>() },
                beforeCommitHandshake = { nowNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(500L)) },
            )
            fail("expected timeout when valid KEX finishes after absolute deadline")
        } catch (e: ConnectionFailedException) {
            assertEquals(UiText.of(R.string.conn_timed_out), e.text)
        }
        assertTrue("socket closed on late KEX timeout", clientSocket.get()!!.isClosed)
        assertEquals("zero USERAUTH attempts may occur after lost handshake deadline", 0, sshd.authAttempts.get())
    }

    @Test fun runBoundedDelayedStdinGetterWhileCloseGatedWritesZeroLateBytes() {
        val stdinEntered = CountDownLatch(1)
        val releaseStdinGetter = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val stdinWorkerDone = CountDownLatch(1)
        val stdinBytes = ByteArrayOutputStream()
        val stdinClosed = AtomicBoolean(false)

        val ch = object : HostConnection.RunChannel {
            override fun exec(command: String) {}
            override val stdin: OutputStream
                get() {
                    stdinEntered.countDown()
                    releaseStdinGetter.await(5, TimeUnit.SECONDS)
                    return object : OutputStream() {
                        override fun write(b: Int) { stdinBytes.write(b) }
                        override fun write(b: ByteArray, off: Int, len: Int) { stdinBytes.write(b, off, len) }
                        override fun close() { stdinClosed.set(true) }
                    }
                }
            override val stdout: InputStream = object : InputStream() {
                override fun read(): Int {
                    releaseClose.await(5, TimeUnit.SECONDS)
                    return -1
                }
            }
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override val exitStatus: Int? = null
            override fun waitForExit(timeoutMs: Long): Boolean = true
            override fun close() { releaseClose.await(5, TimeUnit.SECONDS) }
        }

        val trackingExec = Executors.newCachedThreadPool { r -> Thread(r, "test-stdin-recheck").apply { isDaemon = true } }
        try {
            try {
                HostConnection.runBounded(
                    openChannel = { ch },
                    command = "stdin-cmd",
                    stdin = "must-not-write",
                    timeoutMs = 100L,
                    executor = object : AbstractExecutorService() {
                        override fun shutdown() = trackingExec.shutdown()
                        override fun shutdownNow() = trackingExec.shutdownNow()
                        override fun isShutdown() = trackingExec.isShutdown
                        override fun isTerminated() = trackingExec.isTerminated
                        override fun awaitTermination(t: Long, u: TimeUnit) = trackingExec.awaitTermination(t, u)
                        override fun execute(command: Runnable) {
                            trackingExec.execute {
                                try { command.run() } finally {
                                    if (stdinEntered.count == 0L) stdinWorkerDone.countDown()
                                }
                            }
                        }
                    },
                )
                fail("expected CommandTimeoutException")
            } catch (_: CommandTimeoutException) {
            }
            assertTrue("stdin getter was entered before timeout", stdinEntered.await(2, TimeUnit.SECONDS))
            // Release held stdin getter WHILE close() is still gated!
            releaseStdinGetter.countDown()
            assertTrue("stdin worker completed cleanly", stdinWorkerDone.await(2, TimeUnit.SECONDS))
            assertEquals("zero late stdin bytes written after timeout", 0, stdinBytes.size())
            assertFalse("zero late stdin EOF sent after timeout", stdinClosed.get())
        } finally {
            releaseStdinGetter.countDown()
            releaseClose.countDown()
            trackingExec.shutdownNow()
        }
    }

    @Test fun hostWatchHeldFirstNotifyAcrossSameEpochReplacementDoesNotPostStaleOrConsumeEpisode() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val posted = java.util.concurrent.LinkedBlockingQueue<dev.agdroid.core.AlertRules.Alert>()
        val firstNotifyEntered = CountDownLatch(1)
        val releaseFirstNotify = CountDownLatch(1)
        val holdFirst = AtomicBoolean(true)
        val postLock = Any()

        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 30 },
        )
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = {},
            deliverAlert = { alert, gate ->
                if (alert.questionId == "q1" && holdFirst.compareAndSet(true, false)) {
                    firstNotifyEntered.countDown()
                    releaseFirstNotify.await(5, TimeUnit.SECONDS)
                }
                val ok = gate.admit {
                    synchronized(postLock) {
                        posted += alert
                    }
                }
                if (ok) gate.onDelivered()
                ok
            },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            releaseFirstNotify.countDown()
            watch.stop()
        }
        watch.start()

        val st0 = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() }
            }
        }
        val s1 = st0.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // 1) Publish Q1 for S1 -> sink holds BEFORE actual post.
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q1","title":"Old Q1"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        assertTrue("first notify held before post", firstNotifyEntered.await(3, TimeUnit.SECONDS))

        // 2) Same-epoch replacement Q2 arrives while Q1's notify is STILL held!
        val beforeQ2 = stream.state.value
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":4,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q2","title":"Fresh Q2"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== beforeQ2 } } }

        // 3) Release held Q1 -> sink rejects stale Q1, episode NOT consumed, B posts Fresh Q2!
        releaseFirstNotify.countDown()
        val delivered = posted.poll(5, TimeUnit.SECONDS)
        assertEquals("only fresh Q2 must be posted", "q2", delivered?.questionId)

        // 4) Emit an unchanged follow-up with Q2 -> one-notification rule holds (0 duplicate posts for Q2)!
        val beforeDup = stream.state.value
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":5,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q2","title":"Fresh Q2"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== beforeDup } } }
        assertEquals("one-notification rule preserves no duplicate for delivered Q2", null, posted.poll(150, TimeUnit.MILLISECONDS))
    }

    @Test fun hostWatchHeldSettlementAcrossReplacementNeverCancelsNewerNotification() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val activeNotifications = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val settleEntered = CountDownLatch(1)
        val releaseSettle = CountDownLatch(1)
        val settleDone = CountDownLatch(1)
        val holdFirstSettle = AtomicBoolean(true)
        val alertPosted = CountDownLatch(1)
        val notifyLock = Any()

        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 30 },
        )
        val watch = HostWatch(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            onAlert = {},
            deliverAlert = { alert, gate ->
                val ok = gate.admit {
                    synchronized(notifyLock) {
                        activeNotifications += alert.sessionId
                        alertPosted.countDown()
                    }
                }
                if (ok) gate.onDelivered()
                ok
            },
            deliverSettled = { waiting, gate ->
                if (waiting.isEmpty() && stream.state.value.rows.isNotEmpty() && holdFirstSettle.compareAndSet(true, false)) {
                    settleEntered.countDown()
                    releaseSettle.await(5, TimeUnit.SECONDS)
                    gate.admit {
                        synchronized(notifyLock) {
                            activeNotifications.retainAll(waiting)
                        }
                    }
                    settleDone.countDown()
                } else {
                    gate.admit {
                        synchronized(notifyLock) {
                            activeNotifications.retainAll(waiting)
                        }
                    }
                }
            },
            assumeAway = true,
            awayEveryMs = 60_000,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            releaseSettle.countDown()
            watch.stop()
        }
        watch.start()

        assertTrue("initial empty settlement held", settleEntered.await(5, TimeUnit.SECONDS))
        val st0 = stream.state.value
        val s1 = st0.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>()[0].session
        val winEpoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"

        // Publish newer snapshot with S1 waiting while the old empty settlement is STILL held!
        mac.catalogOut!!("""{"frame":{"epoch":"$winEpoch","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","question":{"pane":"${s1.primary}","ask":{"buttons":[{"id":"y","label":"Yes"}],"id":"q1","title":"Need you"}}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")
        runBlocking { withTimeout(5_000) { stream.state.first { it !== st0 } } }

        // Release old empty settlement -> stillCurrent() is FALSE -> newer S1 notification MUST survive!
        releaseSettle.countDown()
        assertTrue("held settlement unwound", settleDone.await(3, TimeUnit.SECONDS))
        assertTrue("newer S1 notification posted", alertPosted.await(5, TimeUnit.SECONDS))
        assertTrue("held stale settlement must never cancel newer S1 notification: $activeNotifications", s1.id in activeNotifications)
    }

    @Test fun catalogStreamStopDuringHeldKexExitsPromptlyWithZeroAuthAndClosedSocket() {
        val serverSocket = ServerSocket(0)
        toClose += serverSocket
        val accepted = CopyOnWriteArrayList<Socket>()
        val clientSocket = AtomicReference<Socket?>(null)
        val kexAccepted = CountDownLatch(1)
        val connectExited = CountDownLatch(1)
        val acceptThread = thread(name = "held-kex-server", isDaemon = true) {
            runCatching {
                val s = serverSocket.accept()
                accepted += s
                kexAccepted.countDown()
                // Hold TCP open without completing SSH KEX!
                s.getInputStream().read()
            }
        }
        val stream = CatalogStream(
            connect = {
                try {
                    HostConnection.openWithDialer(
                        host = "mac.example.ts.net",
                        port = serverSocket.localPort,
                        user = "me",
                        check = HostCheck.Pinned(ecOpenSsh(ecKeyPair())),
                        auth = HostConnection.Auth.Key(ecKeyPair()),
                        connectTimeoutMs = 15_000,
                        resolve = { listOf(InetAddress.getByName("127.0.0.1")) },
                        socketFactory = { Socket().also { clientSocket.set(it) } },
                    )
                } finally {
                    connectExited.countDown()
                }
            },
        )
        try {
            stream.start()
            assertTrue("TCP accepted while KEX held", kexAccepted.await(3, TimeUnit.SECONDS))

            val startNanos = System.nanoTime()
            stream.stop()
            assertTrue("worker exited promptly while server KEX gate remained held", connectExited.await(2, TimeUnit.SECONDS))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("stop during held KEX took ${elapsedMs}ms", elapsedMs < 1_500L)
            assertTrue("retired pre-adoption socket closed", clientSocket.get()!!.isClosed)
        } finally {
            stream.stop()
            accepted.forEach { runCatching { it.close() } }
            runCatching { serverSocket.close() }
            acceptThread.join(1_000)
        }
    }

    @Test fun catalogStreamStopDuringHeldServerAuthExitsPromptlyAndClosesSocket() {
        val sshd = FaultySshd().also { toClose += it }
        val authGate = CountDownLatch(1)
        sshd.holdNextAuth = authGate
        val clientSocket = AtomicReference<Socket?>(null)
        val connectExited = CountDownLatch(1)

        val stream = CatalogStream(
            connect = {
                try {
                    HostConnection.openWithDialer(
                        host = "mac.example.ts.net",
                        port = sshd.server.port,
                        user = "me",
                        check = HostCheck.Pinned(sshd.hostKeyLine),
                        auth = HostConnection.Auth.Key(sshd.phoneKey),
                        connectTimeoutMs = 15_000,
                        resolve = { listOf(InetAddress.getByName("127.0.0.1")) },
                        socketFactory = { Socket().also { clientSocket.set(it) } },
                    )
                } finally {
                    connectExited.countDown()
                }
            },
        )
        try {
            stream.start()
            assertTrue("server entered USERAUTH", sshd.authEntered.await(3, TimeUnit.SECONDS))

            // Call stop() WHILE server USERAUTH gate is STILL HELD!
            val startNanos = System.nanoTime()
            stream.stop()
            assertTrue("worker exited promptly while server USERAUTH gate remained held", connectExited.await(2, TimeUnit.SECONDS))
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("stop during held USERAUTH took ${elapsedMs}ms", elapsedMs < 1_500L)
            assertTrue("retired socket closed during held USERAUTH", clientSocket.get()!!.isClosed)
        } finally {
            authGate.countDown()
            stream.stop()
        }
    }

    @Test fun runBoundedStalledStdinWriteReleasedAfterTimeoutEmitsZeroLateEof() {
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val stdinWorkerDone = CountDownLatch(1)
        val stdinClosed = AtomicBoolean(false)

        val ch = object : HostConnection.RunChannel {
            override fun exec(command: String) {}
            override val stdin: OutputStream = object : OutputStream() {
                override fun write(b: Int) {}
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writeEntered.countDown()
                    releaseWrite.await(5, TimeUnit.SECONDS)
                }
                override fun close() { stdinClosed.set(true) }
            }
            override val stdout: InputStream = object : InputStream() {
                override fun read(): Int {
                    releaseClose.await(5, TimeUnit.SECONDS)
                    return -1
                }
            }
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override val exitStatus: Int? = null
            override fun waitForExit(timeoutMs: Long): Boolean = true
            override fun close() { releaseClose.await(5, TimeUnit.SECONDS) }
        }

        val trackingExec = Executors.newCachedThreadPool { r -> Thread(r, "test-stdin-eof").apply { isDaemon = true } }
        try {
            try {
                HostConnection.runBounded(
                    openChannel = { ch },
                    command = "stdin-eof-cmd",
                    stdin = "payload",
                    timeoutMs = 100L,
                    executor = object : AbstractExecutorService() {
                        override fun shutdown() = trackingExec.shutdown()
                        override fun shutdownNow() = trackingExec.shutdownNow()
                        override fun isShutdown() = trackingExec.isShutdown
                        override fun isTerminated() = trackingExec.isTerminated
                        override fun awaitTermination(t: Long, u: TimeUnit) = trackingExec.awaitTermination(t, u)
                        override fun execute(command: Runnable) {
                            trackingExec.execute {
                                try { command.run() } finally {
                                    if (writeEntered.count == 0L) stdinWorkerDone.countDown()
                                }
                            }
                        }
                    },
                )
                fail("expected CommandTimeoutException")
            } catch (_: CommandTimeoutException) {
            }
            assertTrue("stdin write was admitted before timeout", writeEntered.await(2, TimeUnit.SECONDS))
            // Release stalled write AFTER timeout while ch.close() is still held -> MUST NOT emit wire EOF!
            releaseWrite.countDown()
            assertTrue("stdin worker unwound cleanly", stdinWorkerDone.await(2, TimeUnit.SECONDS))
            assertFalse("stalled stdin write returning after timeout must NOT send late EOF", stdinClosed.get())
        } finally {
            releaseWrite.countDown()
            releaseClose.countDown()
            trackingExec.shutdownNow()
        }
    }

    @Test fun paneControllerStreamingOpenTimeoutRetiresDeadLinkAndEntersBackoffWhileOpenGateHeld() {
        val sshd = FaultySshd().also { toClose += it }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        // Open #1 = pre-attach question presence (passes); Open #2 = streaming attach OPEN (HELD!).
        val attachOpenGate = CountDownLatch(1)
        val attachOpenHeld = CountDownLatch(1)
        sshd.holdOpens = { n ->
            if (n == 2) {
                attachOpenHeld.countDown()
                attachOpenGate
            } else null
        }

        val connects = AtomicInteger()
        val backoffDelays = CopyOnWriteArrayList<Long>()
        val controllerRef = AtomicReference<PaneController?>()
        try {
            val controller = PaneController(
                connect = { connects.incrementAndGet(); sshd.connect() },
                pane = pane,
                agent = false,
                preAttachTimeoutMs = 150,
                redrawDelayMs = 60_000,
                presenceEveryMs = 60_000,
                backoffMs = { 30 },
                sleep = { ms -> backoffDelays += ms },
            )
            controllerRef.set(controller)
            toClose += AutoCloseable { controller.close() }

            val liveLatch = CountDownLatch(1)
            val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
            controller.start(80, 24, object : RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach {
                        controllerRef.get()?.onRoleReport(it.groupValues[1])
                        if (controllerRef.get()?.state?.value == PaneController.Phase.Live) liveLatch.countDown()
                    }
                }
                override fun onExit(code: Int) {}
            })

            assertTrue("first attach OPEN was held", attachOpenHeld.await(3, TimeUnit.SECONDS))
            // BEFORE releasing attachOpenGate: streaming open MUST time out, retire link 1, run backoff, dial link 2, and reach Live!
            assertTrue("reached Live on fresh link while first attach OPEN gate STILL held", liveLatch.await(5, TimeUnit.SECONDS))
            assertTrue("backoff delay recorded after streaming open timeout: $backoffDelays", backoffDelays.isNotEmpty())
            assertTrue("dialed a fresh link after streaming open timeout", connects.get() >= 2)
        } finally {
            attachOpenGate.countDown()
        }
    }

    @Test fun hostWatchStopWhileCheckAliveHeldDoesNotRedialAndAwaitsProbeCompletion() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val probeConnects = AtomicInteger()
        val alerts = CopyOnWriteArrayList<dev.agdroid.core.AlertRules.Alert>()
        val holdAlive = AtomicReference<CountDownLatch?>(null)
        val aliveEntered = CountDownLatch(1)
        val probeDoneAfterStop = CountDownLatch(1)
        val watchStopped = AtomicBoolean(false)
        toClose += AutoCloseable { holdAlive.get()?.countDown() }

        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 50 },
        )
        val watch = HostWatch(
            connect = {
                probeConnects.incrementAndGet()
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            onAlert = { alerts += it },
            awayEveryMs = 40,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        watch.checkAlive = { c ->
            val gate = holdAlive.get()
            if (gate != null) {
                aliveEntered.countDown()
                gate.await(5, TimeUnit.SECONDS)
                false
            } else {
                c.isAlive()
            }
        }
        watch.onProbeFinished = { _ -> if (watchStopped.get()) probeDoneAfterStop.countDown() }
        toClose += AutoCloseable { watch.stop() }
        watch.start()

        val waitLive = System.currentTimeMillis() + 5000
        while ((stream.state.value.status != CatalogStream.Status.Live || stream.state.value.rows.isEmpty()) && System.currentTimeMillis() < waitLive) Thread.sleep(20)
        val target = stream.state.value.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>().first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${target.id}","name":"${target.name}","primary":"${target.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")

        // Wait for initial probe, then hold checkAlive in flight while live.
        val waitFirst = System.currentTimeMillis() + 3000
        while (mac.awayProbes.get() < 1 && System.currentTimeMillis() < waitFirst) Thread.sleep(20)
        val gate = CountDownLatch(1)
        holdAlive.set(gate)
        assertTrue("checkAlive entered while live", aliveEntered.await(3, TimeUnit.SECONDS))

        // Call stop() while checkAlive is STILL held, then release checkAlive and await probe completion!
        mac.awayReply = "agdroid-away 1 0 none"
        val connectsBeforeStop = probeConnects.get()
        val probesBeforeStop = mac.awayProbes.get()
        watchStopped.set(true)
        watch.stop()
        gate.countDown()
        assertTrue("held probe completed after stop()", probeDoneAfterStop.await(3, TimeUnit.SECONDS))
        assertEquals("stop() during held checkAlive must not redial", connectsBeforeStop, probeConnects.get())
        assertEquals("stop() during held checkAlive must not run away probe", probesBeforeStop, mac.awayProbes.get())
        assertTrue("no alert after stop()", alerts.isEmpty())
    }

    @Test fun friendlyConnectionErrorsHideRawJavaMessages() {
        val closedPort = ServerSocket(0).use { it.localPort }
        try {
            HostConnection.open("127.0.0.1", closedPort, "me", HostCheck.Pinned(ecOpenSsh(ecKeyPair())), HostConnection.Auth.Key(ecKeyPair()))
            fail("expected ConnectionFailedException")
        } catch (e: ConnectionFailedException) {
            assertTrue("expected conn_refused or conn_failed, got ${e.text}", e.text.id == R.string.conn_refused || e.text.id == R.string.conn_failed)
        }
        assertEquals(UiText.of(R.string.conn_unknown_host), UiText.from(HostConnection.friendlyConnectionError(IOException("wrap", UnknownHostException("bad")), connecting = true)))
        assertEquals(UiText.of(R.string.conn_timed_out), UiText.from(HostConnection.friendlyConnectionError(IOException("wrap", SocketTimeoutException("read")), connecting = true)))
        assertEquals(UiText.of(R.string.conn_refused), UiText.from(HostConnection.friendlyConnectionError(IOException("wrap", ConnectException("refused")), connecting = true)))
        assertEquals(UiText.of(R.string.conn_unreachable), UiText.from(HostConnection.friendlyConnectionError(IOException("wrap", NoRouteToHostException("no route")), connecting = true)))
        assertEquals(UiText.of(R.string.link_dropped), UiText.from(HostConnection.friendlyConnectionError(EOFException("eof"), connecting = false)))
    }

    @Test fun preAttachPresenceOpenTimeoutRetiresFailedLinkAndDialsFreshWhileGateHeld() {
        val sshd = FaultySshd().also { toClose += it }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val firstOpenGate = CountDownLatch(1)
        // Hold ONLY the 1st OPEN (pre-attach question presence on connection 1); keep gate held through recovery!
        sshd.holdOpens = { n -> if (n == 1) firstOpenGate else null }
        val connects = AtomicInteger()
        val controllerRef = AtomicReference<PaneController?>()

        try {
            val controller = PaneController(
                connect = {
                    connects.incrementAndGet()
                    sshd.connect()
                },
                pane = pane,
                agent = false,
                redrawDelayMs = 50,
                presenceEveryMs = 60_000,
                backoffMs = { 20 },
                preAttachTimeoutMs = 200,
            )
            controllerRef.set(controller)
            toClose += AutoCloseable { controller.close() }

            val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
            controller.start(80, 24, object : RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach { controllerRef.get()?.onRoleReport(it.groupValues[1]) }
                }
                override fun onExit(code: Int) {}
            })

            // While firstOpenGate is STILL held: PaneController must time out presence, retire connection 1,
            // dial fresh connection 2, preserve ZMX_MANAGED_CLAIM=1, and reach Live!
            val deadline = System.currentTimeMillis() + 5000
            while (controller.state.value != PaneController.Phase.Live && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(PaneController.Phase.Live, controller.state.value)
            assertTrue("expected fresh dial after pre-attach presence timeout, connects=${connects.get()}", connects.get() >= 2)
            assertTrue("claim must be preserved", sshd.attaches.single().contains("'ZMX_MANAGED_CLAIM=1'"))
            assertTrue(controller.presenceOk)
        } finally {
            firstOpenGate.countDown()
        }
    }

    @Test fun keepHostSizeGridDropRetiresDeadLinkWhileMalformedGridRetainsHealthyLink() {
        val sshd = FaultySshd().also { toClose += it }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        // Call 1: drop transport -> must retire link A; Retry dials fresh link B.
        // Call 2: malformed grid on healthy link B -> must retain link B; Retry reuses link B without dialing C!
        // Call 3: valid grid on link B -> attaches with original ZMX_MANAGED_CLAIM=1!
        sshd.screenBehavior = { call ->
            when (call) {
                1 -> "drop"
                2 -> "bad"
                else -> "ok:78 142 56 2 9 0\nprompt"
            }
        }
        val connects = AtomicInteger()
        val controllerRef = AtomicReference<PaneController?>()
        val controller = PaneController(
            connect = { connects.incrementAndGet(); sshd.connect() },
            pane = pane,
            agent = false,
            redrawDelayMs = 50,
            presenceEveryMs = 60_000,
            keepHostSize = { true },
            preAttachTimeoutMs = 2_000,
        )
        controllerRef.set(controller)
        toClose += AutoCloseable { controller.close() }

        val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
        val grids = CopyOnWriteArrayList<String>()
        controller.start(50, 26, object : RemotePty.Sink {
            override fun onGrid(columns: Int, rows: Int) { grids += "${columns}x$rows" }
            override fun onBytes(data: ByteArray, count: Int) {
                osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach { controllerRef.get()?.onRoleReport(it.groupValues[1]) }
            }
            override fun onExit(code: Int) {}
        })

        // 1) Transport dropped during screen read -> SizeUnread, link A retired.
        val wait1 = System.currentTimeMillis() + 5000
        while (controller.state.value != PaneController.Phase.SizeUnread && System.currentTimeMillis() < wait1) Thread.sleep(20)
        assertEquals(PaneController.Phase.SizeUnread, controller.state.value)
        assertEquals(1, connects.get())

        // 2) Retry dials fresh link B (connects == 2), gets malformed grid -> SizeUnread, healthy link B retained.
        controller.retrySize()
        val wait2 = System.currentTimeMillis() + 5000
        while ((sshd.screenCalls.get() < 2 || controller.state.value != PaneController.Phase.SizeUnread) && System.currentTimeMillis() < wait2) Thread.sleep(20)
        assertEquals(PaneController.Phase.SizeUnread, controller.state.value)
        assertEquals("retry after transport drop must dial fresh link B", 2, connects.get())

        // 3) Retry again reuses healthy link B (still connects == 2!), reads grid 142x56, attaches with original claim!
        controller.retrySize()
        val wait3 = System.currentTimeMillis() + 5000
        while (controller.state.value != PaneController.Phase.Live && System.currentTimeMillis() < wait3) Thread.sleep(20)
        assertEquals(PaneController.Phase.Live, controller.state.value)
        assertEquals("malformed grid on healthy link B must retain link B", 2, connects.get())
        assertEquals(listOf("142x56"), grids.toList())
        assertTrue("original claim preserved across retries", sshd.attaches.single().contains("'ZMX_MANAGED_CLAIM=1'"))
    }

    @Test fun paneControllerEofWithHeldExitFencesWatchdogAndOldRoleAndStillReconnects() {
        val sshd = FaultySshd().also { toClose += it }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val firstEofSent = CountDownLatch(1)
        val releaseExit = CountDownLatch(1)
        val firstNonce = AtomicReference<String?>(null)
        val watchdogChecked = CountDownLatch(1)

        sshd.attachBehavior = { attempt, nonce, output, _, _, channel, alive ->
            if (attempt == 1) {
                firstNonce.set(nonce)
                // Send real wire SSH_MSG_CHANNEL_EOF WITHOUT sending exit-status (holding exit while watchdog fires!).
                (channel as FaultySshd.FaultyChannel).emitEof()
                firstEofSent.countDown()
                releaseExit.await(5, TimeUnit.SECONDS)
                // Drop connection without exit-status so PaneController reconnects rather than marking Gone.
                channel.session.close(true)
            } else {
                output.write("reconnected\u001b]2;zmx-role;$nonce:leader:$attempt\u001b\\".toByteArray())
                output.flush()
                while (alive.get()) Thread.sleep(20)
            }
        }

        val controllerRef = AtomicReference<PaneController?>()
        try {
            val controller = PaneController(
                connect = { sshd.connect() },
                pane = pane,
                agent = false,
                openDeadlineMs = 150,
                redrawDelayMs = 50,
                presenceEveryMs = 60_000,
                backoffMs = { 20 },
            )
            controller.onOpenWatchdogChecked = { watchdogChecked.countDown() }
            controllerRef.set(controller)
            toClose += AutoCloseable { controller.close() }

            val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
            controller.start(80, 24, object : RemotePty.Sink {
                override fun onBytes(data: ByteArray, count: Int) {
                    osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach { controllerRef.get()?.onRoleReport(it.groupValues[1]) }
                }
                override fun onExit(code: Int) {}
            })

            // 1) Wait for pre-role EOF while EXIT_STATUS is still held on the server.
            assertTrue("first attach sent EOF", firstEofSent.await(5, TimeUnit.SECONDS))
            // 2) Wait for the 150ms open-deadline watchdog to actually run while EXIT_STATUS is STILL held!
            assertTrue("watchdog checked", watchdogChecked.await(3, TimeUnit.SECONDS))
            assertFalse("watchdog must NOT set Failed after pre-role EOF", controller.state.value is PaneController.Phase.Failed)

            // 3) Deliver a delayed role report with the retired attempt's nonce while EXIT_STATUS is STILL held!
            controller.onRoleReport("${firstNonce.get()}:leader:1")
            assertFalse("delayed role report must NOT publish Live", controller.state.value == PaneController.Phase.Live)
            assertFalse("phase must NOT become Failed", controller.state.value is PaneController.Phase.Failed)

            // 4) Release exit/close -> PaneController cleanly reconnects on attempt 2 and reaches Live!
            releaseExit.countDown()
            val waitLive = System.currentTimeMillis() + 5000
            while (controller.state.value != PaneController.Phase.Live && System.currentTimeMillis() < waitLive) Thread.sleep(20)
            assertEquals(PaneController.Phase.Live, controller.state.value)
            assertEquals(2, sshd.attaches.size)
        } finally {
            releaseExit.countDown()
        }
    }

    @Test fun catalogStreamUsesSharedBackoffScheduleAndResetsOnLive() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val failConnect = AtomicBoolean(true)
        val sawLive = AtomicBoolean(false)
        val delays = CopyOnWriteArrayList<Long>()
        val elevenDone = CountDownLatch(1)
        val afterReset = CountDownLatch(1)
        val parkAfterReset = CountDownLatch(1)
        toClose += AutoCloseable { parkAfterReset.countDown() }

        val stream = CatalogStream(
            connect = {
                if (failConnect.get()) throw ConnectionFailedException(UiText.of(R.string.conn_refused))
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            sleep = { ms ->
                delays += ms
                if (!sawLive.get() && delays.size == expectedSchedule.size) {
                    failConnect.set(false)
                    elevenDone.countDown()
                } else if (sawLive.get()) {
                    afterReset.countDown()
                    runCatching { parkAfterReset.await(5, TimeUnit.SECONDS) }
                }
            },
        )
        toClose += AutoCloseable { stream.stop() }
        stream.start()

        assertTrue("expected 11 backoff delays", elevenDone.await(5, TimeUnit.SECONDS))
        assertEquals(expectedSchedule, delays.take(expectedSchedule.size))

        val waitLive = System.currentTimeMillis() + 5000
        while ((stream.state.value.status != CatalogStream.Status.Live || !stream.state.value.fresh || stream.state.value.windows.isEmpty()) && System.currentTimeMillis() < waitLive) {
            Thread.sleep(20)
        }
        assertEquals(CatalogStream.Status.Live, stream.state.value.status)
        sawLive.set(true)
        mac.closeCatalog!!()
        assertTrue("expected post-reset backoff delay", afterReset.await(5, TimeUnit.SECONDS))
        assertEquals(1_000L, delays[expectedSchedule.size])
    }

    @Test fun catalogStreamRetryEpochPreventsLostRetryAndZeroWindowResetsBackoff() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        mac.windowsReply = """{"kind":"catalog.windows","windows":[]}"""

        val attempts = AtomicInteger()
        lateinit var stream: CatalogStream
        stream = CatalogStream(
            connect = {
                if (attempts.incrementAndGet() == 1) throw ConnectionFailedException(UiText.of(R.string.conn_refused))
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            backoffMs = { 300_000L },
        )
        stream.beforeWait = { if (attempts.get() == 1) stream.retryNow() }
        toClose += AutoCloseable { stream.stop() }
        stream.start()

        val waitLive = System.currentTimeMillis() + 5000
        while ((stream.state.value.status != CatalogStream.Status.Live || !stream.state.value.fresh) && System.currentTimeMillis() < waitLive) {
            Thread.sleep(20)
        }
        assertEquals(CatalogStream.Status.Live, stream.state.value.status)
        assertTrue("zero-window catalog should be live and not loading", stream.state.value.windows.isEmpty() && !stream.state.value.loading)
        stream.stop()

        val failConnect = AtomicBoolean(true)
        val sawZeroLive = AtomicBoolean(false)
        val delays = CopyOnWriteArrayList<Long>()
        val reachedLate = CountDownLatch(1)
        val resetAfterZero = CountDownLatch(1)
        val park = CountDownLatch(1)
        toClose += AutoCloseable { park.countDown() }

        val stream2 = CatalogStream(
            connect = {
                if (failConnect.get()) throw ConnectionFailedException(UiText.of(R.string.conn_refused))
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            sleep = { ms ->
                delays += ms
                if (!sawZeroLive.get() && delays.size == expectedSchedule.size) {
                    failConnect.set(false)
                    reachedLate.countDown()
                } else if (sawZeroLive.get()) {
                    resetAfterZero.countDown()
                    runCatching { park.await(5, TimeUnit.SECONDS) }
                }
            },
        )
        toClose += AutoCloseable { stream2.stop() }
        stream2.start()

        assertTrue(reachedLate.await(5, TimeUnit.SECONDS))
        val waitZero = System.currentTimeMillis() + 5000
        while ((stream2.state.value.status != CatalogStream.Status.Live || !stream2.state.value.fresh) && System.currentTimeMillis() < waitZero) {
            Thread.sleep(20)
        }
        assertEquals(CatalogStream.Status.Live, stream2.state.value.status)
        sawZeroLive.set(true)
        mac.closeCatalog!!()
        assertTrue(resetAfterZero.await(5, TimeUnit.SECONDS))
        assertEquals(1_000L, delays[expectedSchedule.size])
    }

    @Test fun paneControllerUsesSharedBackoffWithoutPresenceRedialsAndResetsOnlyAfterLeadership() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val failConnect = AtomicBoolean(true)
        val connectAttempts = AtomicInteger()
        val delays = CopyOnWriteArrayList<Long>()
        val enteredLateBackoff = CountDownLatch(1)
        val releaseLateBackoff = CountDownLatch(1)
        val observedPresenceTicks = CountDownLatch(5)
        val countingTicks = AtomicBoolean(false)
        val followerDropDelay = CountDownLatch(1)
        val leaderDropDelay = CountDownLatch(1)
        val parkFinal = CountDownLatch(1)
        val stage = AtomicInteger(0)
        val controllerRef = AtomicReference<PaneController?>()

        toClose += AutoCloseable {
            releaseLateBackoff.countDown()
            parkFinal.countDown()
        }

        val controller = PaneController(
            connect = {
                connectAttempts.incrementAndGet()
                if (failConnect.get()) throw ConnectionFailedException(UiText.of(R.string.conn_refused))
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            pane = pane,
            agent = false,
            redrawDelayMs = 50,
            presenceEveryMs = 30,
            sleep = { ms ->
                delays += ms
                when (stage.get()) {
                    0 -> if (delays.size == expectedSchedule.size) {
                        countingTicks.set(true)
                        enteredLateBackoff.countDown()
                        releaseLateBackoff.await(5, TimeUnit.SECONDS)
                    }
                    1 -> {
                        followerDropDelay.countDown()
                        stage.set(2)
                        mac.attachRole = "leader"
                    }
                    2 -> {
                        leaderDropDelay.countDown()
                        parkFinal.await(5, TimeUnit.SECONDS)
                    }
                }
            },
        )
        controller.onPresenceTick = { if (countingTicks.get()) observedPresenceTicks.countDown() }
        controllerRef.set(controller)
        toClose += AutoCloseable { controller.close() }

        val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
        controller.start(80, 24, object : RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {
                osc.findAll(String(data, 0, count, Charsets.UTF_8)).forEach { controllerRef.get()?.onRoleReport(it.groupValues[1]) }
            }
            override fun onExit(code: Int) {}
        })

        // Observe 5 real presence renewal ticks while parked inside the 11th (300s) backoff -> zero extra connect() dials!
        assertTrue("expected 11th backoff", enteredLateBackoff.await(5, TimeUnit.SECONDS))
        assertEquals(expectedSchedule, delays.take(expectedSchedule.size))
        val attemptsAtBackoff = connectAttempts.get()
        assertEquals(expectedSchedule.size, attemptsAtBackoff)
        assertTrue("expected 5 presence ticks during late backoff", observedPresenceTicks.await(3, TimeUnit.SECONDS))
        assertEquals("presence thread must not dial during backoff", attemptsAtBackoff, connectAttempts.get())

        // Follower-only attach drop keeps 300s backoff.
        mac.attachRole = "follower"
        stage.set(1)
        failConnect.set(false)
        releaseLateBackoff.countDown()
        val waitTaken = System.currentTimeMillis() + 5000
        while (controller.state.value != PaneController.Phase.TakenBack && System.currentTimeMillis() < waitTaken) Thread.sleep(20)
        assertEquals(PaneController.Phase.TakenBack, controller.state.value)
        mac.attachDrop!!()
        assertTrue("expected follower drop backoff", followerDropDelay.await(5, TimeUnit.SECONDS))
        assertEquals("follower drop must keep 300s backoff", 300_000L, delays[expectedSchedule.size])

        // Leader attach drop resets backoff back to 1s.
        val waitLive = System.currentTimeMillis() + 5000
        while (controller.state.value != PaneController.Phase.Live && System.currentTimeMillis() < waitLive) Thread.sleep(20)
        assertEquals(PaneController.Phase.Live, controller.state.value)
        mac.attachDrop!!()
        assertTrue("expected leader drop backoff", leaderDropDelay.await(5, TimeUnit.SECONDS))
        assertEquals("leader drop must reset backoff to 1s", 1_000L, delays[expectedSchedule.size + 1])
    }

    @Test fun paneControllerSurvivesPresenceFailureWithoutDroppingLiveAttachAndGatesInput() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val pane = CatalogPane(
            "11111111-1111-1111-1111-111111111111", "agterm-11111111111111111111111111111111",
            CatalogEndpoint("/Applications/agterm.app/Contents/MacOS/zmx", "/Users/me/zmx"),
        )
        val connects = AtomicInteger()
        val controllerRef = AtomicReference<PaneController?>()
        val controller = PaneController(
            connect = {
                connects.incrementAndGet()
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            pane = pane,
            agent = false,
            redrawDelayMs = 50,
            presenceEveryMs = 80,
            backoffMs = { 100 },
        )
        controllerRef.set(controller)
        toClose += AutoCloseable { controller.close() }

        val osc = Regex("\u001b]2;zmx-role;([^\u001b]*)\u001b\\\\")
        val seenText = StringBuffer()
        controller.start(80, 24, object : RemotePty.Sink {
            override fun onBytes(data: ByteArray, count: Int) {
                val chunk = String(data, 0, count, Charsets.UTF_8)
                seenText.append(osc.replace(chunk) { controllerRef.get()?.onRoleReport(it.groupValues[1]); "" })
            }
            override fun onExit(code: Int) {}
        })

        val waitLive = System.currentTimeMillis() + 5000
        while ((controller.state.value != PaneController.Phase.Live || !controller.presenceOk) && System.currentTimeMillis() < waitLive) Thread.sleep(20)
        assertEquals(PaneController.Phase.Live, controller.state.value)
        assertTrue(controller.presenceOk)
        val initialAttach = mac.attaches.single()
        val connectsBefore = connects.get()

        mac.presenceReply = """{"ok":false,"error":"busy"}"""
        val waitLostPresence = System.currentTimeMillis() + 5000
        while (controller.presenceOk && System.currentTimeMillis() < waitLostPresence) Thread.sleep(20)
        assertFalse(controller.presenceOk)
        controller.write("z".toByteArray(), 0, 1)
        assertEquals(null, mac.attachInput.poll(250, TimeUnit.MILLISECONDS))
        assertEquals("live attach must not be torn down on failed renewal", 1, mac.attaches.size)
        assertEquals(initialAttach, mac.attaches.single())
        assertEquals("no redial while live attach stays up", connectsBefore, connects.get())

        mac.presenceReply = """{"ok":true}"""
        val waitBack = System.currentTimeMillis() + 5000
        while (!controller.presenceOk && System.currentTimeMillis() < waitBack) Thread.sleep(20)
        controller.write("k".toByteArray(), 0, 1)
        assertEquals('k'.code, mac.attachInput.poll(3, TimeUnit.SECONDS))
        assertEquals(1, mac.attaches.size)
        assertEquals(initialAttach, mac.attaches.single())
        assertTrue(seenText.toString().contains("hello"))
    }

    @Test fun presentStreamUsesSharedBackoffScheduleAndResetsOnLive() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val failConnect = AtomicBoolean(true)
        val delays = CopyOnWriteArrayList<Long>()
        val elevenDone = CountDownLatch(1)
        val resetDone = CountDownLatch(1)
        val park = CountDownLatch(1)
        toClose += AutoCloseable { park.countDown() }
        val liveSeen = AtomicBoolean(false)

        val stream = PresentStream(
            connect = {
                if (failConnect.get()) throw ConnectionFailedException(UiText.of(R.string.conn_refused))
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            session = "SESSION-1",
            pane = "11111111-1111-1111-1111-111111111111",
            sleep = { ms ->
                delays += ms
                if (!liveSeen.get() && delays.size == expectedSchedule.size) {
                    failConnect.set(false)
                    elevenDone.countDown()
                } else if (liveSeen.get()) {
                    resetDone.countDown()
                    runCatching { park.await(5, TimeUnit.SECONDS) }
                }
            },
        )
        toClose += AutoCloseable { stream.close() }
        stream.start()

        assertTrue("expected 11 PresentStream backoff delays", elevenDone.await(5, TimeUnit.SECONDS))
        assertEquals(expectedSchedule, delays.take(expectedSchedule.size))

        val waitLive = System.currentTimeMillis() + 5000
        while (stream.link.value != PresentStream.Link.LIVE && System.currentTimeMillis() < waitLive) Thread.sleep(20)
        assertEquals(PresentStream.Link.LIVE, stream.link.value)
        liveSeen.set(true)
        mac.presentDrop!!()
        assertTrue("expected reset backoff after PresentStream drop", resetDone.await(5, TimeUnit.SECONDS))
        assertEquals(1_000L, delays[expectedSchedule.size])
    }

    @Test fun pageLinkUsesSharedBackoffPostLoss1124AndSurfacesTypedErrors() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        mac.pageTokens += "T1"
        mac.pageAttachReply = """{"ok":true,"result":{"companionPage":{"browse":false,"identity":"x","javascript":false,"navigation":false,"page":"P-1","persistent":false,"source":{"file":{"path":"/p/i.html"}},"token":"T1"}}}"""
        val failConnect = AtomicBoolean(true)
        val delays = CopyOnWriteArrayList<Long>()
        val elevenDone = CountDownLatch(1)
        val postLossFourDone = CountDownLatch(1)
        val park = CountDownLatch(1)
        toClose += AutoCloseable { park.countDown() }
        val liveSeen = AtomicBoolean(false)

        val link = PageLink(
            connect = {
                if (failConnect.get()) throw CommandTimeoutException()
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            session = "SESSION-1",
            sleep = { ms ->
                delays += ms
                if (!liveSeen.get() && delays.size == expectedSchedule.size) {
                    failConnect.set(false)
                    elevenDone.countDown()
                } else if (liveSeen.get() && delays.size >= expectedSchedule.size + 4) {
                    postLossFourDone.countDown()
                    runCatching { park.await(5, TimeUnit.SECONDS) }
                }
            },
        )
        toClose += AutoCloseable { link.close() }
        link.start()

        assertTrue("expected 11 PageLink backoff delays", elevenDone.await(5, TimeUnit.SECONDS))
        assertEquals(expectedSchedule, delays.take(expectedSchedule.size))

        val waitLive = System.currentTimeMillis() + 5000
        while (link.state.value !is PageLink.Phase.Live && System.currentTimeMillis() < waitLive) Thread.sleep(20)
        assertTrue(link.state.value is PageLink.Phase.Live)

        liveSeen.set(true)
        failConnect.set(true)
        val waitDrop = System.currentTimeMillis() + 5000
        while (mac.pageServeDrop == null && System.currentTimeMillis() < waitDrop) Thread.sleep(10)
        mac.pageServeDrop!!.invoke()
        assertTrue("expected 1,1,2,4 post-loss delays", postLossFourDone.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(1_000L, 1_000L, 2_000L, 4_000L), delays.subList(expectedSchedule.size, expectedSchedule.size + 4))
        val reconnecting = link.state.value as PageLink.Phase.Reconnecting
        assertEquals(UiText.of(R.string.command_timed_out), reconnecting.reason)
    }

    @Test fun hostWatchHeldLivenessCheckDoesNotRedialOrPublishAfterRetryingOrStop() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val failCatalog = AtomicBoolean(false)
        val parkRetry = CountDownLatch(1)
        val probeConnects = AtomicInteger()
        val alerts = CopyOnWriteArrayList<dev.agdroid.core.AlertRules.Alert>()
        val holdAlive = AtomicReference<CountDownLatch?>(null)
        val aliveEntered = CountDownLatch(1)
        val postDisconnectTicks = CountDownLatch(4)
        val countTicks = AtomicBoolean(false)
        toClose += AutoCloseable {
            parkRetry.countDown()
            holdAlive.get()?.countDown()
        }

        val stream = CatalogStream(
            connect = {
                if (failCatalog.get()) throw ConnectionFailedException(UiText.of(R.string.conn_refused))
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            sleep = { runCatching { parkRetry.await(5, TimeUnit.SECONDS) } },
        )
        val watch = HostWatch(
            connect = {
                probeConnects.incrementAndGet()
                HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
            },
            onAlert = { alerts += it },
            awayEveryMs = 40,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        watch.checkAlive = { c ->
            val gate = holdAlive.get()
            if (gate != null) {
                aliveEntered.countDown()
                gate.await(5, TimeUnit.SECONDS)
                false // simulate slow liveness check failing after catalog went stale!
            } else {
                c.isAlive()
            }
        }
        watch.onAwayTick = { if (countTicks.get()) postDisconnectTicks.countDown() }
        toClose += AutoCloseable { watch.stop() }
        watch.start()

        val waitLive = System.currentTimeMillis() + 5000
        while ((stream.state.value.status != CatalogStream.Status.Live || stream.state.value.rows.isEmpty()) && System.currentTimeMillis() < waitLive) Thread.sleep(20)
        val target = stream.state.value.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>().first().session
        val epoch = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        mac.catalogOut!!("""{"frame":{"epoch":"$epoch","kind":"session.changed","rev":3,"session":{"id":"${target.id}","name":"${target.name}","primary":"${target.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")

        // Wait for the first probe to populate probeConn, then hold the next checkAlive in flight!
        val waitFirstProbe = System.currentTimeMillis() + 3000
        while (mac.awayProbes.get() < 1 && System.currentTimeMillis() < waitFirstProbe) Thread.sleep(20)
        val gate = CountDownLatch(1)
        holdAlive.set(gate)
        assertTrue("checkAlive entered", aliveEntered.await(3, TimeUnit.SECONDS))

        // While checkAlive is held in flight, drop the catalog into Retrying (fresh=false) AND make Mac appear away.
        mac.awayReply = "agdroid-away 1 0 none"
        failCatalog.set(true)
        mac.closeCatalog!!()
        val waitStale = System.currentTimeMillis() + 3000
        while (stream.state.value.fresh && System.currentTimeMillis() < waitStale) Thread.sleep(20)
        val connectsBeforeRelease = probeConnects.get()
        val probesBeforeRelease = mac.awayProbes.get()

        // Release held checkAlive returning false: HostWatch must NOT redial, NOT probe, and NOT publish an alert!
        countTicks.set(true)
        gate.countDown()
        assertTrue("observed 4 post-disconnect away ticks", postDisconnectTicks.await(3, TimeUnit.SECONDS))
        assertEquals("held liveness failure after Retrying must not redial", connectsBeforeRelease, probeConnects.get())
        assertEquals("no away probes while catalog stale", probesBeforeRelease, mac.awayProbes.get())
        assertTrue("no stale alert published", alerts.isEmpty())

        // Also verify stop() during an in-flight checkAlive does not redial.
        watch.stop()
        assertEquals(connectsBeforeRelease, probeConnects.get())
    }

    @Test fun openStreamBoundedTimeoutBeforeWorkerEntryReleasesPermitAndNextChannelOpensWithSiblingIntact() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        // Establish an active sibling stream channel on the same HostConnection.
        val sibling = conn.open("echo-sibling").also { toClose += AutoCloseable { runCatching { it.close() } } }
        val sibOut = sibling.stdout.bufferedReader()
        sibling.stdin.write("ping-1\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:ping-1", sibOut.readLine())

        // Single-threaded executor busy with a held blocker so openStreamBounded's callable CANNOT enter before timeout!
        val blockerEntered = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val singleExec = Executors.newSingleThreadExecutor { r -> Thread(r, "held-stream-exec").apply { isDaemon = true } }
        toClose += AutoCloseable {
            releaseBlocker.countDown()
            singleExec.shutdownNow()
        }
        singleExec.submit {
            blockerEntered.countDown()
            releaseBlocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue("blocker entered executor", blockerEntered.await(2, TimeUnit.SECONDS))

        try {
            conn.openStreamBounded("never-started", timeoutMs = 80, executor = singleExec)
            fail("expected CommandTimeoutException when worker never enters")
        } catch (_: CommandTimeoutException) {
            // expected
        }

        // Release blocker; openPermit MUST already be free so the very next channel opens cleanly and sibling stays intact!
        releaseBlocker.countDown()
        val next = conn.open("echo-sibling", timeoutMs = 2_000).also { toClose += AutoCloseable { runCatching { it.close() } } }
        val nextOut = next.stdout.bufferedReader()
        next.stdin.write("next-ok\n".toByteArray())
        next.stdin.flush()
        assertEquals("echo:next-ok", nextOut.readLine())

        sibling.stdin.write("ping-2\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:ping-2", sibOut.readLine())
    }

    @Test fun openStreamBoundedTimeoutBetweenExecAndHandoffClosesAbandonedChannelWithSiblingIntact() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        val sibling = conn.open("echo-sibling").also { toClose += AutoCloseable { runCatching { it.close() } } }
        val sibOut = sibling.stdout.bufferedReader()
        sibling.stdin.write("sib-before\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:sib-before", sibOut.readLine())

        val reachedBeforeHandoff = CountDownLatch(1)
        val releaseBeforeHandoff = CountDownLatch(1)
        val nowOffset = java.util.concurrent.atomic.AtomicLong(0L)
        val startDestroyed = sshd.destroyedCommands.get()
        val startClosed = sshd.channelsClosed.get()
        try {
            try {
                conn.openStreamBounded(
                    command = "echo-sibling",
                    timeoutMs = 150,
                    nanoClock = { System.nanoTime() + nowOffset.get() },
                    beforeHandoff = {
                        reachedBeforeHandoff.countDown()
                        // Expire deadline and wait until caller has abandoned before releasing worker!
                        nowOffset.addAndGet(TimeUnit.MILLISECONDS.toNanos(500))
                        releaseBeforeHandoff.await(5, TimeUnit.SECONDS)
                    },
                )
                fail("expected CommandTimeoutException when abandoned between EXEC and handoff")
            } catch (_: CommandTimeoutException) {
                // expected
            }
            assertTrue("worker executed real EXEC and paused before handoff", reachedBeforeHandoff.await(2, TimeUnit.SECONDS))
            releaseBeforeHandoff.countDown()

            // Abandoned channel MUST be closed asynchronously (ending its remote command!) while sibling stays alive!
            val closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while ((sshd.destroyedCommands.get() <= startDestroyed || sshd.channelsClosed.get() <= startClosed) && System.nanoTime() < closeDeadline) {
                Thread.yield()
            }
            assertTrue("abandoned channel closed", sshd.channelsClosed.get() > startClosed)
            assertTrue("abandoned remote command ended", sshd.destroyedCommands.get() > startDestroyed)

            sibling.stdin.write("sib-after\n".toByteArray())
            sibling.stdin.flush()
            assertEquals("echo:sib-after", sibOut.readLine())
        } finally {
            releaseBeforeHandoff.countDown()
        }
    }

    @Test fun pageLinkCloseDuringHeldUserAuthReturnsPromptlyAndExitsWorkerWhileServerGateHeld() {
        val sshd = FaultySshd().also { toClose += it }
        val authGate = CountDownLatch(1)
        sshd.holdNextAuth = authGate
        val createdSockets = CopyOnWriteArrayList<Socket>()
        val loginReturned = CountDownLatch(1)
        val link = PageLink(
            connect = {
                try {
                    HostConnection.openWithDialer(
                        host = "127.0.0.1",
                        port = sshd.server.port,
                        user = "me",
                        check = HostCheck.Pinned(sshd.hostKeyLine),
                        auth = HostConnection.Auth.Key(sshd.phoneKey),
                        resolve = { listOf(InetAddress.getByName("127.0.0.1")) },
                        socketFactory = { Socket().also { createdSockets += it } },
                    )
                } finally {
                    loginReturned.countDown()
                }
            },
            session = "page-sess",
            backoffMs = { 30 },
        )
        try {
            link.start()
            assertTrue("PageLink reached server USERAUTH", sshd.authEntered.await(5, TimeUnit.SECONDS))

            // Close on caller thread (as Compose disposal does on Main) while server USERAUTH gate is STILL held!
            val t0 = System.nanoTime()
            link.close()
            val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("PageLink.close() must not block on held USERAUTH, took ${closeMs}ms", closeMs < 500L)
            assertTrue("PageLink login worker exited while server gate STILL held", loginReturned.await(3, TimeUnit.SECONDS))
            assertTrue("pending PageLink socket closed immediately", createdSockets.isNotEmpty() && createdSockets.all { it.isClosed })
        } finally {
            authGate.countDown()
            link.close()
        }
    }

    @Test fun cancelHandleNeverInterruptsReusedWorkerAfterDnsResolves() {
        val sshd = FaultySshd().also { toClose += it }
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "reused-login-worker").apply { isDaemon = true } }
        toClose += AutoCloseable { worker.shutdownNow() }
        val handle = HostConnection.CancelHandle()

        // 1) Run a normal login on the worker thread using handle.
        val conn = worker.submit<HostConnection> {
            HostConnection.openWithDialer(
                host = "127.0.0.1",
                port = sshd.server.port,
                user = "me",
                check = HostCheck.Pinned(sshd.hostKeyLine),
                auth = HostConnection.Auth.Key(sshd.phoneKey),
                resolve = { listOf(InetAddress.getByName("127.0.0.1")) },
                cancelHandle = handle,
            )
        }.get(5, TimeUnit.SECONDS)
        toClose += conn

        // 2) Now reuse THAT EXACT worker thread for unrelated work and cancel the old handle!
        val unrelatedEntered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val wasInterrupted = AtomicBoolean(false)
        val future = worker.submit {
            unrelatedEntered.countDown()
            try {
                allowFinish.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                wasInterrupted.set(true)
            }
            if (Thread.currentThread().isInterrupted) wasInterrupted.set(true)
        }
        assertTrue("unrelated task entered reused worker", unrelatedEntered.await(2, TimeUnit.SECONDS))
        handle.cancel()
        allowFinish.countDown()
        future.get(3, TimeUnit.SECONDS)
        assertFalse("cancelling old handle must NEVER interrupt reused worker thread", wasInterrupted.get())
    }

    @Test fun cancelHandleAbortsHeldSingleAddressDialImmediately() {
        val dialEntered = CountDownLatch(1)
        val createdSocket = AtomicReference<Socket?>(null)
        val handle = HostConnection.CancelHandle()
        val dialDone = CountDownLatch(1)
        val errorRef = AtomicReference<Throwable?>(null)
        // Use a real local ServerSocket/Socket or a Socket whose connect waits until closed by cancel().
        val blocker = CountDownLatch(1)
        val t = thread(name = "single-addr-dial-test", isDaemon = true) {
            try {
                HostConnection.connectHappyEyeballs(
                    addresses = listOf(InetAddress.getByName("127.0.0.1")),
                    port = 1,
                    connectTimeoutMs = 10_000,
                    socketFactory = {
                        object : Socket() {
                            override fun close() {
                                super.close()
                                blocker.countDown()
                            }
                        }.also { createdSocket.set(it) }
                    },
                    dialAddress = { s, _, _, _ ->
                        dialEntered.countDown()
                        blocker.await(5, TimeUnit.SECONDS)
                        if (s.isClosed) throw java.net.SocketException("Socket closed")
                    },
                    cancel = handle,
                )
            } catch (t: Throwable) {
                errorRef.set(t)
            } finally {
                dialDone.countDown()
            }
        }
        try {
            assertTrue("single-address dial entered", dialEntered.await(2, TimeUnit.SECONDS))
            handle.cancel()
            assertTrue("single-address dial aborted promptly on cancel", dialDone.await(2, TimeUnit.SECONDS))
            assertTrue("single-address socket closed by CancelHandle", createdSocket.get()?.isClosed == true)
            assertTrue("aborted dial threw IOException", errorRef.get() is IOException)
        } finally {
            blocker.countDown()
            t.join(1_000)
        }
    }

    @Test fun hostWatchRetiresHeldProbeAuthOnCatalogReplacementSoCatalogBProbesAndAlerts() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val sshdForStuckProbeA = FaultySshd().also { toClose += it }
        val stuckAuthGate = CountDownLatch(1)
        sshdForStuckProbeA.holdNextAuth = stuckAuthGate
        val alerts = java.util.concurrent.LinkedBlockingQueue<dev.agdroid.core.AlertRules.Alert>()
        val probeDialCount = AtomicInteger()

        val stream = CatalogStream(
            connect = { HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone)) },
            backoffMs = { 30 },
        )
        val watch = HostWatch(
            connect = {
                if (probeDialCount.incrementAndGet() == 1) {
                    // Catalog A's away probe hangs in server USERAUTH!
                    HostConnection.open(
                        "127.0.0.1",
                        sshdForStuckProbeA.server.port,
                        "me",
                        HostCheck.Pinned(sshdForStuckProbeA.hostKeyLine),
                        HostConnection.Auth.Key(sshdForStuckProbeA.phoneKey),
                    )
                } else {
                    // Catalog B's away probe connects cleanly to FakeMac!
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                }
            },
            onAlert = { alerts += it },
            awayEveryMs = 40,
            acquire = { stream.also { it.start() } },
            release = { it.stop() },
        )
        toClose += AutoCloseable {
            stuckAuthGate.countDown()
            watch.stop()
        }
        watch.start()

        val stA = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.rows.isNotEmpty() }
            }
        }
        val s1 = stA.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>()[0].session
        val epochA = "D4A423C1-6A8D-4BE6-A6C1-D7B0ED2698C8.activity"
        mac.catalogOut!!("""{"frame":{"epoch":"$epochA","kind":"session.changed","rev":3,"session":{"id":"${s1.id}","name":"${s1.name}","primary":"${s1.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")

        // Wait for catalog A's away probe to park inside server USERAUTH!
        assertTrue("catalog A probe parked in server USERAUTH", sshdForStuckProbeA.authEntered.await(5, TimeUnit.SECONDS))

        // Drop catalog A and reconnect to catalog B while A's server auth gate stays HELD!
        mac.awayReply = "agdroid-away 1 0 none"
        mac.closeCatalog!!()
        val stB = runBlocking {
            withTimeout(5_000) {
                stream.state.first { it.status == CatalogStream.Status.Live && it.fresh && it.liveEpoch > stA.liveEpoch && it.rows.isNotEmpty() }
            }
        }
        val sB = stB.rows.filterIsInstance<dev.agdroid.core.SessionRow.Item>()[0].session
        mac.catalogOut!!("""{"frame":{"epoch":"$epochA","kind":"session.changed","rev":3,"session":{"id":"${sB.id}","name":"${sB.name}","primary":"${sB.primary}","lifecycle":"live","status":{"state":"blocked"}}},"kind":"catalog.window","window":"7AD05211-9E89-434B-BA33-41F431BE096D"}""")

        // Catalog B MUST probe and emit the blocked alert WHILE catalog A's server USERAUTH gate is STILL held!
        val alert = alerts.poll(5, TimeUnit.SECONDS)
        assertEquals("catalog B must probe and alert without waiting on held catalog A probe", sB.id, alert?.sessionId)
        assertEquals("catalog A server auth gate is still held", 1L, stuckAuthGate.count)
    }

    @Test fun runBoundedTimelyStdinWriteFailureSettlesImmediatelyWithoutWaitingForDeadlineOrSendingEof() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        val sibling = conn.open("echo-sibling").also { toClose += AutoCloseable { runCatching { it.close() } } }
        val sibOut = sibling.stdout.bufferedReader()
        sibling.stdin.write("before-fail\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:before-fail", sibOut.readLine())

        val channelClosed = CountDownLatch(1)
        val stdinClosed = AtomicBoolean(false)
        val stdoutGate = CountDownLatch(1)
        val ch = object : HostConnection.RunChannel {
            override fun exec(command: String) {}
            override val stdin: OutputStream = object : OutputStream() {
                override fun write(b: Int) { throw IOException("broken pipe") }
                override fun write(b: ByteArray, off: Int, len: Int) { throw IOException("broken pipe") }
                override fun close() { stdinClosed.set(true) }
            }
            // Remote stdout and exit stay blocked (waiting for stdin) unless channel is retired!
            override val stdout: InputStream = object : InputStream() {
                override fun read(): Int {
                    stdoutGate.await(5, TimeUnit.SECONDS)
                    return -1
                }
            }
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override val exitStatus: Int? = null
            override fun waitForExit(timeoutMs: Long): Boolean {
                stdoutGate.await(timeoutMs, TimeUnit.MILLISECONDS)
                return true
            }
            override fun close() {
                channelClosed.countDown()
                stdoutGate.countDown()
            }
        }

        val startNanos = System.nanoTime()
        try {
            HostConnection.runBounded(
                openChannel = { ch },
                command = "needs-stdin",
                stdin = "payload",
                timeoutMs = 5_000,
            )
            fail("expected timely ConnectionFailedException, not success")
        } catch (e: CommandTimeoutException) {
            fail("timely stdin failure must NOT surface as CommandTimeoutException: $e")
        } catch (_: ConnectionFailedException) {
            // expected
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertTrue("stdin failure must settle promptly well before 5s deadline, took ${elapsedMs}ms", elapsedMs < 1_500L)
        assertTrue("failed channel closed", channelClosed.await(2, TimeUnit.SECONDS))
        assertFalse("failed stdin must NOT emit wire EOF", stdinClosed.get())

        // Sibling channel on the same HostConnection stays completely intact!
        sibling.stdin.write("after-fail\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:after-fail", sibOut.readLine())
    }

    @Test fun openStreamBoundedStalledExecClosesChannelReleasesPermitAndPreservesSibling() {
        val sshd = FaultySshd().also { toClose += it }
        val conn = sshd.connect().also { toClose += it }
        val sibling = conn.open("echo-sibling").also { toClose += AutoCloseable { runCatching { it.close() } } }
        val sibOut = sibling.stdout.bufferedReader()
        sibling.stdin.write("sib-1\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:sib-1", sibOut.readLine())

        val startClosed = sshd.channelsClosed.get()
        sshd.holdExecReply = true
        val startNanos = System.nanoTime()
        try {
            conn.openStreamBounded("stalled-exec", timeoutMs = 150)
            fail("expected CommandTimeoutException when server withholds EXEC reply")
        } catch (_: CommandTimeoutException) {
            // expected
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertTrue("stalled EXEC must fail promptly near 150ms, took ${elapsedMs}ms", elapsedMs < 1_500L)
        assertTrue("server received stalled EXEC", sshd.execReceived.await(2, TimeUnit.SECONDS))

        // Channel MUST close immediately (waking sshlib's execCommand wait and freeing openPermit)!
        val closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (sshd.channelsClosed.get() <= startClosed && System.nanoTime() < closeDeadline) {
            Thread.yield()
        }
        assertTrue("stalled EXEC channel closed on timeout", sshd.channelsClosed.get() > startClosed)

        // Next channel opens cleanly (proving openPermit was released!) and sibling stays intact!
        val next = conn.open("echo-sibling", timeoutMs = 2_000).also { toClose += AutoCloseable { runCatching { it.close() } } }
        val nextOut = next.stdout.bufferedReader()
        next.stdin.write("recovered\n".toByteArray())
        next.stdin.flush()
        assertEquals("echo:recovered", nextOut.readLine())

        sibling.stdin.write("sib-2\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:sib-2", sibOut.readLine())
    }

    @Test fun runBoundedLateStdinFailureAfterDeadlineSettlesAsTimeout() {
        val nowNanos = java.util.concurrent.atomic.AtomicLong(10_000_000_000L)
        val stdoutGate = CountDownLatch(1)
        val ch = object : HostConnection.RunChannel {
            override fun exec(command: String) {}
            override val stdin: OutputStream = object : OutputStream() {
                override fun write(b: Int) {
                    nowNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(500))
                    throw IOException("late broken pipe")
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    nowNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(500))
                    throw IOException("late broken pipe")
                }
            }
            override val stdout: InputStream = object : InputStream() {
                override fun read(): Int {
                    stdoutGate.await(5, TimeUnit.SECONDS)
                    return -1
                }
            }
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override val exitStatus: Int? = null
            override fun waitForExit(timeoutMs: Long): Boolean = true
            override fun close() { stdoutGate.countDown() }
        }

        try {
            HostConnection.runBounded(
                openChannel = { ch },
                command = "late-stdin-fail",
                stdin = "payload",
                timeoutMs = 100,
                nanoClock = { nowNanos.get() },
                scheduleDeadline = { _, _ -> java.util.concurrent.CompletableFuture<Unit>() },
            )
            fail("expected CommandTimeoutException when stdin fails past deadline")
        } catch (_: CommandTimeoutException) {
            // expected: deadline wins atomically under settleLock
        } catch (e: Throwable) {
            fail("late stdin failure past deadline must settle as CommandTimeoutException, got $e")
        }
    }

    @Test fun panePagesParallelEnsureConnectionCoalescesOntoSingleHealthyLinkWithoutSeveringTunnel() {
        val sshd = FaultySshd().also { toClose += it }
        val dialCalls = AtomicInteger()
        val firstDialEntered = CountDownLatch(1)
        val releaseFirstDial = CountDownLatch(1)
        val pages = PanePages(
            connect = {
                val n = dialCalls.incrementAndGet()
                if (n == 1) {
                    firstDialEntered.countDown()
                    releaseFirstDial.await(5, TimeUnit.SECONDS)
                }
                sshd.connect()
            },
            send = {},
        )
        toClose += AutoCloseable {
            releaseFirstDial.countDown()
            pages.close()
        }

        val c1Ref = AtomicReference<HostConnection?>()
        val c2Ref = AtomicReference<HostConnection?>()
        val t1 = thread(name = "page-conn-1", isDaemon = true) { c1Ref.set(pages.ensureConnection()) }
        assertTrue("first dial entered", firstDialEntered.await(2, TimeUnit.SECONDS))
        val t2 = thread(name = "page-conn-2", isDaemon = true) { c2Ref.set(pages.ensureConnection()) }
        // Give t2 a moment to enter single-flight wait before releasing t1's dial.
        val waitDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150)
        while (t2.state != Thread.State.TIMED_WAITING && t2.state != Thread.State.BLOCKED && System.nanoTime() < waitDeadline) {
            Thread.yield()
        }
        releaseFirstDial.countDown()
        t1.join(5_000)
        t2.join(5_000)

        assertEquals("parallel ensureConnection calls must coalesce into 1 SSH dial", 1, dialCalls.get())
        assertTrue("both callers got the exact same healthy HostConnection", c1Ref.get() != null && c1Ref.get() === c2Ref.get())

        // Verify a channel opened on the shared connection stays completely intact!
        val ch = c1Ref.get()!!.open("echo-sibling").also { toClose += AutoCloseable { runCatching { it.close() } } }
        val out = ch.stdout.bufferedReader()
        ch.stdin.write("tunnel-ok\n".toByteArray())
        ch.stdin.flush()
        assertEquals("echo:tunnel-ok", out.readLine())
    }

    @Test fun presentStreamCloseCancelsHeldPageServeLoginImmediatelyWhileServerAuthGateHeld() {
        val mac = FakeMac().also { toClose += it }
        val phone = ecKeyPair().also { mac.allowed += ecOpenSsh(it) }
        val stuckSshd = FaultySshd().also { toClose += it }
        val authGate = CountDownLatch(1)
        stuckSshd.holdNextAuth = authGate
        val connectCalls = AtomicInteger()
        val pageSockets = CopyOnWriteArrayList<Socket>()
        val pageLoginExited = CountDownLatch(1)

        val stream = PresentStream(
            connect = {
                if (connectCalls.incrementAndGet() == 1) {
                    // Stream itself connects cleanly to FakeMac.
                    HostConnection.open("127.0.0.1", mac.port, "me", HostCheck.Pinned(mac.hostKeyLine), HostConnection.Auth.Key(phone))
                } else {
                    // Page-serve dial hangs in server USERAUTH on stuckSshd!
                    try {
                        HostConnection.openWithDialer(
                            host = "127.0.0.1",
                            port = stuckSshd.server.port,
                            user = "me",
                            check = HostCheck.Pinned(stuckSshd.hostKeyLine),
                            auth = HostConnection.Auth.Key(stuckSshd.phoneKey),
                            resolve = { listOf(InetAddress.getByName("127.0.0.1")) },
                            socketFactory = { Socket().also { pageSockets += it } },
                        )
                    } finally {
                        pageLoginExited.countDown()
                    }
                }
            },
            session = "sess-1",
            pane = "pane-1",
            backoffMs = { 30 },
        )
        try {
            stream.start()
            runBlocking { withTimeout(5_000) { stream.link.first { it == PresentStream.Link.LIVE } } }
            stream.setLeading(true)
            // Send a file page.request (usesChannel = true) so PanePages starts page-serve login and parks in USERAUTH!
            val pageId = "9BC1F12D-6865-4A48-9E7D-51A055FFBBC4"
            mac.presentOut!!("""{"gen":7,"kind":"page.request","rev":5,"page":{"page":"$pageId","offer":9,"token":"PT-STUCK","identity":"doc","javascript":false,"navigation":false,"browse":false,"persistent":false,"pane":"pane-1","source":{"file":{"path":"/tmp/doc.html"}}}}""")
            assertTrue("page-serve login parked in server USERAUTH", stuckSshd.authEntered.await(5, TimeUnit.SECONDS))

            // Pane exit calls stream.close() -> MUST cancel page-serve login and close its socket while server gate is STILL held!
            val t0 = System.nanoTime()
            stream.close()
            val closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            assertTrue("PresentStream.close() must return promptly, took ${closeMs}ms", closeMs < 500L)
            assertTrue("page-serve login exited while server gate STILL held", pageLoginExited.await(3, TimeUnit.SECONDS))
            assertTrue("page-serve socket closed immediately", pageSockets.isNotEmpty() && pageSockets.all { it.isClosed })
        } finally {
            authGate.countDown()
            stream.close()
        }
    }

    @Test fun panePagesEnsureConnectionDuringStalledExecNeverSeversHealthySharedLink() {
        val sshd = FaultySshd().also { toClose += it }
        val dialCalls = AtomicInteger()
        val pages = PanePages(
            connect = { dialCalls.incrementAndGet(); sshd.connect() },
            send = {},
        )
        toClose += AutoCloseable { pages.close() }

        val shared = pages.ensureConnection()
        val sibling = shared.open("echo-sibling").also { toClose += AutoCloseable { runCatching { it.close() } } }
        val sibOut = sibling.stdout.bufferedReader()
        sibling.stdin.write("before-stalled-exec\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:before-stalled-exec", sibOut.readLine())

        // Start a streaming open whose EXEC reply is withheld for 10s!
        sshd.holdExecReply = true
        val stalledThread = thread(name = "stalled-page-exec", isDaemon = true) {
            runCatching { shared.openStreamBounded("stalled-exec", timeoutMs = 10_000) }
        }
        assertTrue("server received stalled EXEC", sshd.execReceived.await(3, TimeUnit.SECONDS))

        // Parallel ensureConnection() AND parallel sibling channel open MUST succeed immediately on the SAME
        // healthy HostConnection (zero redial, zero severance of active tunnels)!
        val t0 = System.nanoTime()
        val reused = pages.ensureConnection()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("ensureConnection returned immediately, took ${elapsedMs}ms", elapsedMs < 500L)
        assertEquals("no redial triggered while EXEC is in flight", 1, dialCalls.get())
        assertTrue("returned exact same healthy HostConnection", reused === shared)

        // Even another channel open succeeds immediately because openPermit was released right after openSession()!
        val parallel = reused.open("echo-sibling", timeoutMs = 2_000).also { toClose += AutoCloseable { runCatching { it.close() } } }
        val parOut = parallel.stdout.bufferedReader()
        parallel.stdin.write("parallel-ok\n".toByteArray())
        parallel.stdin.flush()
        assertEquals("echo:parallel-ok", parOut.readLine())

        sibling.stdin.write("after-stalled-exec\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:after-stalled-exec", sibOut.readLine())

        stalledThread.interrupt()
        stalledThread.join(2_000)
    }

    @Test fun panePagesRefusedPageExecDoesNotSeverHealthySharedConnectionOrSiblingChannel() {
        val sshd = FaultySshd().also { toClose += it }
        val dialCalls = AtomicInteger()
        val pages = PanePages(
            connect = { dialCalls.incrementAndGet(); sshd.connect() },
            send = {},
        )
        toClose += AutoCloseable { pages.close() }

        val shared = pages.ensureConnection()
        val sibling = shared.open("echo-sibling").also { toClose += AutoCloseable { runCatching { it.close() } } }
        val sibOut = sibling.stdout.bufferedReader()
        sibling.stdin.write("before-refuse\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:before-refuse", sibOut.readLine())

        // Server sends real SSH_MSG_CHANNEL_FAILURE rejecting EXEC while keeping the SSH transport open:
        // sshlib throws IOException("The execute request failed."), shared.isClosed stays false, sibling stays alive!
        sshd.refuseNextExec = true
        val refusedPage = dev.agdroid.core.Presentation.Frame.PageRequest(
            gen = 1,
            rev = 1,
            pageId = "7BC1F12D-6865-4A48-9E7D-51A055FFBBC5",
            offer = 1,
            pane = "pane-1",
            page = dev.agdroid.core.PresentationPage(
                page = "7BC1F12D-6865-4A48-9E7D-51A055FFBBC5",
                token = "BAD-TOKEN",
                identity = "doc",
                source = dev.agdroid.core.PageSource.File("/tmp/doc.html", "/tmp"),
            ),
        )
        pages.request(refusedPage, leading = true, pane = "pane-1")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (pages.shown.value.isNotEmpty() && System.nanoTime() < deadline) Thread.yield()

        assertEquals("server sent actual SSH_MSG_CHANNEL_FAILURE EXEC refusal", 1, sshd.execRefusedCount.get())
        assertFalse("healthy SSH transport must remain open after real EXEC refusal", shared.isClosed)
        assertTrue("PanePages retains exact same healthy HostConnection", pages.ensureConnection() === shared)
        assertEquals("no unnecessary redial", 1, dialCalls.get())
        sibling.stdin.write("after-refuse\n".toByteArray())
        sibling.stdin.flush()
        assertEquals("echo:after-refuse", sibOut.readLine())
    }
}
