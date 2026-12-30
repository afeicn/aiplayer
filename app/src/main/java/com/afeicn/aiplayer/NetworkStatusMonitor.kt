package com.afeicn.aiplayer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 网络状态监听：把 ConnectivityManager 的默认网络变化转成 StateFlow<NetworkKind>。
 *
 * - WiFi / 以太网等非计费网络归为 [NetworkKind.WIFI]；
 * - 移动数据归为 [NetworkKind.CELLULAR]；
 * - 没有网络归为 [NetworkKind.NONE]。
 * 由 [OfflineDownloadManager] 在初始化时启动，网络变化时触发下载队列自动暂停/恢复；
 * 每次回到前台还会补一次重读，兜住厂家省电策略下可能漏发的回调。
 */

/** 下载相关偏好：移动数据开关默认关闭，下载完整理名字默认开启。 */
class DownloadPreferences(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("download_prefs", Context.MODE_PRIVATE)

    fun allowMobileData(): Boolean = prefs.getBoolean("allow_mobile_data", false)

    fun setAllowMobileData(value: Boolean) {
        prefs.edit().putBoolean("allow_mobile_data", value).apply()
    }

    /** 下载节奏档位 id（fast/standard/conservative），默认标准。 */
    fun downloadPace(): String = prefs.getString("download_pace", "standard") ?: "standard"

    fun setDownloadPace(value: String) {
        prefs.edit().putString("download_pace", value).apply()
    }

    fun tidyNaming(): Boolean = prefs.getBoolean("tidy_naming", true)

    fun setTidyNaming(value: Boolean) {
        prefs.edit().putBoolean("tidy_naming", value).apply()
    }

    /**
     * 「存量补整理」是否已经跑过（第一次升级到带改名功能的版本时，把库里已有的脏名字补整一遍）。
     * 只跑一次：跑过就落闸门，之后只有新的下载完成事件会触发整理。
     */
    fun namingCatchUpDone(): Boolean = prefs.getBoolean("naming_catchup_v1", false)

    fun setNamingCatchUpDone(value: Boolean) {
        prefs.edit().putBoolean("naming_catchup_v1", value).apply()
    }
}

object NetworkStatusMonitor {

    private val _current = MutableStateFlow(NetworkKind.WIFI)
    val current: StateFlow<NetworkKind> = _current.asStateFlow()

    private var connectivityManager: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val handler = Handler(Looper.getMainLooper())

    /** 供回调之外的代码同步取当前网络类型。 */
    fun currentKind(): NetworkKind = _current.value

    @Synchronized
    fun start(context: Context) {
        if (connectivityManager != null) {
            recompute()
            return
        }
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            _current.value = NetworkKind.NONE
            return
        }
        connectivityManager = cm
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = recompute()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = recompute()
            override fun onLost(network: Network) = recompute()
        }
        callback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb, handler) }
        recompute()
    }

    @Synchronized
    fun stop() {
        val cm = connectivityManager ?: return
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
        connectivityManager = null
    }

    private fun recompute() {
        val cm = connectivityManager ?: return
        _current.value = kindOf(cm.getNetworkCapabilities(cm.activeNetwork))
    }

    private fun kindOf(capabilities: NetworkCapabilities?): NetworkKind {
        if (capabilities == null) return NetworkKind.NONE
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.WIFI
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.WIFI
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.CELLULAR
            // VPN 等网络不暴露底层传输方式，但会带上「不计费」能力：按 WiFi 处理。
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> NetworkKind.WIFI
            // 其余未知传输但有互联网（如蓝牙共享）：按计费网络保守处理，跟移动数据共用开关。
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> NetworkKind.CELLULAR
            else -> NetworkKind.NONE
        }
    }
}
