package dev.agdroid.ssh

import androidx.annotation.VisibleForTesting
import com.trilead.ssh2.ChannelCondition
import com.trilead.ssh2.Connection
import com.trilead.ssh2.ServerHostKeyVerifier
import com.trilead.ssh2.Session
import com.trilead.ssh2.auth.SignatureProxy
import dev.agdroid.R
import dev.agdroid.core.HasUiText
import dev.agdroid.core.Remote
import dev.agdroid.core.UiText
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPair
import java.util.Base64

/** Как проверять ключ мака при подключении. */
sealed interface HostCheck {
    /** Сопряжение: отпечаток предъявленного ключа должен быть среди отпечатков из QR. */
    data class Fingerprints(val allowed: List<String>) : HostCheck
    /** Обычный вход: ключ должен совпасть байт в байт с закреплённым (`"<type> <base64>"`). */
    data class Pinned(val openSshKey: String) : HostCheck
}

/** [presented] — отпечаток ключа, что показал хост сейчас (`SHA256:…`). */
class HostKeyMismatch(override val text: UiText, val presented: String = "") : IOException(text.toString()), HasUiText
class KeyRefused : IOException("phone key refused"), HasUiText { override val text = UiText.of(R.string.key_refused) }

/**
 * Одно ssh-соединение с маком; на каждую команду свой канал (docs/protocol/01 §1).
 * Ключ предлагается ровно один раз и только publickey: повторные отказы OpenSSH наказывает блокировкой.
 */
class HostConnection private constructor(
    private val conn: Connection?,
    val hostKey: String,
    private val transport: Transport?,
) : AutoCloseable {

    /** Канал потоковой команды (`catalog subscribe`, `zmx attach`, `zmx present`). */
    interface Channel : AutoCloseable {
        val stdin: OutputStream
        val stdout: InputStream
        val stderr: InputStream
        val exitStatus: Int? get() = null
        fun waitForExit(timeoutMs: Long) {}
        fun resizePTY(cols: Int, rows: Int) {}
        override fun close()
    }

    /** Подменяемый транспорт для детерминированных инструментальных тестов без sshd. */
    interface Transport : AutoCloseable {
        fun run(command: String, stdin: String?, timeoutMs: Long): Result
        fun openChannel(command: String, pty: Pty?): Channel
    }

    @VisibleForTesting
    internal constructor(hostKey: String, transport: Transport) : this(null, hostKey, transport)

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000

        fun open(host: String, port: Int, user: String, check: HostCheck, auth: Auth): HostConnection {
            val conn = Connection(host, port)
            var presented = ""
            var mismatch: String? = null
            var presentedPrint = ""
            try {
                conn.connect(ServerHostKeyVerifier { _, _, algorithm, key ->
                    presented = algorithm + " " + Base64.getEncoder().encodeToString(key)
                    val ok = when (check) {
                        is HostCheck.Fingerprints -> Remote.fingerprint(key) in check.allowed
                        is HostCheck.Pinned -> presented == check.openSshKey
                    }
                    if (!ok) { mismatch = "$algorithm ${Remote.fingerprint(key)}"; presentedPrint = Remote.fingerprint(key) }
                    ok
                }, CONNECT_TIMEOUT_MS, CONNECT_TIMEOUT_MS)
            } catch (e: IOException) {
                conn.close()
                // при сопряжении чужой ключ чаще всего значит, что по адресу ответил другой ssh-сервер (iOS #1423)
                mismatch?.let {
                    throw HostKeyMismatch(if (check is HostCheck.Fingerprints) UiText.of(R.string.pair_other_server, host, port.toString(), it)
                        else UiText.of(R.string.host_key_mismatch, it), presentedPrint)
                }
                throw e
            }
            val ok = try {
                when (auth) {
                    is Auth.Signer -> conn.authenticateWithPublicKey(user, auth.proxy)
                    is Auth.Key -> conn.authenticateWithPublicKey(user, auth.keyPair)
                }
            } catch (e: Exception) {
                conn.close()
                // sshlib заворачивает ошибку подписи: без подтверждения личности — его текст, а не «auth failed»
                generateSequence<Throwable>(e) { it.cause }.filterIsInstance<PresenceNeeded>().firstOrNull()?.let { throw it }
                throw e
            }
            if (!ok) { conn.close(); throw KeyRefused() }
            return HostConnection(conn, presented, null)
        }
    }

    sealed interface Auth {
        /** Ключ, который нельзя достать (Keystore): подписывает сам. */
        class Signer(val proxy: SignatureProxy) : Auth
        /** Обычная пара ключей: одноразовый ключ сопряжения, ключи в тестах. */
        class Key(val keyPair: KeyPair) : Auth
    }

    class Result(val status: Int?, val stdout: String, val stderr: String)

    /** Ошибка открытия канала до отправки команды на хост: хост точно её не получил. */
    class NotSentException(cause: Throwable) : IOException(cause.message, cause)

    /** Разовая команда без pty. stdin, если задан, отправляется целиком и закрывается (EOF). */
    fun run(command: String, stdin: String? = null, timeoutMs: Long = 15_000): Result {
        transport?.let { return it.run(command, stdin, timeoutMs) }
        val s = try {
            conn!!.openSession()
        } catch (e: Exception) {
            throw NotSentException(e)
        }
        try {
            try {
                s.execCommand(wire(command))
            } catch (e: Exception) {
                // когда данные команды передаются через stdin, сбой execCommand до записи stdin означает «не отправлено»
                if (stdin != null) throw NotSentException(e) else throw e
            }
            if (stdin != null) s.stdin.use { it.write(stdin.toByteArray()) } else s.stdin.close()
            val out = s.stdout.readBytes().toString(Charsets.UTF_8)
            val err = s.stderr.readBytes().toString(Charsets.UTF_8)
            s.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs)
            return Result(s.exitStatus, out, err)
        } finally { s.close() }
    }

    /** Канал для потоков (каталог, события сессии) и для redeem с построчным ответом. */
    fun open(command: String, pty: Pty? = null): Session {
        val s = conn!!.openSession()
        if (pty != null) s.requestPTY("xterm-256color", pty.cols, pty.rows, 0, 0, null)
        s.execCommand(wire(command))
        return s
    }

    /** Абстрактный потоковый канал: поверх SSH `Session` в продакшне или тестового [Transport]. */
    fun openChannel(command: String, pty: Pty? = null): Channel {
        transport?.let { return it.openChannel(command, pty) }
        val s = open(command, pty)
        return object : Channel {
            override val stdin: OutputStream get() = s.stdin
            override val stdout: InputStream get() = s.stdout
            override val stderr: InputStream get() = s.stderr
            override val exitStatus: Int? get() = s.exitStatus
            override fun waitForExit(timeoutMs: Long) { s.waitForCondition(ChannelCondition.EXIT_STATUS, timeoutMs) }
            override fun resizePTY(cols: Int, rows: Int) { s.resizePTY(cols, rows, 0, 0) }
            override fun close() = s.close()
        }
    }

    data class Pty(val cols: Int, val rows: Int)

    /**
     * sshlib кодирует команду exec в ISO-8859-1, и кириллица в имени сессии или папки доходила до мака вопросами.
     * Отдаём ей байты UTF-8 по одному на символ: ISO-8859-1 переводит их обратно без потерь.
     */
    private fun wire(command: String) = String(command.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)

    /** Канал `direct-tcpip` к [host]:[port] на стороне мака (проброс dev-сервера, 04 §6). */
    fun tunnel(host: String, port: Int): PhoneForward.Tunnel {
        val f = conn!!.createLocalStreamForwarder(host, port)
        return object : PhoneForward.Tunnel {
            override val input = f.inputStream
            override val output = f.outputStream
            override fun close() { runCatching { f.close() } }
        }
    }

    override fun close() {
        transport?.close() ?: conn?.close()
    }
}
