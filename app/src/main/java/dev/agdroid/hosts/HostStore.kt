package dev.agdroid.hosts

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/** Мак, с которым телефон сопряжён. `hostKey` — закреплённый ключ мака в форме `"<type> <base64>"`. */
@Serializable
data class Host(
    val name: String,
    val address: String,
    val port: Int,
    val user: String,
    val hostKey: String,
    val kind: String,
    val phoneId: String? = null,
    /** Сопряжён ключом с подтверждением личности ([dev.agdroid.ssh.DeviceKey]); false — прежним, до него. */
    val presence: Boolean = false,
    /** Идентификатор сохранённой записи (как `Host.id` в iOS): различает пере-сопряжение с тем же пином. */
    val recordId: String? = null,
) {
    /** Ключ общего потока каталога ([dev.agdroid.ssh.CatalogHub]): адрес, пиннинг и ключ телефона. */
    val streamKey get() = "$user@$address:$port#$hostKey" + if (presence) "#presence" else ""

    companion object {
        /** Имя, пока человек не дал своё (iOS `Host.name(at:)`): начало имени в сети, а у IP-адреса — он целиком. */
        fun nameAt(address: String): String =
            if (':' in address || address.none { it.isLetter() }) address else address.substringBefore('.').ifEmpty { address }
    }
}

/** Итог атомарной фиксации сопряжённого хоста в [HostRegistry]. */
sealed interface CommitResult {
    data class Saved(val host: Host) : CommitResult
    data class Duplicate(val existingName: String) : CommitResult
    /** Запись отменена проверкой допуска внутри [build] (например, пользователь нажал Назад). */
    data object Aborted : CommitResult
}

/** Хранилище маков; в тестах подменяется памятью. */
interface HostRegistry {
    fun all(): List<Host>
    fun find(address: String, port: Int, user: String) =
        all().firstOrNull { it.address.equals(address, ignoreCase = true) && it.port == port && it.user == user }
    fun save(host: Host)
    /** [notify] false откладывает запуск фоновой службы до [sync], чтобы она не звонила параллельно с сопряжением. */
    fun save(host: Host, notify: Boolean) = save(host)
    /**
     * Атомарно читает текущую запись и фиксирует сопряжённый хост под одной блокировкой хранилища.
     * Возврат `null` из [build] отменяет запись без изменения хранилища ([CommitResult.Aborted]).
     */
    fun commitPaired(
        address: String,
        port: Int,
        user: String,
        notify: Boolean = false,
        build: (existing: Host?) -> Host?,
    ): CommitResult {
        val existing = find(address, port, user)
        if (existing?.presence == true) return CommitResult.Duplicate(existing.name)
        val host = build(existing) ?: return CommitResult.Aborted
        save(host, notify)
        return CommitResult.Saved(host)
    }
    /**
     * Обновляет хост, только если он всё ещё в списке с тем же [hostKey] и (при [strictRecordId] или заданном [recordId])
     * тем же [recordId]; возврат `null` из [transform] отменяет запись без изменений.
     */
    fun updateIfPresent(
        address: String,
        port: Int,
        user: String,
        hostKey: String,
        notify: Boolean = true,
        recordId: String? = null,
        strictRecordId: Boolean = false,
        transform: (Host) -> Host?,
    ): Host? {
        val current = find(address, port, user)?.takeIf {
            it.hostKey == hostKey && (if (strictRecordId) it.recordId == recordId else (recordId == null || it.recordId == recordId))
        } ?: return null
        val updated = transform(current) ?: return null
        save(updated, notify)
        return updated
    }
    /** Находит запись, совпадающую по адресу, [hostKey] и точному [Host.recordId] (без подстановки null-wildcard). */
    fun findMatching(host: Host): Host? = find(host.address, host.port, host.user)?.takeIf {
        it.hostKey == host.hostKey && it.recordId == host.recordId
    }
    /** Атомарно переименовывает актуальную запись хоста, сохраняя её presence/phoneId/hostKey/kind. */
    fun rename(address: String, port: Int, user: String, newName: String): Host? {
        val current = find(address, port, user) ?: return null
        val updated = current.copy(name = newName)
        save(updated, notify = true)
        return updated
    }
    /** Переименовывает строго ту же сохранённую запись [target] (совпадение [Host.hostKey] и точного [Host.recordId]). */
    fun rename(target: Host, newName: String): Host? =
        updateIfPresent(
            target.address, target.port, target.user, target.hostKey,
            notify = true,
            recordId = target.recordId,
            strictRecordId = true,
        ) {
            it.copy(name = newName)
        }
    /** Сообщает фоновой службе об изменениях списка после закрытия канала сопряжения. */
    fun sync() {}
    /** Повторяет отложенный [sync], если предыдущий запуск фоновой службы был отклонён в фоне. */
    fun flushPendingSync() {}
    fun remove(host: Host)
}

class HostStore(
    private val context: Context,
    prefsName: String = "hosts",
    private val onSync: () -> Unit = { dev.agdroid.service.WatchService.sync(context) },
) : HostRegistry {
    private val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    // общая блокировка на файл настроек, чтобы разные экземпляры HostStore (два Activity, служба) не гонялись
    private val lock = lockFor(prefsName)
    private val syncState = syncStateFor(prefsName)

    private class SyncState(var seq: Long = 0L, var pending: Boolean = false)

    companion object {
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
        private val syncStates = java.util.concurrent.ConcurrentHashMap<String, SyncState>()
        internal fun lockFor(prefsName: String): Any = locks.computeIfAbsent(prefsName) { Any() }
        private fun syncStateFor(prefsName: String): SyncState = syncStates.computeIfAbsent(prefsName) { SyncState() }
    }

    private fun readLocked(): List<Host> =
        prefs.getString("hosts", null)?.let { json.decodeFromString<List<Host>>(it) } ?: emptyList()

    override fun all(): List<Host> = synchronized(lock) { readLocked() }

    override fun save(host: Host) = save(host, notify = true)

    override fun save(host: Host, notify: Boolean) {
        synchronized(lock) {
            // тот же хост остаётся на своём месте в списке (переименование), новый — в конец
            val all = readLocked()
            val at = all.indexOfFirst { it.address.equals(host.address, true) && it.port == host.port && it.user == host.user }
            val next = if (at < 0) all + host else all.toMutableList().also { it[at] = host }
            prefs.edit().putString("hosts", json.encodeToString(next)).apply()
        }
        if (notify) sync()
    }

    override fun commitPaired(
        address: String,
        port: Int,
        user: String,
        notify: Boolean,
        build: (existing: Host?) -> Host?,
    ): CommitResult {
        val result = synchronized(lock) {
            val all = readLocked()
            val at = all.indexOfFirst { it.address.equals(address, true) && it.port == port && it.user == user }
            val existing = all.getOrNull(at)
            if (existing?.presence == true) return@synchronized CommitResult.Duplicate(existing.name)
            val built = build(existing) ?: return@synchronized CommitResult.Aborted
            // новая запись (или смена пина) всегда получает непустой recordId, чтобы старая запись с recordId=null
            // не могла совпасть с заменой; in-place обновление legacy-записи с тем же пином сохраняет её recordId
            val host = if (built.recordId != null || (existing != null && !existing.presence && existing.hostKey == built.hostKey)) {
                built
            } else {
                built.copy(recordId = UUID.randomUUID().toString())
            }
            val next = if (at < 0) all + host else all.toMutableList().also { it[at] = host }
            prefs.edit().putString("hosts", json.encodeToString(next)).apply()
            CommitResult.Saved(host)
        }
        if (result is CommitResult.Saved && notify) sync()
        return result
    }

    override fun updateIfPresent(
        address: String,
        port: Int,
        user: String,
        hostKey: String,
        notify: Boolean,
        recordId: String?,
        strictRecordId: Boolean,
        transform: (Host) -> Host?,
    ): Host? {
        val updated = synchronized(lock) {
            val all = readLocked()
            val at = all.indexOfFirst {
                it.address.equals(address, true) && it.port == port && it.user == user &&
                    it.hostKey == hostKey &&
                    (if (strictRecordId) it.recordId == recordId else (recordId == null || it.recordId == recordId))
            }
            if (at < 0) return@synchronized null
            val next = all.toMutableList()
            val item = transform(next[at]) ?: return@synchronized null
            next[at] = item
            prefs.edit().putString("hosts", json.encodeToString(next)).apply()
            item
        }
        if (updated != null && notify) sync()
        return updated
    }

    override fun rename(address: String, port: Int, user: String, newName: String): Host? {
        val updated = synchronized(lock) {
            val all = readLocked()
            val at = all.indexOfFirst { it.address.equals(address, true) && it.port == port && it.user == user }
            if (at < 0) return@synchronized null
            val next = all.toMutableList()
            val item = next[at].copy(name = newName)
            next[at] = item
            prefs.edit().putString("hosts", json.encodeToString(next)).apply()
            item
        }
        if (updated != null) sync()
        return updated
    }

    override fun sync() {
        val mySeq = synchronized(syncState) {
            syncState.pending = true
            ++syncState.seq
        }
        onSync()
        synchronized(syncState) {
            // снимаем отметку, только если за время этого sync() не начался более новый
            if (syncState.seq == mySeq) syncState.pending = false
        }
    }

    override fun flushPendingSync() {
        val needed = synchronized(syncState) { syncState.pending }
        if (!needed) return
        runCatching { sync() }
    }

    override fun remove(host: Host) {
        synchronized(lock) {
            prefs.edit().putString("hosts", json.encodeToString(readLocked() - host)).apply()
        }
        sync()
    }
}

/** Когда хост последний раз был на связи (iOS `Host.lastSeen`): отдельно от [Host], чтобы смена не пересоздавала потоки. */
object LastSeen {
    private fun prefs(context: Context) = context.getSharedPreferences("last_seen", Context.MODE_PRIVATE)
    fun get(context: Context, host: Host): Long? = prefs(context).getLong(host.streamKey, 0L).takeIf { it > 0 }
    fun mark(context: Context, host: Host, at: Long = System.currentTimeMillis()) = prefs(context).edit().putLong(host.streamKey, at).apply()
}

/** Свёрнутые окна и папки списка сессий хоста (iOS `HostSessions.saveFolds`). */
/** Док панелей хоста: свёрнут ли (по умолчанию да, как в iOS) и какое окно выбрано. */
object PanelPrefs {
    private fun prefs(context: Context) = context.getSharedPreferences("panels", Context.MODE_PRIVATE)
    fun folded(context: Context, host: Host) = prefs(context).getBoolean("folded.${host.streamKey}", true)
    fun setFolded(context: Context, host: Host, on: Boolean) = prefs(context).edit().putBoolean("folded.${host.streamKey}", on).apply()
    fun tab(context: Context, host: Host): String? = prefs(context).getString("tab.${host.streamKey}", null)
    fun setTab(context: Context, host: Host, window: String?) = prefs(context).edit().apply {
        if (window == null) remove("tab.${host.streamKey}") else putString("tab.${host.streamKey}", window)
    }.apply()
}

object Folds {
    private fun prefs(context: Context) = context.getSharedPreferences("folds", Context.MODE_PRIVATE)
    fun get(context: Context, host: Host): Set<String> = prefs(context).getStringSet(host.streamKey, null)?.toSet() ?: emptySet()
    fun set(context: Context, host: Host, folded: Set<String>) = prefs(context).edit().putStringSet(host.streamKey, folded).apply()
}
