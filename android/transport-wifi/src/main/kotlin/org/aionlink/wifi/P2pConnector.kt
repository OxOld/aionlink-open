package org.aionlink.wifi

import android.Manifest
import android.annotation.SuppressLint
import android.content.*
import android.content.pm.PackageManager
import android.net.MacAddress
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.net.wifi.p2p.*
import android.os.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.aionlink.iccoa.ServerInfo
import org.aionlink.iccoa.validUnicastMac
import org.aionlink.iccoa.PlatformP2pAddress
import org.aionlink.iccoa.AddressDisclosure
import org.aionlink.iccoa.NetworkMode
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

enum class NetworkStage { IDLE, PREPARING, READY, CONNECTING, CONNECTED, ERROR, CANCELLED }
data class P2pStatus(val stage: NetworkStage = NetworkStage.IDLE, val message: String = "网络未准备", val mode: NetworkMode? = null) {
    val busy get() = stage in setOf(NetworkStage.PREPARING, NetworkStage.CONNECTING)
    val handoffActive get() = stage in setOf(NetworkStage.CONNECTING, NetworkStage.CONNECTED)
}
enum class AuthProbeStage { IDLE, RUNNING, FINISHED, UNAVAILABLE, CANCELLED }
data class AuthProbeStatus(val stage: AuthProbeStage = AuthProbeStage.IDLE, val detail: String = "未检查", val elapsedMs: Long? = null) {
    val busy get() = stage == AuthProbeStage.RUNNING
}
data class AuthExchangeStatus(val stage: AuthProbeStage = AuthProbeStage.IDLE, val detail: String = "未开始") {
    val busy get() = stage == AuthProbeStage.RUNNING
}
class LocalP2p(val platformAddress: PlatformP2pAddress, val supports5Ghz: Boolean) {
    val address get() = platformAddress.realValueOrNull()
    override fun toString() = "LocalP2p(redacted)"
}

/** Public Wi-Fi Direct APIs only. Never changes global Wi-Fi mode or removes preexisting groups. */
@SuppressLint("MissingPermission")
class P2pConnector(context: Context) {
    private val context = context.applicationContext
    private val manager = context.getSystemService(WifiP2pManager::class.java)
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private var apCallback: ConnectivityManager.NetworkCallback? = null
    private var apNetwork: Network? = null
    val systemWifiHandoff get() = mutable.value.handoffActive
    private val handler = Handler(Looper.getMainLooper())
    private var channel: WifiP2pManager.Channel? = null
    private var generation = 0
    private var timeout: Runnable? = null
    private var registered = false
    private class Target(val ssid: String, val mac: String)
    private var target: Target? = null
    private var submitted = false
    private var ownedGroup = false
    private class VerifiedEndpoint(val address: InetAddress, val interfaceName: String)
    private var verifiedEndpoint: VerifiedEndpoint? = null
    private var probeSocket: Socket? = null
    private var probeGeneration = 0
    private var exchangeTimeout: Runnable? = null
    /** Receives the group address and a session-key copy before AuthConfirm; the receiver owns and wipes the key. */
    var onSessionAuthenticated: ((java.net.Inet4Address, ByteArray) -> Unit)? = null
    private val mutableExchange = MutableStateFlow(AuthExchangeStatus())
    val authExchange = mutableExchange.asStateFlow()
    private val mutableProbe = MutableStateFlow(AuthProbeStatus())
    val authProbe = mutableProbe.asStateFlow()
    var lastAuthProbe: AuthProbeStatus? = null
        private set
    var authProbeCount: Int = 0
        private set
    private fun finishProbe(status: AuthProbeStatus) { lastAuthProbe = status; mutableProbe.value = status }
    private val mutable = MutableStateFlow(P2pStatus())
    val state = mutable.asStateFlow()
    fun requiredPermissions() = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    fun hasPermissions() = requiredPermissions().all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    private fun publish(stage: NetworkStage, message: String) { mutable.value = P2pStatus(stage, message, mutable.value.mode) }
    private fun action(ticket: Int, success: () -> Unit) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() { if (ticket == generation) success() }
        override fun onFailure(reason: Int) {
            if (ticket != generation) return
            val detail = when (reason) {
                WifiP2pManager.BUSY -> "BUSY；Android 正忙，请稍后重试"
                WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED；功能不可用"
                WifiP2pManager.ERROR -> "ERROR；Android 内部错误"
                else -> "错误码 $reason"
            }
            fail("Wi-Fi Direct 未启动操作：$detail")
        }
    }
    fun prepare(onReady: (LocalP2p) -> Unit) {
        stop()
        mutableProbe.value = AuthProbeStatus()
        if (!hasPermissions()) { fail("缺少附近 Wi-Fi 设备权限"); return }
        if (wifi?.isWifiEnabled != true || manager == null) { fail("请开启 Wi-Fi 以准备连接"); return }
        val ticket = generation
        mutable.value = P2pStatus(NetworkStage.PREPARING, "Solicitando identidad Wi-Fi Direct a Android")
        arm(10000, "Android 未及时返回 P2P 数据")
        try {
            val connection = manager.initialize(context, Looper.getMainLooper()) {
                if (ticket == generation) fail("Android 关闭了 Wi-Fi Direct 通道")
            }
            channel = connection
            if (connection == null) { fail("Wi-Fi Direct 不可用"); return }
            manager.requestGroupInfo(connection) { existing ->
                if (ticket != generation) return@requestGroupInfo
                if (existing != null) { fail("已存在一个 Wi-Fi Direct 组。请先结束它再连接 AionLink"); return@requestGroupInfo }
                try {
                    manager.requestDeviceInfo(connection) { device ->
                        if (ticket != generation) return@requestDeviceInfo
                        val address = device?.deviceAddress
                        val identity = PlatformP2pAddress.fromPlatform(address)
                        disarm()
                        publish(NetworkStage.READY, when (identity.disclosure) {
                            AddressDisclosure.AVAILABLE -> "本地 P2P 身份已准备好；尚无远程连接"
                            AddressDisclosure.ANDROID_ANONYMIZED -> "Android 返回了匿名数据；仅在授权同意后可进行实验"
                            AddressDisclosure.UNAVAILABLE -> "Android 未返回可用的 P2P 元数据"
                        })
                        onReady(LocalP2p(identity, wifi.is5GHzBandSupported))
                    }
                } catch (_: SecurityException) { fail("Wi-Fi 权限被撤销") }
            }
        } catch (_: SecurityException) { fail("Wi-Fi 权限待授予") }
        catch (_: IllegalStateException) { fail("Wi-Fi Direct 不可用") }
    }
    fun connect(info: ServerInfo) {
        val connection = channel
        val radio = manager
        if (connection == null || radio == null || mutable.value.stage != NetworkStage.READY) {
            fail("P2P 准备已不可用"); return
        }
        val ticket = generation
        mutable.value = mutable.value.copy(mode = info.mode)
        if (info.mode == NetworkMode.ACCESS_POINT) { connectAccessPoint(info, ticket); return }
        target = Target(info.ssid, info.mac)
        publish(NetworkStage.CONNECTING, "正在请求接收端的 Wi-Fi Direct 网络；如出现 Android 弹窗请确认")
        arm(45000, "45 秒内未能建立 Wi-Fi Direct 网络")
        try {
            val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter)
            registered = true
            val config = WifiP2pConfig.Builder().setDeviceAddress(MacAddress.fromString(info.mac))
                .setNetworkName(info.ssid).setPassphrase(info.passphrase)
                .setGroupOperatingFrequency(info.frequency).enablePersistentMode(false).build()
            submitted = true
            radio.connect(connection, config, action(ticket) { checkConnection(ticket) })
        } catch (_: SecurityException) { fail("Wi-Fi 权限被撤销") }
        catch (_: IllegalArgumentException) { fail("Android 不支持收到的 P2P 参数；内容已省略") }
        catch (_: IllegalStateException) { fail("Wi-Fi Direct 不可用") }
    }
    private fun connectAccessPoint(info: ServerInfo, ticket: Int) {
        val service = connectivity ?: return fail("网络服务不可用")
        publish(NetworkStage.CONNECTING, "接收端指示为 AP 模式；请接受 Android 请求的 Wi-Fi 连接")
        arm(45000, "45 秒内未获取到接收端的 AP 网络")
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (ticket != generation || apCallback !== this) return
                apNetwork = network; disarm()
                publish(NetworkStage.CONNECTED, "Android 已授予该接收端请求的 AP 网络。ICCOA 认证待完成")
            }
            override fun onUnavailable() {
                if (ticket == generation && apCallback === this) fail("Android 未授权或无法获取所请求的 AP 网络")
            }
            override fun onLost(network: Network) {
                if (ticket == generation && apCallback === this && apNetwork == network) fail("已授予的 AP 网络已断开")
            }
        }
        apCallback = callback
        try { service.requestNetwork(accessPointRequest(info), callback, handler, 45000) }
        catch (_: SecurityException) { fail("Android 未授权 AP 网络请求") }
        catch (_: IllegalArgumentException) { fail("不支持 AP 网络参数；内容已省略") }
        catch (_: IllegalStateException) { fail("AP 网络请求不可用") }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Ignore intent extras; ask the platform for the current group instead.
            if (intent.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) checkConnection(generation)
        }
    }
    private fun checkConnection(ticket: Int) {
        val radio = manager ?: return
        val connection = channel ?: return
        if (mutable.value.stage !in setOf(NetworkStage.CONNECTING, NetworkStage.CONNECTED)) return
        try {
            radio.requestConnectionInfo(connection) { link ->
                if (ticket != generation) return@requestConnectionInfo
                if (!link.groupFormed) {
                    if (mutable.value.stage == NetworkStage.CONNECTED) fail("接收端网络已断开")
                    return@requestConnectionInfo
                }
                try {
                    radio.requestGroupInfo(connection) { group ->
                        if (ticket != generation) return@requestGroupInfo
                        val expected = target ?: return@requestGroupInfo
                        if (group == null || link.isGroupOwner || group.networkName != expected.ssid ||
                            group.owner?.deviceAddress?.equals(expected.mac, true) != true) {
                            fail("已形成的组与所选接收端不一致；不判定为已连接")
                            return@requestGroupInfo
                        }
                        ownedGroup = true
                        val ownerAddress = link.groupOwnerAddress
                        val interfaceName = group.`interface`
                        verifiedEndpoint = if (ownerAddress != null && !ownerAddress.isAnyLocalAddress &&
                            !ownerAddress.isLoopbackAddress && !ownerAddress.isMulticastAddress && !interfaceName.isNullOrBlank())
                            VerifiedEndpoint(ownerAddress, interfaceName) else null
                        disarm()
                        publish(NetworkStage.CONNECTED, "接收端网络已连接。ICCOA 认证与投屏待完成")
                    }
                } catch (_: SecurityException) { fail("Wi-Fi 权限被撤销") }
            }
        } catch (_: SecurityException) { fail("Wi-Fi 权限被撤销") }
    }
    private fun arm(ms: Long, message: String) {
        disarm()
        val ticket = generation
        timeout = Runnable { if (ticket == generation) fail(message) }.also { handler.postDelayed(it, ms) }
    }
    private fun disarm() { timeout?.let(handler::removeCallbacks); timeout = null }
    /** Explicit user action, restricted to the selected, verified P2P group. */
    fun probeAuthChannel() {
        if (mutableProbe.value.busy || mutableExchange.value.busy) return
        authProbeCount++
        if (mutable.value.stage != NetworkStage.CONNECTED || mutable.value.mode != NetworkMode.P2P) {
            finishProbe(AuthProbeStatus(AuthProbeStage.UNAVAILABLE, "接收端 P2P 未连接"))
            return
        }
        val endpoint = verifiedEndpoint
        if (endpoint == null) {
            finishProbe(AuthProbeStatus(AuthProbeStage.UNAVAILABLE, "Android 未提供组的地址和接口"))
            return
        }
        val service = connectivity
        if (service == null) {
            finishProbe(AuthProbeStatus(AuthProbeStage.UNAVAILABLE, "网络服务不可用"))
            return
        }
        val matchedNetwork = try {
            @Suppress("DEPRECATION")
            service.allNetworks.firstOrNull { service.getLinkProperties(it)?.interfaceName == endpoint.interfaceName }
        } catch (_: SecurityException) { null }
        val sourceAddress = if (matchedNetwork == null) try {
            val interfaceInfo = NetworkInterface.getByName(endpoint.interfaceName)
            val candidates = interfaceInfo?.interfaceAddresses?.mapNotNull {
                it.address?.let { address -> P2pSourceAddress.Candidate(address, it.networkPrefixLength.toInt()) }
            } ?: emptyList()
            P2pSourceAddress.select(endpoint.address, candidates)
        } catch (_: java.net.SocketException) { null } catch (_: SecurityException) { null }
        else null
        if (matchedNetwork == null && sourceAddress == null) {
            finishProbe(AuthProbeStatus(AuthProbeStage.UNAVAILABLE, "既没有 P2P Network，也没有该组接口的唯一本地地址"))
            return
        }
        val routeMode = if (matchedNetwork != null) "NETWORK" else "P2P_SOURCE"
        val ticket = ++probeGeneration
        val socket = Socket()
        probeSocket = socket
        mutableProbe.value = AuthProbeStatus(AuthProbeStage.RUNNING, "正在检查 TCP 通道；路由=$routeMode；不发送数据")
        val started = SystemClock.elapsedRealtime()
        Thread {
            val result = OneShotTcpProbe.check(socket, endpoint.address, 57209, 2500) {
                if (matchedNetwork != null) matchedNetwork.bindSocket(it)
                else it.bind(InetSocketAddress(sourceAddress!!, 0))
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            handler.post {
                if (ticket != probeGeneration) return@post
                probeSocket = null
                finishProbe(AuthProbeStatus(AuthProbeStage.FINISHED, "${result.name}; ruta=$routeMode", elapsed))
            }
        }.apply { name = "AionLink-auth-check"; isDaemon = true; start() }
    }
    /** Owner explicitly initiates one experimental AUTH request on the verified P2P group. */
    fun startAuthExchange(pin: ByteArray, clientId: ByteArray, model: String) {
        fun unavailable(detail: String) {
            pin.fill(0); clientId.fill(0)
            mutableExchange.value = AuthExchangeStatus(AuthProbeStage.UNAVAILABLE, detail)
        }
        if (mutableProbe.value.busy || mutableExchange.value.busy) { pin.fill(0); clientId.fill(0); return }
        val endpoint = verifiedEndpoint
        if (mutable.value.stage != NetworkStage.CONNECTED || mutable.value.mode != NetworkMode.P2P || endpoint == null) {
            unavailable("接收端 P2P 组不可用"); return
        }
        val service = connectivity ?: run { unavailable("网络服务不可用"); return }
        val matched = try {
            @Suppress("DEPRECATION")
            service.allNetworks.firstOrNull { service.getLinkProperties(it)?.interfaceName == endpoint.interfaceName }
        } catch (_: SecurityException) { null }
        val source = if (matched == null) try {
            val addresses = NetworkInterface.getByName(endpoint.interfaceName)?.interfaceAddresses?.mapNotNull {
                it.address?.let { address -> P2pSourceAddress.Candidate(address, it.networkPrefixLength.toInt()) }
            } ?: emptyList()
            P2pSourceAddress.select(endpoint.address, addresses)
        } catch (_: java.net.SocketException) { null } catch (_: SecurityException) { null } else null
        if (matched == null && source == null) { unavailable("P2P 路由不可用"); return }
        val ticket = ++probeGeneration
        val socket = Socket(); probeSocket = socket
        val route = if (matched != null) "NETWORK" else "P2P_SOURCE"
        mutableExchange.value = AuthExchangeStatus(AuthProbeStage.RUNNING, "Solicitud AUTH experimental; ruta=$route")
        val deadline = Runnable {
            if (ticket == probeGeneration && mutableExchange.value.busy) {
                probeGeneration++
                try { socket.close() } catch (_: java.io.IOException) { }
                probeSocket = null; exchangeTimeout = null
                mutableExchange.value = AuthExchangeStatus(AuthProbeStage.FINISHED, "TIMEOUT_TOTAL; ruta=$route")
            }
        }
        exchangeTimeout = deadline; handler.postDelayed(deadline, 10000)
        Thread {
            val result = ExperimentalAuthExchange.run(socket, endpoint.address, 57209, pin, clientId, model,
                onAuthenticated = { local, key -> onSessionAuthenticated?.invoke(local, key) ?: key.fill(0) }) {
                if (matched != null) matched.bindSocket(it) else it.bind(InetSocketAddress(source!!, 0))
            }
            handler.post {
                if (ticket != probeGeneration) return@post
                handler.removeCallbacks(deadline); exchangeTimeout = null; probeSocket = null
                mutableExchange.value = AuthExchangeStatus(AuthProbeStage.FINISHED, "$result；路由=$route；会话未确认")
            }
        }.apply { name = "AionLink-auth-request"; isDaemon = true; start() }
    }
    private fun fail(message: String) { release(); publish(NetworkStage.ERROR, message) }
    fun stop(reason: String = "AionLink 的准备/网络已停止") {
        val wasActive = mutable.value.stage !in setOf(NetworkStage.IDLE, NetworkStage.ERROR, NetworkStage.CANCELLED)
        release()
        if (wasActive) publish(NetworkStage.CANCELLED, reason)
    }
    private fun release() {
        generation++
        probeGeneration++
        exchangeTimeout?.let(handler::removeCallbacks); exchangeTimeout = null
        try { probeSocket?.close() } catch (_: java.io.IOException) { }
        probeSocket = null
        if (mutableProbe.value.busy) finishProbe(AuthProbeStatus(AuthProbeStage.CANCELLED, "网络或尝试已停止"))
        if (mutableExchange.value.busy) mutableExchange.value = AuthExchangeStatus(AuthProbeStage.CANCELLED, "网络或尝试已停止")
        verifiedEndpoint = null
        disarm()
        val callback = apCallback; apCallback = null; apNetwork = null
        if (callback != null) try { connectivity?.unregisterNetworkCallback(callback) }
        catch (_: IllegalArgumentException) { }
        catch (_: SecurityException) { }
        if (registered) { context.unregisterReceiver(receiver); registered = false }
        val connection = channel
        try {
            if (connection != null && submitted) manager?.cancelConnect(connection, null)
            if (connection != null && ownedGroup) manager?.removeGroup(connection, null)
        } catch (_: SecurityException) { }
        // Closing our channel does not remove unrelated groups or change Wi-Fi settings.
        connection?.close(); channel = null
        target = null; submitted = false; ownedGroup = false
    }
}
