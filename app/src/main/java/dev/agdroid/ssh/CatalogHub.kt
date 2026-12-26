package dev.agdroid.ssh

import android.content.Context
import dev.agdroid.core.WindowFoldState
import dev.agdroid.hosts.Folds
import dev.agdroid.hosts.Host
import dev.agdroid.hosts.HostEpochs
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Один поток каталога на мак для всего процесса: экран сессий и фоновая служба берут один и тот же
 * [CatalogStream] по ключу и отпускают его; последний отпустивший навсегда выводит поток из работы,
 * чтобы запоздалые кадры старого экземпляра не могли изменить свёртки или статус замены.
 *
 * Порядок блокировок всегда один: [HostEpochs.lock] -> монитор [CatalogHub].
 */
class CatalogHub(
    private val make: (
        connectAttempt: (AbortHandle) -> HostConnection,
        admitted: () -> Boolean,
        onWholeSnapshot: (String?, WindowFoldState?, Boolean) -> Unit,
        onWorkspaceAdded: (String, String) -> Unit,
        onWorkspaceRemoved: (String, String) -> Unit,
    ) -> CatalogStream = { connectAttempt, admitted, onWhole, onAdded, onRemoved ->
        CatalogStream(
            connect = { connectAttempt(AbortHandle()) },
            admitted = admitted,
            onWholeSnapshot = onWhole,
            onWorkspaceAdded = onAdded,
            onWorkspaceRemoved = onRemoved,
            connectAttempt = connectAttempt,
        )
    },
) {
    /** Совместимость с простым конструктором в тестах. */
    constructor(makeSimple: (connect: () -> HostConnection) -> CatalogStream) :
        this({ connectAttempt, _, _, _, _ -> makeSimple { connectAttempt(AbortHandle()) } })

    private class Entry(val stream: CatalogStream, var refs: Int, val active: AtomicBoolean)
    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun acquire(key: String, connect: () -> HostConnection): CatalogStream =
        acquireInternal(key, { connect() }, { _, _, _, _ -> }, { _, _, _ -> }, { _, _, _ -> })

    @Synchronized
    fun acquire(
        key: String,
        connect: () -> HostConnection,
        onWholeSnapshot: (String?, WindowFoldState?, Boolean, () -> Boolean) -> Unit,
    ): CatalogStream = acquireInternal(key, { connect() }, onWholeSnapshot, { _, _, _ -> }, { _, _, _ -> })

    @Synchronized
    private fun acquireInternal(
        key: String,
        connectAttempt: (AbortHandle) -> HostConnection,
        onWholeSnapshot: (String?, WindowFoldState?, Boolean, () -> Boolean) -> Unit,
        onWorkspaceAdded: (String, String, () -> Boolean) -> Unit,
        onWorkspaceRemoved: (String, String, () -> Boolean) -> Unit,
    ): CatalogStream {
        val e = entries.getOrPut(key) {
            val active = AtomicBoolean(true)
            val admitted: () -> Boolean = { active.get() }
            Entry(
                make(
                    connectAttempt,
                    admitted,
                    { win, st, complete -> onWholeSnapshot(win, st, complete, admitted) },
                    { win, wsId -> onWorkspaceAdded(win, wsId, admitted) },
                    { win, wsId -> onWorkspaceRemoved(win, wsId, admitted) },
                ),
                0,
                active,
            )
        }
        if (e.refs++ == 0) e.stream.start()
        return e.stream
    }

    /**
     * Берёт общий поток для [host] в поколении [epoch], сериализуя проверку поколения с допуском в пул под
     * [HostEpochs.lock] (если хост уже удалён/пересопряжён, возвращает null без запуска потока), привязывая
     * сохранение свёрток к `applicationContext` (никогда не удерживая Activity или Service) и связывая
     * SSH-соединение потока с [HostEpochs.openConnection].
     */
    fun acquireForHost(
        context: Context,
        host: Host,
        epoch: Long,
        connect: (AbortHandle) -> HostConnection = { HostLogin.open(host, it) },
    ): CatalogStream? {
        val app = context.applicationContext ?: context
        val key = keyFor(host.streamKey, epoch)
        return synchronized(HostEpochs.lock) {
            if (!HostEpochs.isCurrent(app, host, epoch)) return@synchronized null
            acquireInternal(
                key = key,
                connectAttempt = { attempt -> HostEpochs.openConnection(app, host, epoch, attempt, connect) },
                onWholeSnapshot = { win, st, complete, admitted ->
                    Folds.onWholeSnapshot(app, host, win, st, complete, epoch, admitted)
                },
                onWorkspaceAdded = { win, wsId, admitted ->
                    Folds.onWorkspaceAdded(app, host, win, wsId, epoch, admitted)
                },
                onWorkspaceRemoved = { win, wsId, admitted ->
                    Folds.onWorkspaceRemoved(app, host, win, wsId, epoch, admitted)
                },
            )
        }
    }

    fun release(key: String, stream: CatalogStream) {
        val toRetire = synchronized(HostEpochs.lock) {
            synchronized(this) {
                val e = entries[key]?.takeIf { it.stream === stream } ?: return
                if (--e.refs == 0) {
                    e.active.set(false)
                    entries.remove(key)
                    e.stream
                } else null
            }
        }
        toRetire?.retire()
    }

    /**
     * Синхронно отзывает допуск и убирает из пула все потоки хоста с [streamKey] без I/O под блокировкой.
     * Вызывающий завершает возвращённые потоки через [CatalogStream.retire] вне блокировок.
     */
    fun detach(streamKey: String): List<CatalogStream> = synchronized(HostEpochs.lock) {
        synchronized(this) {
            val prefix = "$streamKey#"
            val keys = entries.keys.filter { it == streamKey || it.startsWith(prefix) }
            keys.mapNotNull { k ->
                entries.remove(k)?.also { it.active.set(false) }?.stream
            }
        }
    }

    fun retire(streamKey: String) {
        detach(streamKey).forEach { it.retire() }
    }

    companion object {
        val shared = CatalogHub()
        fun keyFor(streamKey: String, epoch: Long?): String = if (epoch != null) "$streamKey#$epoch" else streamKey
    }
}
