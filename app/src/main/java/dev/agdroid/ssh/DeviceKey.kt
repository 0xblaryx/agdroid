package dev.agdroid.ssh

import android.os.Build
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import dev.agdroid.R
import dev.agdroid.core.HasUiText
import dev.agdroid.core.UiText
import dev.agdroid.hosts.Host
import android.security.keystore.KeyProperties
import android.util.Base64
import com.trilead.ssh2.auth.SignatureProxy
import com.trilead.ssh2.signature.ECDSASHA2Verify.ECDSASHA2NISTP256Verify
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec

/**
 * Ключ устройства: EC P-256 в Android Keystore, приватная часть не покидает хранилище.
 * Хост agterm принимает для телефона только `ecdsa-sha2-nistp256`.
 *
 * Как на iPhone (ios/App/Keys/DeviceKey.swift, `.userPresence`): ключ подписывает только в течение 5 минут после
 * отпечатка, PIN или разблокировки экрана; запрос показывает [gate], и из приложения он нужен, даже если экран
 * только что разблокировали ([PresenceGate.fresh]). kSecAttrAccessibleWhenUnlocked iPhone здесь
 * не повторяем: setUnlockedDeviceRequired на телефоне Honor не давал ключу подписать и на разблокированном экране
 * (keystore2 «super decryption key is not in memory»), и подтверждение этого не снимало.
 * Хосты, сопряжённые до этого, входят прежним ключом без условия ([Host.presence] false), пока их не сопрягут заново.
 */
object DeviceKey {
    private const val LEGACY = "agdroid-device"
    private const val ALIAS = "agdroid-device-presence"
    private const val PROVIDER = "AndroidKeyStore"
    private const val GRANT_SECONDS = 300

    val gate = PresenceGate()

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    fun exists(): Boolean = exists(ALIAS)

    internal fun exists(alias: String): Boolean = keyStore().containsAlias(alias)

    /** Новый ключ вместо прежнего: сопряжение, когда этим ключом не сопряжён ни один хост. */
    fun renew(): String = renew(ALIAS)

    internal fun renew(alias: String): String {
        runCatching { keyStore().deleteEntry(alias) }
        return ensure(alias)
    }

    /** Создаёт ключ, если его ещё нет. Без блокировки экрана Android такой ключ не создаёт: [NoScreenLock]. */
    fun ensure(): String = ensure(ALIAS)

    internal fun ensure(alias: String): String = if (exists(alias)) "есть" else generate(alias)

    internal fun delete(alias: String) { runCatching { keyStore().deleteEntry(alias) } }

    /** Создаёт ключ под [alias]; отдельное имя нужно тестам на устройстве, чтобы не тронуть ключ сопряжения. */
    internal fun generate(alias: String): String {
        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setIsStrongBoxBacked(strongBox)
            .setUserAuthenticationRequired(true)
            // новый отпечаток в настройках не отменяет ключ: подтверждает и PIN, как passcode на iPhone
            .setInvalidatedByBiometricEnrollment(false)
            .apply {
                if (Build.VERSION.SDK_INT >= 30) setUserAuthenticationParameters(GRANT_SECONDS, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                else @Suppress("DEPRECATION") setUserAuthenticationValidityDurationSeconds(GRANT_SECONDS)
            }
            .build()
        val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        return try {
            gen.initialize(spec(strongBox = true)); gen.generateKeyPair(); "создан в StrongBox"
        } catch (e: Exception) {
            try {
                gen.initialize(spec(strongBox = false)); gen.generateKeyPair(); "создан в TEE (StrongBox недоступен: ${e.javaClass.simpleName})"
            } catch (e: Exception) { throw NoScreenLock(e) }
        }
    }

    private fun publicKey(alias: String): PublicKey = keyStore().getCertificate(alias).publicKey

    private fun privateKey(alias: String): PrivateKey = keyStore().getKey(alias, null) as PrivateKey

    /** Строка для authorized_keys: `ecdsa-sha2-nistp256 <base64> <comment>`. */
    fun openSshLine(comment: String): String = openSshLine(comment, ALIAS)

    internal fun openSshLine(comment: String, alias: String): String {
        val blob = ECDSASHA2NISTP256Verify.get().encodePublicKey(publicKey(alias))
        return "ecdsa-sha2-nistp256 " + Base64.encodeToString(blob, Base64.NO_WRAP) + " " + comment
    }

    /**
     * Пробная подпись ключом до траты одноразового кода сопряжения (iOS `Pairing.start` -> `keys.signingKey()`):
     * требует активного переднего плана (установленного `gate.hasAsker()`), подтверждает биометрией и проверяет,
     * что Keystore действительно подписывает этим ключом.
     */
    fun verifySigning(abort: AbortHandle? = null) = verifySigning(ALIAS, gate, abort)

    internal fun verifySigning(alias: String, gate: PresenceGate = this.gate, abort: AbortHandle? = null) {
        signWithPresence(alias, gate, "agdroid-pairing-probe".toByteArray(), requireForeground = true, interactive = true, abort = abort)
    }

    /** Вход ключом, которым сопряжён [host]. */
    fun auth(host: Host) = auth(host.presence)

    /** Подпись для SSH: sshlib упакует подпись Keystore в формат `ecdsa-sha2-nistp256`. */
    fun auth(presence: Boolean = true) = HostConnection.Auth.Signer(signatureProxy(presence))

    internal fun auth(alias: String, gate: PresenceGate = this.gate) =
        HostConnection.Auth.Signer(signatureProxy(presence = true, alias = alias, gate = gate, interactive = true))

    /**
     * Неинтерактивная подпись для ограниченного по времени 10-секундного входа своим ключом при сопряжении:
     * никогда не открывает системный PIN-диалог внутри сетевого бюджета — при истёкшем окне или отказе Keystore
     * бросает [PresenceNeeded], чтобы сопряжение вернулось к preflight вне сетевого дедлайна.
     */
    fun authNonInteractive() = authNonInteractive(ALIAS, gate)

    internal fun authNonInteractive(alias: String, gate: PresenceGate = this.gate) =
        HostConnection.Auth.Signer(signatureProxy(presence = true, alias = alias, gate = gate, interactive = false))

    private fun signatureProxy(
        presence: Boolean,
        alias: String = if (presence) ALIAS else LEGACY,
        gate: PresenceGate = this.gate,
        interactive: Boolean = true,
    ): SignatureProxy {
        return object : SignatureProxy(publicKey(alias)) {
            override fun sign(message: ByteArray, hashAlgorithm: String): ByteArray {
                if (!presence) return ECDSASHA2NISTP256Verify.get().generateSignature(message, privateKey(alias), null)
                return signWithPresence(alias, gate, message, requireForeground = !interactive, interactive = interactive, abort = null)
            }
        }
    }

    private fun signWithPresence(
        alias: String,
        gate: PresenceGate,
        message: ByteArray,
        requireForeground: Boolean,
        interactive: Boolean,
        abort: AbortHandle?,
    ): ByteArray = signWithPresence(
        gate = gate,
        requireForeground = requireForeground,
        interactive = interactive,
        abort = abort,
        isMainThread = { Looper.myLooper() == Looper.getMainLooper() },
        once = { ECDSASHA2NISTP256Verify.get().generateSignature(message, privateKey(alias), null) },
    )

    @androidx.annotation.VisibleForTesting
    internal fun signWithPresence(
        gate: PresenceGate,
        requireForeground: Boolean,
        interactive: Boolean,
        abort: AbortHandle?,
        isMainThread: () -> Boolean,
        once: () -> ByteArray,
    ): ByteArray {
        // подключение из приложения (окно спросить есть) — как на iPhone, своё подтверждение раз в 5 минут,
        // разблокировка экрана не в счёт; фоновое наблюдение за уведомлениями спросить не может и идёт по Keystore.
        // При сопряжении (requireForeground = true) передний план обязателен всегда, даже при свежем окне.
        if (requireForeground && !gate.hasAsker()) throw PresenceNeeded()
        if (!gate.fresh()) {
            if (!interactive) throw PresenceNeeded()
            if (requireForeground) {
                if (isMainThread() || !gate.await(abort)) throw PresenceNeeded()
            } else if (gate.hasAsker()) {
                if (isMainThread() || !gate.await(abort)) throw PresenceNeeded()
            }
        }
        val observedGen = gate.grantGeneration()
        return try { once() } catch (e: Exception) {
            when {
                e.caused<KeyPermanentlyInvalidatedException>() -> throw PresenceNeeded(invalidated = true)
                // экран заблокирован: Keystore отвечает «device locked», спросить сейчас всё равно негде
                e.caused<UserNotAuthenticatedException>() || e.caused<android.security.KeyStoreException>() -> {
                    if (!interactive) {
                        // сбрасываем только тот грант, с которым шла эта подпись: более свежий грант B не трогаем
                        gate.expireGrant(observedGen)
                        throw PresenceNeeded()
                    }
                    // главный поток ответа не дождётся: окно показывает он же
                    if (isMainThread() || !gate.await(abort)) throw PresenceNeeded()
                    val retryGen = gate.grantGeneration()
                    try { once() } catch (e: Exception) {
                        // подтвердили, а Keystore всё равно не подписывает: приглушаем только своё поколение гранта
                        if (e.caused<UserNotAuthenticatedException>() || e.caused<android.security.KeyStoreException>()) {
                            gate.quiet(retryGen)
                            throw PresenceNeeded(refused = true)
                        } else throw e
                    }
                }
                else -> throw e
            }
        }
    }

    private inline fun <reified T : Throwable> Throwable.caused(): Boolean = generateSequence(this) { it.cause }.any { it is T }

    /** Прежний ключ не нужен, когда им не сопряжён ни один хост. */
    fun dropLegacyUnless(hosts: List<Host>) {
        if (hosts.none { !it.presence }) runCatching { keyStore().deleteEntry(LEGACY) }
    }
}

/** Android не создаёт ключ с подтверждением личности без блокировки экрана. */
class NoScreenLock(cause: Throwable) : Exception(cause), HasUiText {
    override val text: UiText get() = UiText.of(R.string.presence_no_lock)
}
