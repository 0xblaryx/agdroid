package dev.agdroid.hosts

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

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
) {
    /** Ключ общего потока каталога ([dev.agdroid.ssh.CatalogHub]): адрес, пиннинг и ключ телефона. */
    val streamKey get() = "$user@$address:$port#$hostKey" + if (presence) "#presence" else ""

    companion object {
        /** Имя, пока человек не дал своё (iOS `Host.name(at:)`): начало имени в сети, а у IP-адреса — он целиком. */
        fun nameAt(address: String): String =
            if (':' in address || address.none { it.isLetter() }) address else address.substringBefore('.').ifEmpty { address }
    }
}

/** Хранилище маков; в тестах подменяется памятью. */
interface HostRegistry {
    fun all(): List<Host>
    fun find(address: String, port: Int, user: String) =
        all().firstOrNull { it.address.equals(address, ignoreCase = true) && it.port == port && it.user == user }
    fun save(host: Host)
    fun remove(host: Host)
}

class HostStore(private val context: Context) : HostRegistry {
    private val prefs = context.getSharedPreferences("hosts", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    override fun all(): List<Host> = prefs.getString("hosts", null)?.let { json.decodeFromString<List<Host>>(it) } ?: emptyList()

    override fun save(host: Host) {
        val (detached, teardowns) = synchronized(HostEpochs.lock) {
            // тот же хост остаётся на своём месте в списке (переименование), новый — в конец
            val all = all()
            val at = all.indexOfFirst { it.address.equals(host.address, true) && it.port == host.port && it.user == host.user }
            val previous = all.getOrNull(at)
            val next = if (at < 0) all + host else all.toMutableList().also { it[at] = host }
            prefs.edit().putString("hosts", json.encodeToString(next)).apply()
            // Атомарно отзываем прежнее поколение и помечаем его AbortHandle отозванными ДО IPC уведомлений и отвязки пула.
            val retiredTeardowns = HostEpochs.onSaved(context, host, replaced = previous)
            val streams = if (previous != null && previous.streamKey != host.streamKey) {
                if (previous.hostKey == host.hostKey) {
                    // пересопряжение того же мака (например, legacy -> presence): переносим настройки без сиротских ключей
                    LastSeen.migrate(context, previous, host)
                    PanelPrefs.migrate(context, previous, host)
                    Folds.migrate(context, previous, host)
                } else {
                    // другой ключ хоста по тому же адресу: старые настройки и уведомления не переносим
                    LastSeen.clear(context, previous)
                    PanelPrefs.clear(context, previous)
                    Folds.clear(context, previous)
                    dev.agdroid.service.WatchService.clearNotifications(context, previous)
                }
                dev.agdroid.ssh.CatalogHub.shared.detach(previous.streamKey)
            } else emptyList()
            streams to retiredTeardowns
        }
        // Физическое закрытие сокетов/потоков вне HostEpochs.lock и вне CatalogHub, чтобы зависший SSH не блокировал UI.
        teardowns.forEach { runCatching(it) }
        detached.forEach { it.retire() }
        dev.agdroid.service.WatchService.sync(context)
    }

    override fun remove(host: Host) { removeInternal(host, expectedEpoch = null) }

    /**
     * Удаляет [host], только если он всё ещё в хранилище и принадлежит поколению [expectedEpoch]:
     * старое окно подтверждения не удалит заново добавленный хост с тем же значением [Host].
     */
    fun remove(host: Host, expectedEpoch: Long): Boolean = removeInternal(host, expectedEpoch)

    private fun removeInternal(host: Host, expectedEpoch: Long?): Boolean {
        val (detached, teardowns) = synchronized(HostEpochs.lock) {
            val all = all()
            val at = all.indexOfFirst { it == host }
            if (at < 0) return@synchronized null
            val target = all[at]
            if (expectedEpoch != null && !HostEpochs.isCurrent(context, target, expectedEpoch)) {
                return@synchronized null
            }
            val next = all.toMutableList().also { it.removeAt(at) }
            prefs.edit().putString("hosts", json.encodeToString(next)).apply()
            val retiredTeardowns = HostEpochs.onRemoved(context, target)
            LastSeen.clear(context, target)
            PanelPrefs.clear(context, target)
            Folds.clear(context, target)
            dev.agdroid.service.WatchService.clearNotifications(context, target)
            dev.agdroid.ssh.CatalogHub.shared.detach(target.streamKey) to retiredTeardowns
        } ?: return false
        teardowns.forEach { runCatching(it) }
        detached.forEach { it.retire() }
        dev.agdroid.service.WatchService.sync(context)
        return true
    }

    /**
     * Переименовывает [host] в [newName], только если запись всё ещё актуальна в поколении [expectedEpoch]:
     * устаревший диалог переименования не восстановит забытый хост и не перезапишет пересопряжённый.
     */
    fun rename(host: Host, newName: String, expectedEpoch: Long): Host? {
        val renamed = synchronized(HostEpochs.lock) {
            val all = all()
            val at = all.indexOfFirst { it == host }
            if (at < 0) return@synchronized null
            val current = all[at]
            if (!HostEpochs.isCurrent(context, current, expectedEpoch)) return@synchronized null
            val nextHost = current.copy(name = newName)
            val next = all.toMutableList().also { it[at] = nextHost }
            prefs.edit().putString("hosts", json.encodeToString(next)).apply()
            nextHost
        } ?: return null
        dev.agdroid.service.WatchService.sync(context)
        return renamed
    }
}

/**
 * Поколения живых хостов по [Host.streamKey]: каждое удаление (и смена `streamKey`) сразу аннулирует прежнее
 * поколение под общей блокировкой, чтобы запоздалые колбэки наблюдателя и уходящего экрана не могли
 * показать уведомление или вернуть старые настройки после `HostStore.remove` — в том числе после повторного добавления.
 */
object HostEpochs {
    private class State {
        val epochs = HashMap<String, Long>()
        val active = HashSet<String>()
        val flows = HashMap<String, kotlinx.coroutines.flow.MutableStateFlow<Long?>>()
        val aborts = HashMap<Pair<String, Long>, LinkedHashSet<dev.agdroid.ssh.AbortHandle>>()
        var next = 0L
        var initialized = false
    }

    private val states = java.util.WeakHashMap<Context, State>()
    private val json = Json { ignoreUnknownKeys = true }
    internal val lock = Any()
    private const val PAIRING_PREFS = "host_pairings"
    private const val TOKEN_PREFIX = "tok."
    private const val REMOVED_HOST_PREFIX = "removed."

    private fun pairingPrefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PAIRING_PREFS, Context.MODE_PRIVATE)

    private fun state(context: Context): State =
        states.getOrPut(context.applicationContext ?: context) { State() }

    private fun ensureLoaded(context: Context, st: State) {
        if (st.initialized) return
        st.initialized = true
        val raw = context.getSharedPreferences("hosts", Context.MODE_PRIVATE).getString("hosts", null) ?: return
        val hosts = runCatching { json.decodeFromString<List<Host>>(raw) }.getOrDefault(emptyList())
        val p = pairingPrefs(context)
        var edit: android.content.SharedPreferences.Editor? = null
        for (h in hosts) {
            st.active += h.streamKey
            val ep = st.epochs.getOrPut(h.streamKey) { ++st.next }
            st.flows[h.streamKey]?.value = ep
            if (p.getString("$TOKEN_PREFIX${h.streamKey}", null) == null) {
                val e = edit ?: p.edit().also { edit = it }
                e.putString("$TOKEN_PREFIX${h.streamKey}", java.util.UUID.randomUUID().toString())
            }
        }
        edit?.apply()
    }

    /** Постоянный идентификатор текущего сопряжения хоста (переживает перезапуск процесса, сменяется после Forget + re-add). */
    fun pairingToken(context: Context, host: Host): String? = synchronized(lock) {
        val st = state(context)
        ensureLoaded(context, st)
        if (host.streamKey !in st.active) return@synchronized null
        val p = pairingPrefs(context)
        p.getString("$TOKEN_PREFIX${host.streamKey}", null) ?: java.util.UUID.randomUUID().toString().also {
            p.edit().putString("$TOKEN_PREFIX${host.streamKey}", it).apply()
        }
    }

    /**
     * Допустим ли отложенный переход из уведомления для [host]: при наличии [token] он обязан совпасть с текущим
     * сопряжением; при отсутствии [token] (старое уведомление без токена) допускается, пока хост на этом адресе
     * ни разу не забывали и не заменяли другим ключом.
     */
    fun acceptsNotificationTap(context: Context, host: Host, token: String?): Boolean = synchronized(lock) {
        val st = state(context)
        ensureLoaded(context, st)
        if (host.streamKey !in st.active) return@synchronized false
        val p = pairingPrefs(context)
        if (token != null) p.getString("$TOKEN_PREFIX${host.streamKey}", null) == token
        else !p.getBoolean("$REMOVED_HOST_PREFIX${dev.agdroid.service.WatchService.hostTag(host)}", false)
    }

    /**
     * Открывает и привязывает [dev.agdroid.ssh.HostConnection] к поколению [epoch] на всё время жизни соединения
     * (DNS, Happy Eyeballs, KEX, interactive PIN, USERAUTH и все последующие каналы до [HostConnection.close]):
     * отзыв эпохи мгновенно помечает ручку отозванной и закрывает сокет в фоне, даже пока Main занят.
     */
    fun openConnection(
        context: Context,
        host: Host,
        epoch: Long?,
        externalAbort: dev.agdroid.ssh.AbortHandle? = null,
        opener: (dev.agdroid.ssh.AbortHandle) -> dev.agdroid.ssh.HostConnection = { dev.agdroid.ssh.HostLogin.open(host, it) },
    ): dev.agdroid.ssh.HostConnection {
        val app = context.applicationContext ?: context
        val abort = dev.agdroid.ssh.AbortHandle()
        val unregExternal = externalAbort?.onAbort { abort.abort() }
        val unregHost = registerAbort(app, host, epoch, abort)
        if (unregHost == null) {
            unregExternal?.invoke()
            throw java.io.InterruptedIOException("host retired")
        }
        val conn = try {
            opener(abort)
        } catch (t: Throwable) {
            unregExternal?.invoke()
            unregHost()
            throw t
        }
        val unregConnAbort = abort.onAbort {
            kotlin.concurrent.thread(name = "host-conn-abort", isDaemon = true) { runCatching { conn.close() } }
        }
        conn.onClose {
            unregConnAbort()
            unregExternal?.invoke()
            unregHost()
        }
        if (abort.isAborted || !isCurrent(app, host, epoch)) {
            conn.close()
            throw java.io.InterruptedIOException("host retired")
        }
        return conn
    }

    /** Сброс кэша поколений в памяти для имитации перезапуска процесса в тестах. */
    internal fun resetMemory(context: Context) {
        synchronized(lock) { states.remove(context.applicationContext ?: context) }
    }

    fun current(context: Context, host: Host): Long? = synchronized(lock) {
        val st = state(context)
        ensureLoaded(context, st)
        if (host.streamKey in st.active) st.epochs[host.streamKey] else null
    }

    /** Поток актуального поколения хоста (null, когда хост удалён), чтобы экран сразу закрывал устаревшие диалоги. */
    fun epochFlow(context: Context, host: Host): kotlinx.coroutines.flow.StateFlow<Long?> = synchronized(lock) {
        val st = state(context)
        ensureLoaded(context, st)
        val cur = if (host.streamKey in st.active) st.epochs[host.streamKey] else null
        st.flows.getOrPut(host.streamKey) { kotlinx.coroutines.flow.MutableStateFlow(cur) }.also { it.value = cur }
    }

    fun isCurrent(context: Context, host: Host, epoch: Long? = null): Boolean = synchronized(lock) {
        val st = state(context)
        ensureLoaded(context, st)
        if (host.streamKey !in st.active) return@synchronized false
        epoch == null || st.epochs[host.streamKey] == epoch
    }

    /**
     * Регистрирует [abort] для активного поколения [epoch]: при Forget или замене ключа хоста ручка будет
     * атомарно помечена отозванной под [lock], а физический сброс выполнится сразу после освобождения [lock].
     * Если поколение уже неактуально — отменяет [abort] сразу и возвращает null.
     */
    fun registerAbort(context: Context, host: Host, epoch: Long?, abort: dev.agdroid.ssh.AbortHandle): (() -> Unit)? {
        val registered = synchronized(lock) {
            val st = state(context)
            ensureLoaded(context, st)
            if (epoch == null || host.streamKey !in st.active || st.epochs[host.streamKey] != epoch) {
                false
            } else {
                st.aborts.getOrPut(host.streamKey to epoch) { LinkedHashSet() }.add(abort)
                true
            }
        }
        if (!registered) {
            abort.abort()
            return null
        }
        val app = context.applicationContext ?: context
        return {
            synchronized(lock) {
                val st = state(app)
                val key = host.streamKey to epoch!!
                val set = st.aborts[key]
                if (set != null) {
                    set.remove(abort)
                    if (set.isEmpty()) st.aborts.remove(key)
                }
            }
        }
    }

    private fun drainAborts(st: State, streamKey: String): List<() -> Unit> {
        val keys = st.aborts.keys.filter { it.first == streamKey }
        if (keys.isEmpty()) return emptyList()
        val out = ArrayList<() -> Unit>()
        for (k in keys) {
            st.aborts.remove(k)?.forEach { handle ->
                out.addAll(handle.markAborted())
            }
        }
        return out
    }

    internal fun onSaved(context: Context, host: Host, replaced: Host?): List<() -> Unit> = synchronized(lock) {
        val st = state(context)
        ensureLoaded(context, st)
        // Сначала атомарно помечаем все AbortHandle старого сопряжения отозванными — до смены эпохи и записи prefs.
        val retired = if (replaced != null && replaced.streamKey != host.streamKey) {
            drainAborts(st, replaced.streamKey)
        } else emptyList()
        val p = pairingPrefs(context)
        val edit = p.edit()
        if (replaced != null && replaced.streamKey != host.streamKey) {
            st.active.remove(replaced.streamKey)
            st.epochs[replaced.streamKey] = ++st.next
            st.flows[replaced.streamKey]?.value = null
            if (replaced.hostKey == host.hostKey) {
                // Тот же мак (legacy -> presence или регистр DNS): сохраняем токен сопряжения без разрыва уведомлений.
                val carried = p.getString("$TOKEN_PREFIX${replaced.streamKey}", null) ?: java.util.UUID.randomUUID().toString()
                edit.remove("$TOKEN_PREFIX${replaced.streamKey}")
                edit.putString("$TOKEN_PREFIX${host.streamKey}", carried)
            } else {
                edit.remove("$TOKEN_PREFIX${replaced.streamKey}")
                edit.putString("$TOKEN_PREFIX${host.streamKey}", java.util.UUID.randomUUID().toString())
                edit.putBoolean("$REMOVED_HOST_PREFIX${dev.agdroid.service.WatchService.hostTag(replaced)}", true)
            }
        } else if (replaced == null || p.getString("$TOKEN_PREFIX${host.streamKey}", null) == null) {
            edit.putString("$TOKEN_PREFIX${host.streamKey}", java.util.UUID.randomUUID().toString())
        }
        edit.apply()
        val newlyAdded = st.active.add(host.streamKey)
        if (newlyAdded || host.streamKey !in st.epochs) st.epochs[host.streamKey] = ++st.next
        val ep = st.epochs.getValue(host.streamKey)
        st.flows[host.streamKey]?.value = ep
        retired
    }

    internal fun onRemoved(context: Context, host: Host): List<() -> Unit> = synchronized(lock) {
        val st = state(context)
        ensureLoaded(context, st)
        // Помечаем ручки отмены отозванными ДО публикации снятия эпохи и записи prefs, чтобы завершающаяся подпись
        // не проскочила в окно между отзывом и пометкой.
        val retired = drainAborts(st, host.streamKey)
        st.active.remove(host.streamKey)
        st.epochs[host.streamKey] = ++st.next
        st.flows[host.streamKey]?.value = null
        pairingPrefs(context).edit()
            .remove("$TOKEN_PREFIX${host.streamKey}")
            .putBoolean("$REMOVED_HOST_PREFIX${dev.agdroid.service.WatchService.hostTag(host)}", true)
            .apply()
        retired
    }
}

/** Когда хост последний раз был на связи (iOS `Host.lastSeen`): отдельно от [Host], чтобы смена не пересоздавала потоки. */
object LastSeen {
    private fun prefs(context: Context) = context.getSharedPreferences("last_seen", Context.MODE_PRIVATE)
    fun get(context: Context, host: Host): Long? = prefs(context).getLong(host.streamKey, 0L).takeIf { it > 0 }
    fun mark(context: Context, host: Host, at: Long = System.currentTimeMillis(), epoch: Long? = null) {
        synchronized(HostEpochs.lock) {
            if (epoch != null && !HostEpochs.isCurrent(context, host, epoch)) return
            prefs(context).edit().putLong(host.streamKey, at).apply()
        }
    }
    fun clear(context: Context, host: Host) {
        synchronized(HostEpochs.lock) { prefs(context).edit().remove(host.streamKey).apply() }
    }
    internal fun migrate(context: Context, from: Host, to: Host) {
        synchronized(HostEpochs.lock) {
            val p = prefs(context)
            val seen = p.getLong(from.streamKey, 0L)
            p.edit().apply {
                remove(from.streamKey)
                if (seen > 0) putLong(to.streamKey, seen)
            }.apply()
        }
    }
}

/** Док панелей хоста: свёрнут ли (по умолчанию да, как в iOS) и какое окно выбрано. */
object PanelPrefs {
    private fun prefs(context: Context) = context.getSharedPreferences("panels", Context.MODE_PRIVATE)
    fun folded(context: Context, host: Host) = prefs(context).getBoolean("folded.${host.streamKey}", true)
    fun setFolded(context: Context, host: Host, on: Boolean, epoch: Long? = null) {
        synchronized(HostEpochs.lock) {
            if (epoch != null && !HostEpochs.isCurrent(context, host, epoch)) return
            prefs(context).edit().putBoolean("folded.${host.streamKey}", on).apply()
        }
    }
    fun tab(context: Context, host: Host): String? = prefs(context).getString("tab.${host.streamKey}", null)
    fun setTab(context: Context, host: Host, window: String?, epoch: Long? = null) {
        synchronized(HostEpochs.lock) {
            if (epoch != null && !HostEpochs.isCurrent(context, host, epoch)) return
            prefs(context).edit().apply {
                if (window == null) remove("tab.${host.streamKey}") else putString("tab.${host.streamKey}", window)
            }.apply()
        }
    }
    fun clear(context: Context, host: Host) {
        synchronized(HostEpochs.lock) {
            prefs(context).edit()
                .remove("folded.${host.streamKey}")
                .remove("tab.${host.streamKey}")
                .apply()
        }
    }
    internal fun migrate(context: Context, from: Host, to: Host) {
        synchronized(HostEpochs.lock) {
            val p = prefs(context)
            val hasFolded = p.contains("folded.${from.streamKey}")
            val foldedVal = p.getBoolean("folded.${from.streamKey}", true)
            val tabVal = p.getString("tab.${from.streamKey}", null)
            p.edit().apply {
                remove("folded.${from.streamKey}")
                remove("tab.${from.streamKey}")
                if (hasFolded) putBoolean("folded.${to.streamKey}", foldedVal)
                if (tabVal != null) putString("tab.${to.streamKey}", tabVal)
            }.apply()
        }
    }
}

/**
 * Свёрнутые окна и папки списка сессий хоста (iOS `HostSessions.saveFolds`, `prune`, `forget`).
 * Держит копию в памяти по хосту поверх SharedPreferences, чтобы очистка и пересборка были видны сразу.
 */
object Folds {
    private fun prefs(context: Context) = context.getSharedPreferences("folds", Context.MODE_PRIVATE)
    // Слабая привязка к applicationContext изолирует Robolectric-тесты друг от друга без утечки памяти.
    private val memory = java.util.WeakHashMap<Context, MutableMap<String, kotlinx.coroutines.flow.MutableStateFlow<Set<String>>>>()
    /**
     * Последний известный состав папок окна по целым снимкам + дельтам `workspace.added` (host -> winUpper -> set of wsUpper):
     * нажатие на устаревший заголовок папки, уже удалённой целым снимком до перерисовки, не возвращает её свёртку.
     */
    private val liveWorkspaces = java.util.WeakHashMap<Context, MutableMap<String, MutableMap<String, MutableSet<String>>>>()

    private fun bucket(context: Context): MutableMap<String, kotlinx.coroutines.flow.MutableStateFlow<Set<String>>> =
        memory.getOrPut(context.applicationContext ?: context) { HashMap() }

    private fun liveBucket(context: Context): MutableMap<String, MutableMap<String, MutableSet<String>>> =
        liveWorkspaces.getOrPut(context.applicationContext ?: context) { HashMap() }

    private fun slot(context: Context, host: Host): kotlinx.coroutines.flow.MutableStateFlow<Set<String>> =
        bucket(context).getOrPut(host.streamKey) {
            kotlinx.coroutines.flow.MutableStateFlow(prefs(context).getStringSet(host.streamKey, null)?.toSet() ?: emptySet())
        }

    fun flow(context: Context, host: Host): kotlinx.coroutines.flow.StateFlow<Set<String>> = synchronized(HostEpochs.lock) {
        slot(context, host)
    }

    fun get(context: Context, host: Host): Set<String> = synchronized(HostEpochs.lock) {
        slot(context, host).value
    }

    fun set(context: Context, host: Host, folded: Set<String>, epoch: Long? = null) {
        synchronized(HostEpochs.lock) {
            if (epoch != null && !HostEpochs.isCurrent(context, host, epoch)) return
            val copy = folded - dev.agdroid.core.FoldKeys.SNOOZED_OPEN
            slot(context, host).value = copy
            prefs(context).edit().apply {
                if (copy.isEmpty()) remove(host.streamKey) else putStringSet(host.streamKey, copy)
            }.apply()
        }
    }

    /**
     * Применяет переключение заголовка к актуальному состоянию свёрток под [HostEpochs.lock]:
     * нажатие на одну папку не может вернуть свёртку другой, а нажатие на уже удалённую целым снимком папку
     * (до перерисовки UI) отклоняется, чтобы она не воскресла при последующем `workspace.added`.
     */
    fun toggle(
        context: Context,
        host: Host,
        header: dev.agdroid.core.SessionRow.Header,
        epoch: Long? = null,
    ): Set<String> = synchronized(HostEpochs.lock) {
        if (epoch != null && !HostEpochs.isCurrent(context, host, epoch)) return@synchronized emptySet()
        val current = get(context, host)
        if (header.kind == dev.agdroid.core.SessionRow.Kind.WORKSPACE && header.key != null && header.window != null) {
            val known = liveBucket(context)[host.streamKey]?.get(header.window.uppercase())
            if (known != null && header.key.uppercase() !in known) return@synchronized current
        }
        val next = dev.agdroid.core.FoldKeys.toggle(header, current) - dev.agdroid.core.FoldKeys.SNOOZED_OPEN
        if (next != current) set(context, host, next, epoch)
        next
    }

    /** Регистрирует папку, добавленную дельтой `workspace.added`, чтобы её можно было сразу свернуть. */
    fun onWorkspaceAdded(
        context: Context,
        host: Host,
        windowId: String,
        workspaceId: String,
        epoch: Long? = null,
        stillAdmitted: () -> Boolean = { true },
    ) {
        synchronized(HostEpochs.lock) {
            if (!stillAdmitted()) return
            if (epoch != null && !HostEpochs.isCurrent(context, host, epoch)) return
            liveBucket(context)[host.streamKey]?.get(windowId.uppercase())?.add(workspaceId.uppercase())
        }
    }

    /**
     * Убирает папку из живого состава окна при дельте `workspace.removed` (без удаления сохранённой свёртки):
     * нажатие на устаревший заголовок до перерисовки не перевернёт свёртку, которую затем восстановит Undo.
     */
    fun onWorkspaceRemoved(
        context: Context,
        host: Host,
        windowId: String,
        workspaceId: String,
        epoch: Long? = null,
        stillAdmitted: () -> Boolean = { true },
    ) {
        synchronized(HostEpochs.lock) {
            if (!stillAdmitted()) return
            if (epoch != null && !HostEpochs.isCurrent(context, host, epoch)) return
            liveBucket(context)[host.streamKey]?.get(windowId.uppercase())?.remove(workspaceId.uppercase())
        }
    }

    /**
     * Вызывается сразу при приёме целого снимка окна (`snapshot`/`snapshot.commit`, iOS `HostSessions.prune`),
     * даже если экран списка сейчас не показан: фиксирует актуальный состав папок окна, чистит исчезнувшие
     * UUID-свёртки этого окна и материализует совпадения старых имён папок, а при [completeCatalog]
     * окончательно убирает старые строковые ключи.
     */
    fun onWholeSnapshot(
        context: Context,
        host: Host,
        windowId: String?,
        foldState: dev.agdroid.core.WindowFoldState?,
        completeCatalog: Boolean,
        epoch: Long? = null,
        stillAdmitted: () -> Boolean = { true },
    ): Set<String> = synchronized(HostEpochs.lock) {
        if (!stillAdmitted()) return@synchronized emptySet()
        if (epoch != null && !HostEpochs.isCurrent(context, host, epoch)) return@synchronized emptySet()
        if (windowId != null && foldState != null) {
            liveBucket(context).getOrPut(host.streamKey) { HashMap() }[windowId.uppercase()] =
                foldState.presentIds.toMutableSet()
        }
        val current = get(context, host)
        if (current.isEmpty()) return@synchronized current
        if (windowId == null && !current.any(dev.agdroid.core.FoldKeys::isLegacyWorkspaceKey)) return@synchronized current
        val scope = if (windowId != null && foldState != null) mapOf(windowId to foldState) else emptyMap()
        val kept = dev.agdroid.core.FoldKeys.reconcile(
            folded = current,
            foldWindows = scope,
            prune = windowId != null && foldState != null,
            retireLegacy = completeCatalog,
        )
        if (kept != current) set(context, host, kept, epoch)
        kept
    }

    fun prune(
        context: Context,
        host: Host,
        windows: List<Pair<dev.agdroid.core.MacFeed.Window, dev.agdroid.core.CatalogSnapshot>>,
        authoritative: Boolean = true,
        epoch: Long? = null,
    ): Set<String> = synchronized(HostEpochs.lock) {
        if (epoch != null && !HostEpochs.isCurrent(context, host, epoch)) return@synchronized emptySet()
        val current = get(context, host)
        val kept = dev.agdroid.core.FoldKeys.pruneWorkspaces(current, windows, authoritative)
        if (kept != current) set(context, host, kept, epoch)
        kept
    }

    fun clear(context: Context, host: Host) {
        synchronized(HostEpochs.lock) {
            bucket(context).remove(host.streamKey)?.value = emptySet()
            liveBucket(context).remove(host.streamKey)
            prefs(context).edit().remove(host.streamKey).apply()
        }
    }

    internal fun migrate(context: Context, from: Host, to: Host) {
        synchronized(HostEpochs.lock) {
            val saved = get(context, from)
            val live = liveBucket(context).remove(from.streamKey)
            clear(context, from)
            if (live != null) liveBucket(context)[to.streamKey] = live
            if (saved.isNotEmpty()) set(context, to, saved)
        }
    }

    internal fun resetMemory(context: Context) {
        synchronized(HostEpochs.lock) {
            val app = context.applicationContext ?: context
            memory.remove(app)
            liveWorkspaces.remove(app)
        }
    }
}
