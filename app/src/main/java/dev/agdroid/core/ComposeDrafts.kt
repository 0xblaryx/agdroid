package dev.agdroid.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Неотправленный «Текст» хоста по панели, для которой его набрали (iOS ComposeDrafts, #1332): живёт, пока живёт
 * приложение, и только в памяти — в набранном может быть секрет.
 */
class ComposeDrafts {
    enum class ClaimOutcome { DELIVERED, DISCARDED, UNCERTAIN }

    data class Draft(
        val session: String,
        val text: String,
        val revision: Long = 0L,
        /** Non-zero unique id of the active submission owning this revision across recreations. */
        val claimId: Long = 0L,
        /** True when a prior paste attempt failed mid-write (partial text may have reached the host). */
        val uncertain: Boolean = false,
    ) {
        val claiming: Boolean get() = claimId != 0L
    }

    private val kept = MutableStateFlow<Map<String, Draft>>(emptyMap())
    val drafts: StateFlow<Map<String, Draft>> = kept
    private var nextRevision = 0L
    private var nextClaimId = 0L

    /** Atomically reads the full draft snapshot (text, revision, claim id, uncertainty) for [pane]. */
    fun draft(pane: String): Draft? = kept.value[pane]

    @Synchronized
    fun keep(pane: String, session: String, text: String): Long {
        if (text.isEmpty()) {
            kept.value = kept.value - pane
            return 0L
        }
        val cur = kept.value[pane]
        // Preserve revision and any active delivery claim when text is unchanged (e.g. caret/selection move).
        if (cur != null && cur.session == session && cur.text == text) return cur.revision
        val rev = ++nextRevision
        kept.value = kept.value + (pane to Draft(session, text, rev, claimId = 0L, uncertain = false))
        return rev
    }

    /** Atomically claims [expectedRevision] with a unique submission [claimId]; preserves prior uncertainty flag. */
    @Synchronized
    fun claim(pane: String, expectedRevision: Long): Long? {
        val cur = kept.value[pane] ?: return null
        if (cur.revision != expectedRevision || cur.claimId != 0L) return null
        val id = ++nextClaimId
        kept.value = kept.value + (pane to cur.copy(claimId = id))
        return id
    }

    /**
     * Settles [claimId] for [expectedRevision] exactly once. Stale callbacks from an earlier submission
     * carry an older [claimId] and cannot release or alter a newer retry's claim on the same revision.
     * Preserves any prior [Draft.uncertain] warning on [ClaimOutcome.DISCARDED] until the draft is edited or delivered.
     */
    @Synchronized
    fun settleClaim(pane: String, expectedRevision: Long, claimId: Long, outcome: ClaimOutcome): Boolean {
        val cur = kept.value[pane] ?: return false
        if (cur.revision != expectedRevision || cur.claimId != claimId || claimId == 0L) return false
        kept.value = when (outcome) {
            ClaimOutcome.DELIVERED -> kept.value - pane
            ClaimOutcome.DISCARDED -> kept.value + (pane to cur.copy(claimId = 0L))
            ClaimOutcome.UNCERTAIN -> kept.value + (pane to cur.copy(claimId = 0L, uncertain = true))
        }
        return true
    }

    /** Отправленный черновик уходит: следующее «Отправить» не должно вставить его снова. */
    @Synchronized
    fun drop(pane: String) {
        kept.value = kept.value - pane
    }

    /** Drops [pane] only if its current revision still matches [expectedRevision], preserving newer edits. */
    @Synchronized
    fun dropIfRevision(pane: String, expectedRevision: Long): Boolean {
        val cur = kept.value[pane] ?: return false
        if (cur.revision != expectedRevision) return false
        kept.value = kept.value - pane
        return true
    }

    fun text(pane: String): String? = kept.value[pane]?.text

    fun revision(pane: String): Long = kept.value[pane]?.revision ?: 0L

    /**
     * Панель [session] с текстом, которой больше нет, пока [shown] ещё в списке. Остановленная половина (held) в списке
     * есть: она может снова запуститься под тем же именем.
     */
    fun stranded(session: String, shown: String, listed: Collection<String>): String? {
        if (shown !in listed) return null
        return kept.value.entries.firstOrNull { (pane, d) -> d.session == session && pane !in listed }?.key
    }

    companion object {
        private val byHost = HashMap<String, ComposeDrafts>()

        /** Черновики хоста: один набор на хост на всё время жизни процесса. */
        @Synchronized fun of(host: String): ComposeDrafts = byHost.getOrPut(host) { ComposeDrafts() }
    }
}
