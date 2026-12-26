package dev.agdroid.ui

import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Хранилища страниц (iOS Pages/PhoneWeb.swift `PhoneBrowserStore`): все `--persistent` делят одно сохраняемое,
 * у каждой обычной своё, которое удаляется вместе со страницей. Без профилей в WebView (старый WebView) все
 * страницы остаются в общем хранилище по умолчанию, как раньше.
 */
object PageProfiles {
    private const val SAVED = "agdroid-persistent"
    private const val PAGE = "agdroid-page-"
    private var swept = false

    private val supported by lazy { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
    /** Хук для тестов: позволяет перехватить и придержать очистку временного профиля до проверки изоляции. */
    @Volatile internal var dropScheduler: ((String, () -> Unit) -> Unit)? = null

    /** Ключ временного профиля для конкретного открытия (admission): только `[a-zA-Z0-9-]` без `:` для ProfileStore. */
    fun key(page: String, instanceId: Long): String = "$page-$instanceId"

    /** Имя WebView-профиля для обычной (не `--persistent`) страницы. */
    internal fun temporaryName(key: String): String = PAGE + key

    /** Вызывать сразу после создания [view], до любой загрузки. */
    fun attach(view: WebView, page: String, persistent: Boolean) {
        if (!supported) return
        val store = ProfileStore.getInstance()
        // хранилища страниц, закрытых прошлым процессом: ни одна их страница уже не открыта
        if (!swept) { swept = true; store.allProfileNames.filter { it.startsWith(PAGE) }.forEach { runCatching { store.deleteProfile(it) } } }
        val name = if (persistent) SAVED else PAGE + page
        store.getOrCreateProfile(name)
        WebViewCompat.setProfile(view, name)
    }

    /**
     * Страница закрыта: её куки и хранилище уходят с ней. Загруженный профиль WebView не удаляет до конца процесса
     * («in-use» и после destroy), поэтому чистим его, а сам профиль удаляет следующий запуск.
     */
    fun drop(page: String) {
        val run = {
            if (supported) {
                ProfileStore.getInstance().getProfile(PAGE + page)?.let { profile ->
                    profile.cookieManager.removeAllCookies(null)
                    profile.webStorage.deleteAllData()
                }
            }
        }
        val scheduler = dropScheduler
        if (scheduler != null) scheduler(page, run) else run()
    }
}
