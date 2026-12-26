package dev.agdroid.hosts

import dev.agdroid.core.HasUiText
import dev.agdroid.core.UiText
import dev.agdroid.R
import com.google.crypto.tink.subtle.Ed25519Sign
import com.trilead.ssh2.ChannelCondition
import com.trilead.ssh2.crypto.keys.Ed25519PrivateKey
import com.trilead.ssh2.crypto.keys.Ed25519PublicKey
import dev.agdroid.core.PairingCode
import dev.agdroid.core.Remote
import dev.agdroid.ssh.CatalogStream
import dev.agdroid.ssh.DeviceKey
import dev.agdroid.ssh.HostCheck
import dev.agdroid.ssh.HostConnection
import dev.agdroid.ssh.HostKeyMismatch
import dev.agdroid.ssh.KeyRefused
import dev.agdroid.ssh.PresenceNeeded
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.security.KeyPair
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

/**
 * Сопряжение по коду agterm (docs/protocol/03 §1.6):
 * 1) вход одноразовым ed25519-ключом из кода, ключ мака сверяется с отпечатками из кода;
 * 2) forced command `agtermctl phone redeem` получает наш P-256 ключ и имя телефона;
 * 3) вход уже своим ключом с закреплением ключа мака, `version --json` для вида хоста.
 */
/** Ключ телефона для сопряжения: строка публичного ключа для redeem и способ входа им. */
interface PhoneKey {
    /** [fresh] — ключом не сопряжён ни один хост: сделать новый вместо прежнего. */
    fun prepare(fresh: Boolean) {}
    /** Готов ли ключ подписывать; просит подтвердить личность, отказ — исключение. */
    fun unlock() {}
    fun publicLine(comment: String): String
    fun auth(): HostConnection.Auth
}

object KeystorePhoneKey : PhoneKey {
    override fun prepare(fresh: Boolean) { if (fresh) DeviceKey.renew() else DeviceKey.ensure() }
    override fun unlock() = DeviceKey.unlock()
    override fun publicLine(comment: String) = DeviceKey.openSshLine(comment)
    override fun auth() = DeviceKey.auth(presence = true)
}

/** Порядок шагов и исходы — как у iPhone (ios/App/Hosts/Pairing.swift). Один объект — одна попытка. */
class Pairer(
    private val store: HostRegistry,
    private val deviceName: String,
    private val key: PhoneKey = KeystorePhoneKey,
    private val last: Last = Last(),
    /** Срок обычного ответа мака и срок, за который на маке подтверждают телефон. */
    private val answerMs: Long = 15_000,
    private val confirmMs: Long = 150_000,
) {
    /** Прошлая попытка. Мак мог успеть принять ключ, поэтому повтор того же кода идёт с тем же ключом и к тому же маку. */
    class Last {
        internal var code: PairingCode? = null
        internal var hostKey: String? = null
    }

    sealed interface Step {
        data object Connecting : Step
        data class Confirm(val digits: String) : Step
        data object Finishing : Step
    }

    class Failed(override val text: UiText) : Exception(text.toString()), HasUiText

    /** Чем кончился вход по коду. Наверняка известны только отказ и отклонение: после потерянного ответа решает вход своим ключом. */
    private sealed interface Redeem {
        data class Refused(val why: String) : Redeem
        data object Landed : Redeem
        data object Unconfirmed : Redeem
    }

    @Volatile private var conn: HostConnection? = null
    @Volatile var cancelled = false
        private set
    private var phoneId: String? = null

    /** Экран закрыли: хост, ещё не принявший ключ телефона, не сохраняется. */
    fun cancel() {
        cancelled = true
        thread(name = "pair-cancel", isDaemon = true) { runCatching { conn?.close() } }
    }

    private fun checkCancelled() { if (cancelled) throw CancellationException() }

    private fun dial(code: PairingCode, auth: HostConnection.Auth): HostConnection {
        checkCancelled()
        val check = last.hostKey?.let { HostCheck.Pinned(it) } ?: HostCheck.Fingerprints(code.fingerprints)
        val c = HostConnection.open(code.host, code.port, code.user, check, auth)
        conn = c
        if (cancelled) { c.close(); checkCancelled() }
        return c
    }

    fun pair(code: PairingCode, onStep: (Step) -> Unit): Host {
        // хост, сопряжённый прежним ключом без подтверждения личности, сопрягают заново поверх: запись заменится
        val previous = store.find(code.host, code.port, code.user)
        previous?.takeIf { it.presence }?.let { throw Failed(UiText.of(R.string.pair_already, it.name)) }
        val again = last.code == code
        key.prepare(fresh = !again && store.all().none { it.presence })
        if (!again) last.hostKey = null
        last.code = code
        // код одноразовый: отказ от отпечатка не должен его потратить
        try { key.unlock() } catch (e: PresenceNeeded) { if (e.invalidated) last.code = null; throw e }
        onStep(Step.Connecting)

        val redeem = redeem(code, onStep)
        onStep(Step.Finishing)
        val own = try { dial(code, key.auth()) } catch (e: KeyRefused) {
            throw when (redeem) {
                is Redeem.Refused -> Failed(if (redeem.why.isNotEmpty()) UiText.of(R.string.pair_refused, redeem.why) else UiText.of(R.string.pair_code_spent))
                Redeem.Unconfirmed -> Failed(UiText.of(R.string.pair_no_answer))
                Redeem.Landed -> e
            }
        }
        return own.use { c ->
            // ключ принят — хост сопряжён, даже если дальше связь пропадёт: код уже потрачен
            val host = Host(
                // имя, данное хосту в приложении, переживает сопряжение заново
                name = previous?.name ?: Host.nameAt(code.host),
                address = code.host, port = code.port, user = code.user,
                hostKey = c.hostKey, kind = "unknown", phoneId = phoneId, presence = true,
            )
            store.save(host)
            val kind = runCatching { c.run(Remote.agtermctl("version --json"), timeoutMs = answerMs) }.getOrNull()
                ?.let { CatalogStream.probeVersion(it.status, it.stdout) }
            val known = host.copy(kind = when (kind) {
                CatalogStream.VersionProbe.Server -> "server"
                CatalogStream.VersionProbe.Mac -> "mac"
                else -> return host
            })
            // пока спрашивали, хост могли удалить или переименовать
            if (host in store.all()) store.save(known)
            known
        }
    }

    private fun redeem(code: PairingCode, onStep: (Step) -> Unit): Redeem {
        val invite = KeyPair(
            Ed25519PublicKey(Ed25519Sign.KeyPair.newKeyPairFromSeed(code.inviteSeed).publicKey),
            Ed25519PrivateKey(code.inviteSeed),
        )
        val c = try { dial(code, HostConnection.Auth.Key(invite)) } catch (e: KeyRefused) {
            return Redeem.Refused("")
        } catch (e: java.io.IOException) {
            // при MaxAuthTries 1 мак рвёт связь на отказе по потраченному коду
            if (last.hostKey == null || e is HostKeyMismatch) throw e
            return Redeem.Refused("")
        }
        last.hostKey = c.hostKey
        var digits: String? = null
        var declined = false
        var status: Int? = null
        var err = ""
        val timer = Timer("pair-deadline", true)
        fun closeAfter(ms: Long, still: () -> Boolean) = timer.schedule(object : TimerTask() { override fun run() { if (still()) c.close() } }, ms)
        closeAfter(answerMs) { !code.confirm || digits == null }
        closeAfter(confirmMs) { true }
        try {
            val request = buildJsonObject {
                put("key", key.publicLine(deviceName.replace(' ', '-')))
                put("name", deviceName)
            }.toString()
            // Команду подменяет forced command приглашения; строка нужна только для протокола.
            val s = c.open(Remote.agtermctl("phone redeem"))
            s.stdin.use { it.write(request.toByteArray()) }
            s.stdout.bufferedReader().forEachLine { line ->
                val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@forEachLine
                obj["confirm"]?.jsonPrimitive?.content?.let { digits = it; if (!cancelled) onStep(Step.Confirm(it)) }
                if (obj["confirmed"]?.jsonPrimitive?.booleanOrNull == false) declined = true
                (obj["phone"] as? JsonObject)?.get("id")?.jsonPrimitive?.content?.let { phoneId = it }
            }
            s.waitForCondition(ChannelCondition.EXIT_STATUS, 5_000)
            status = s.exitStatus
            err = s.stderr.readBytes().toString(Charsets.UTF_8).trim()
        } catch (_: java.io.IOException) {
            // ответ потерян, а не отказ
        } finally { timer.cancel(); c.close() }
        checkCancelled()
        return when {
            declined -> throw Failed(UiText.of(R.string.pair_declined))
            status == 0 -> Redeem.Landed
            status == null || digits != null -> if (code.confirm) Redeem.Unconfirmed else Redeem.Landed
            else -> Redeem.Refused(err)
        }
    }
}

/** Имя телефона на хосте, как его чистит agterm (agtermCore `AuthorizedPhones.cleanName`): без пробелов, кавычек и управляющих, до 64 символов. */
fun cleanPhoneName(name: String): String =
    name.filter { !it.isISOControl() && !it.isWhitespace() && it !in "\"'`‘’“”" }.take(64)
