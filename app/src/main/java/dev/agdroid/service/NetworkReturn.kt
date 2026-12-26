package dev.agdroid.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import dev.agdroid.ssh.CatalogHub
import java.util.concurrent.atomic.AtomicBoolean

/** Появилась сеть или поднялся VPN: не ждать конца паузы, в фоне она до 5 минут. Один раз на процесс. */
object NetworkReturn {
    private val watching = AtomicBoolean(false)

    fun watch(c: Context) {
        if (!watching.compareAndSet(false, true)) return
        c.applicationContext.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = CatalogHub.shared.wakeAll()
        })
    }
}
