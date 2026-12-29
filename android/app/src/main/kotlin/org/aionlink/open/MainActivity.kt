package org.aionlink.open

import android.app.Application
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.aionlink.bluetooth.BluetoothDiscovery
import org.aionlink.bluetooth.GattInspector
import org.aionlink.bluetooth.BleNegotiator
import org.aionlink.iccoa.ClientInfo
import org.aionlink.iccoa.AddressDisclosure
import org.aionlink.iccoa.NormalLinkReadiness
import org.aionlink.iccoa.normalLinkReadiness
import org.aionlink.wifi.LocalP2p
import org.aionlink.wifi.P2pConnector
import org.aionlink.wifi.NetworkStage
import org.aionlink.core.*
import org.aionlink.iccoa.ICCOAProtocolAdapter
import org.aionlink.iccoa.GattStage
import org.aionlink.vehicles.VehicleProfiles
import org.aionlink.usb.UsbAccessoryClient

class DiagnosticsViewModel(application: Application) : AndroidViewModel(application) {
    val discovery = BluetoothDiscovery(application)
    val gatt = GattInspector(application)
    val bootstrap = BleNegotiator(application)
    val network = P2pConnector(application)
    val session = SessionCoordinator(ICCOAProtocolAdapter())
    private val mutableEvents = MutableStateFlow(listOf("已启动调查客户端。兼容性未经验证。"))
    val events = mutableEvents.asStateFlow()
    val usb = UsbAccessoryClient(application, ::event)
    val savings = PhoneSavings(application, ::event)
    val projection = ProjectionSession(application, savings, ::event)
    private var displayProbe: OwnDisplayProbe? = null
    private val virtualProbeJournal = VirtualProbeJournal(application)
    private val probeEnd = Runnable { stopDisplayProbe() }
    private val probeHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val mutableProbeRunning = MutableStateFlow(false)
    val probeRunning = mutableProbeRunning.asStateFlow()
    /** Local test without the car: lets the owner lock the phone and read in the export whether frames continue. */
    fun startDisplayProbe() {
        if (displayProbe != null || VirtualProbeService.running.value) return
        if (projection.active || ProjectionService.captureReady) {
            event("在启动本地探头之前，请停止投影和采集。")
            return
        }
        // Long enough for several reports with the phone locked: a brief lock says little.
        try {
            displayProbe = OwnDisplayProbe(getApplication(), onReport = ::event)
            displayProbe?.start()
            mutableProbeRunning.value = true
            event("本地探测已启动，最长持续 11 分钟；请关闭屏幕，然后导出诊断结果。")
            probeHandler.postDelayed(probeEnd, 11 * 60_000L)
        } catch (error: RuntimeException) {
            displayProbe?.close(); displayProbe = null
            event("自有屏幕探头故障：${error.javaClass.simpleName}")
        }
    }
    fun stopDisplayProbe() {
        stopOwnDisplayProbe()
        VirtualProbeService.stop(getApplication())
    }
    /** The activity-bound probe only; the foreground-service probe deliberately outlives the ViewModel. */
    private fun stopOwnDisplayProbe() {
        probeHandler.removeCallbacks(probeEnd)
        displayProbe?.let { event("专用屏幕探头已完成；视图=${it.framesRendered}；直接绘图=${it.framesDrawn}；编码器帧数=${it.framesSubmitted}；H264=${it.framesEncoded}；H264 时钟未递增=${it.timestampRegressions}"); it.close() }
        displayProbe = null
        mutableProbeRunning.value = false
    }
    private var headunitDisplay: CarModeDisplay? = null
    private var headunitPreviewBridge: HeadunitSurfaceBridge? = null
    private var headunitPreviewAudio: BridgeAudio? = null
    private val mutableHeadunitPreview = MutableStateFlow(false)
    val headunitPreview = mutableHeadunitPreview.asStateFlow()

    /**
     * Without the car: Open Headunit on AionLink's 1920x960 virtual display, encoded into an in-memory TS/RTP sink.
     * Reports frames every 5 s so the owner (or ADB) can see whether Android Auto renders there, also with the screen off.
     */
    fun startHeadunitPreview(activity: android.content.Context) {
        if (headunitDisplay != null || projection.active) { event("Android Auto 本地测试未启动：存在另一个活动会话"); return }
        val units = java.util.concurrent.atomic.AtomicLong()
        val streamer = org.aionlink.projection.TsRtpStreamer({ }, audio = true)
        val peak = java.util.concurrent.atomic.AtomicInteger(-1)
        try {
            // Same bitrate as a car session in car mode, so the test measures what the car receives.
            val display = CarModeDisplay(getApplication(), 1920, 960, 30, org.aionlink.projection.WfdFormats.relayBitrate(1920, 960, 30),
                onAccessUnit = { unit, pts, key -> units.incrementAndGet(); synchronized(streamer) { streamer.onAccessUnit(unit, pts, key) } },
                onError = { error -> probeHandler.post { event("Android Auto 测试：错误 $error"); stopHeadunitPreview() } },
                externalContent = true, onNote = { note -> probeHandler.post { event("Android Auto 测试：$note") } })
            display.start()
            headunitDisplay = display
            mutableHeadunitPreview.value = true
            CarModeService.start(getApplication())
            val input = display.externalInputSurface() ?: error("缺少编码器表面")
            event("Android Auto 本地测试：无虚拟屏幕的 Surface Bridge")
            val sound = try {
                BridgeAudio({ frame, pts -> synchronized(streamer) { streamer.onAudioFrame(frame, pts) } },
                    { error -> probeHandler.post { event("Android Auto 测试：桥接音频已停止：$error") } },
                    onLevel = { peak.set(it) }).also { headunitPreviewAudio = it; it.start() }
            } catch (error: Exception) { event("Android Auto 测试：桥接音频未启动：${error.javaClass.simpleName}"); null }
            HeadunitSurfaceBridge(getApplication(), input, sound) { result -> event("Android Auto 测试：$result") }
                .also { headunitPreviewBridge = it; it.start() }
            var last = 0L
            val tick = object : Runnable {
                override fun run() {
                    if (headunitDisplay !== display) return
                    val now = units.get()
                    val power = getApplication<Application>().getSystemService(android.os.PowerManager::class.java)
                    event("Android Auto 测试：H264 在 5 秒内=${now - last}；总计=$now；中继帧数=${display.relayedFrames}；数据报=${streamer.datagramsSent}；交互式屏幕=${power.isInteractive}；" +
                        "音频桥接=${(headunitPreviewAudio?.bytesReceived ?: 0) / 1024} KiB，AAC=${streamer.audioFrames}，峰值=${peak.get()}%")
                    last = now
                    probeHandler.postDelayed(this, 5000)
                }
            }
            probeHandler.postDelayed(tick, 5000)
        } catch (error: Exception) {
            headunitPreviewAudio?.close(); headunitPreviewAudio = null
            headunitDisplay?.close(); headunitDisplay = null; mutableHeadunitPreview.value = false
            event("Android Auto 本地测试失败：${error.javaClass.simpleName}")
        }
    }

    /** Sends the same bridge key a steering-wheel "next" would, so the key path can be checked without the car. */
    fun testHeadunitKey() {
        val bridge = headunitPreviewBridge ?: return
        val next = org.aionlink.projection.CarKeys.KEYCODE_MEDIA_NEXT
        val sent = bridge.key(0, next) && bridge.key(1, next)
        event("Android Auto 测试：下一键 ${if (sent) "enviada por el puente" else "no enviada (puente sin conexión)"}")
    }

    fun stopHeadunitPreview() {
        headunitPreviewBridge?.close(); headunitPreviewBridge = null
        headunitPreviewAudio?.close(); headunitPreviewAudio = null
        headunitDisplay?.close()
        headunitDisplay = null
        if (mutableHeadunitPreview.value) { CarModeService.stop(getApplication()); event("Android Auto 本地测试已停止") }
        mutableHeadunitPreview.value = false
    }

    /** The virtual-display probe lives in a foreground service so it keeps running with the screen off. */
    fun startVirtualDisplayProbe() {
        if (displayProbe != null || VirtualProbeService.running.value) return
        if (projection.active || ProjectionService.captureReady) {
            event("在启动本地探头之前，请停止投影和采集。")
            return
        }
        VirtualProbeService.onReport = { message -> probeHandler.post { event(message) } }
        VirtualProbeService.start(getApplication())
        event("1920x960 虚拟屏幕探针已在前台启动；最长 12 分钟；不是 DeX，也不传输到车载系统")
    }
    fun captureGranted(resultCode: Int, data: android.content.Intent?) {
        if (resultCode != android.app.Activity.RESULT_OK || data == null) { event("截屏未授权"); return }
        ProjectionService.start(getApplication(), resultCode, data)
        event("已授权本次会话的截屏；将在车机发送 PLAY 后使用")
    }
    fun event(message: String) {
        // Events are already anonymized for export; mirroring them to the local log lets ADB follow a test.
        android.util.Log.i("AionLink", message)
        val next = mutableEvents.value + "${java.time.Instant.now()} $message"
        droppedEvents += (next.size - 500).coerceAtLeast(0)
        mutableEvents.value = next.takeLast(500)
    }
    private val exportCapture = DiagnosticExport()
    private val mutablePinRequest = MutableStateFlow<String?>(null)
    val pinRequest = mutablePinRequest.asStateFlow()
    private val mutableCodeReadiness = MutableStateFlow(CodeReadiness.IDLE)
    val codeReadiness = mutableCodeReadiness.asStateFlow()
    private val runId = java.util.UUID.randomUUID().toString().take(8)
    private var droppedEvents = 0
    private val mutableConnectionNotice = MutableStateFlow("在输入代码之前，请检查要求")
    val connectionNotice = mutableConnectionNotice.asStateFlow()
    private class Prepared(val peerId: String, val local: LocalP2p)
    private var prepared: Prepared? = null
    private var attemptNumber = 0
    private val pendingAutoPin = PendingAuthCode()
    private val autoAuthExpiry = Runnable { clearAutoAuth("自动身份验证在连接前已过期") }
    private fun clearAutoAuth(reason: String? = null) {
        prepareHandler.removeCallbacks(autoAuthExpiry)
        if (!pendingAutoPin.clear()) return
        if (reason != null) event(reason)
    }
    private val prepareHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val backgroundExpiry = Runnable { stopAll("后台连接最长等待时间已过（50 秒）") }
    private val prepareExpiry = Runnable { cancelPrepared("输入验证码的准备已过期") }
    private fun operationBusy() = bootstrap.state.value.busy || network.state.value.busy || usb.state.value.busy ||
        network.authProbe.value.busy || network.authExchange.value.busy ||
        gatt.state.value.stage in setOf(GattStage.CONNECTING, GattStage.LINK_CONNECTED, GattStage.DISCOVERING_SERVICES)
    fun captureExport(): Boolean {
        if (operationBusy()) { event("导出已暂停：请等待结果或点击“停止”"); return false }
        event("请求的导出：Android 选择器之前的快照")
        exportCapture.capture { export() }
        return true
    }
    fun consumeExport() = exportCapture.consume()
    fun scan(iccoaOnly: Boolean = true) {
        clearAutoAuth("由于新搜索，自动预授权已取消"); cancelPrepared(); gatt.cancel(); bootstrap.cancel("新搜索"); network.stop("新搜索")
        discovery.stop()
        session.startDiscovery(); event("模式：${if (iccoaOnly) "ICCOA FCFB" else "general Classic/BLE"}"); event("用户请求的蓝牙发现")
        discovery.start(iccoaOnly) { error ->
            if (error != null) { session.transportError(); event(error) }
            else { session.discoveryFinished(); event("Candidatos UUID: ${discovery.devices.value.count { it.recognizedServices.isNotEmpty() }}"); event("Descubrimiento finalizado: ${discovery.devices.value.size} observaciones") }
        }
    }
    fun stop() { stopAll("用户已停止") }
    private fun stopAll(reason: String) {
        prepareHandler.removeCallbacks(backgroundExpiry)
        clearAutoAuth("自动身份验证已取消：$reason")
        cancelPrepared(reason); discovery.stop(); gatt.cancel(); bootstrap.cancel(reason); network.stop(reason)
        projection.stop(reason)
        usb.stop(); session.disconnect(); event(reason)
    }
    fun inspect(peerId: String) {
        val peer = discovery.observedBleDevice(peerId)
        if (peer == null) { event("设备不可用；请重新搜索"); return }
        discovery.stop()
        event("已向临时 ID $peerId 请求 GATT 连接")
        gatt.inspect(peerId, peer) { result ->
            if (result.stage == GattStage.INSPECTED) {
                event("GATT 已检查并关闭：服务=${result.serviceCount}；UnionShare=${result.unionSharePresent}；无 ICCOA 会话")
            } else event("GATT 检查：${result.stage}；${result.error ?: "sin detalle"}")
        }
    }
    fun prepareConnection(peerId: String, readOnly: Boolean = false) {
        if (discovery.observedBleDevice(peerId) == null) { event("接收端不可用；请重新搜索"); return }
        cancelPrepared(); discovery.stop(); gatt.cancel(); bootstrap.reset()
        attemptNumber++; event("本地尝试 #$attemptNumber；模式=${if (readOnly) "READ_ONLY_NO_PIN" else "NORMAL_CLIENT_INFO"}")
        event(if (readOnly) "已请求阅读查询：不使用 PIN 码" else "在请求 PIN 码之前进行本地验证")
        mutableConnectionNotice.value = "正在检查本地 Wi-Fi Direct……"
        if (!readOnly) {
            mutableCodeReadiness.value = CodeReadiness.PREPARING
            mutablePinRequest.value = peerId
        }
        network.prepare { local ->
            if (readOnly) {
                mutableConnectionNotice.value = "无 PIN 码或 ClientInfo 的诊断查询；非身份验证"
                val peer = discovery.observedBleDevice(peerId)
                if (peer == null) { network.stop(); return@prepare }
                bootstrap.readAvailableServerInfo(peer) { info ->
                    event("ServerInfo 由 READ 获取；网络=${info.mode}；端口=${info.portStatus}；范围=${info.portRange}；无 ICCOA 会话")
                    network.connect(info)
                }
            } else if (local.platformAddress.disclosure == AddressDisclosure.UNAVAILABLE) {
                val message = "Android 未返回可用的本地 P2P 数据。如果没有该数据，将不会生成密钥，也不会发送密钥。"
                mutableCodeReadiness.value = CodeReadiness.BLOCKED
                mutableConnectionNotice.value = message; event(message); network.stop("本地条件不可用")
            } else {
                prepared = Prepared(peerId, local)
                val anonymous = local.platformAddress.disclosure == AddressDisclosure.ANDROID_ANONYMIZED
                mutableCodeReadiness.value = if (anonymous) CodeReadiness.ANONYMIZED_EXPERIMENT else CodeReadiness.READY
                mutablePinRequest.value = peerId
                mutableConnectionNotice.value = if (anonymous)
                    ANONYMIZED_EXPERIMENT_DETAIL
                    else "本地条件已就绪。请输入车机接收端上的代码"
                event("本地元数据：${local.platformAddress.disclosure}；值被省略")
                prepareHandler.postDelayed(prepareExpiry, 60000)
            }
        }
    }
    fun cancelPrepared(reason: String = "已取消输入验证码") {
        prepareHandler.removeCallbacks(prepareExpiry)
        val existed = prepared != null
        val hadDialog = mutablePinRequest.value != null
        val wasPreparing = mutableCodeReadiness.value == CodeReadiness.PREPARING
        prepared = null; mutablePinRequest.value = null; mutableCodeReadiness.value = CodeReadiness.IDLE
        if (existed || hadDialog) network.stop(reason)
        if (existed || wasPreparing) { mutableConnectionNotice.value = reason; event(reason) }
    }
    fun submitPin(pin: String, consentToAnonymized: Boolean, automaticAuth: Boolean) {
        val request = prepared ?: return
        // Without capture the car receives no video and closes the session after about 10 s, showing an error.
        if (automaticAuth && !ProjectionService.captureReady && !projection.quality.carMode.value) {
            cancelPrepared(if (displayProbe != null || VirtualProbeService.running.value)
                "连接未启动：正在进行本地测试。请停止该测试，点击“准备屏幕和音频录制”，然后重新连接。"
                else "连接未启动：每次连接前，请点击“准备屏幕截图和录音”。未向车辆发送任何内容")
            return
        }
        val disclosure = request.local.platformAddress.disclosure
        val permitted = disclosure == AddressDisclosure.AVAILABLE && mutableCodeReadiness.value == CodeReadiness.READY ||
            disclosure == AddressDisclosure.ANDROID_ANONYMIZED && mutableCodeReadiness.value == CodeReadiness.ANONYMIZED_EXPERIMENT && consentToAnonymized
        if (!permitted || network.state.value.stage != NetworkStage.READY) {
            cancelPrepared("网络准备已不再可用；代码已弃用")
            return
        }
        prepareHandler.removeCallbacks(prepareExpiry)
        prepared = null; mutablePinRequest.value = null; mutableCodeReadiness.value = CodeReadiness.IDLE
        val peer = discovery.observedBleDevice(request.peerId)
        if (peer == null || disclosure == AddressDisclosure.UNAVAILABLE) { network.stop(); return }
        try {
            val preferences = getApplication<Application>().getSharedPreferences("own-client", 0)
            val id = preferences.getString("id", null) ?: java.util.UUID.randomUUID().toString().replace("-", "").take(6).also {
                preferences.edit().putString("id", it).apply()
            }
            val hello = ClientInfo(id, Build.MODEL, pin, request.local.platformAddress, request.local.supports5Ghz, consentToAnonymized)
            mutableConnectionNotice.value = "正在尝试常规 ClientInfo；等待写入确认"
            event("本地身份=$disclosure；实验性同意=$consentToAnonymized；无地址值")
            event("PIN 已提交到正常交换流程；值已省略，发送仍未确认")
            if (automaticAuth) {
                clearAutoAuth()
                pendingAutoPin.set(pin.toByteArray(Charsets.US_ASCII))
                prepareHandler.postDelayed(autoAuthExpiry, 60000)
                event("已授权本次尝试的自动身份验证；正在等待 P2P 网络；代码已省略")
            }
            bootstrap.start(peer, hello) { info ->
                mutableConnectionNotice.value = "已收到 BLE 响应；网络 ${info.mode}；端口=${info.portStatus}；身份验证待处理"
                event("在收到客户端信息后收到服务器信息；正在请求网络${info.mode}；端口=${info.portStatus}；范围=${info.portRange}")
                network.connect(info)
            }
        } catch (_: IllegalArgumentException) {
            clearAutoAuth("由于数据无效，自动身份验证已取消")
            network.stop(); mutableConnectionNotice.value = "ClientInfo 无效；未发送数据"
            event(mutableConnectionNotice.value)
        }
    }
    fun resumed() { prepareHandler.removeCallbacks(backgroundExpiry) }
    fun background() {
        if (projection.active) {
            discovery.stop(); gatt.cancel(); usb.stop()
            event("正在进行投影会话；在后台保留，直至停止")
        } else if (preserveBackgroundHandoff(bootstrap.state.value.busy, network.systemWifiHandoff)) {
            discovery.stop(); gatt.cancel(); usb.stop()
            event("BLE 连接或网络正在进行中；在后台保留长达 50 秒，无 ICCOA 会话")
            prepareHandler.removeCallbacks(backgroundExpiry)
            prepareHandler.postDelayed(backgroundExpiry, 50000)
        } else stopAll("后台活动（可能包括文件选择器或应用程序切换）")
    }
    fun denied() { session.permissionDenied(); event("发现权限被拒绝") }
    fun sendExperimentalAuth(pin: String) = sendExperimentalAuthBytes(pin.toByteArray(Charsets.US_ASCII))
    private fun sendExperimentalAuthBytes(pin: ByteArray) {
        val preferences = getApplication<Application>().getSharedPreferences("own-client", 0)
        val id = preferences.getString("id", null)
        if (id == null) { pin.fill(0); event("尝试没有本地身份；AUTH 请求未发起"); return }
        network.startAuthExchange(pin, id.toByteArray(Charsets.US_ASCII), Build.MODEL)
    }
    fun export(): String = buildString {
        appendLine("AionLink Open 0.41.0-research")
        appendLine("UTC 快照：${java.time.Instant.now()}；在文件选择器之前捕获")
        appendLine("Android API ${Build.VERSION.SDK_INT}")
        appendLine("状态：${session.state.value}")
        appendLine("权限：${discovery.hasPermissions()}")
        appendLine("主动搜索：${discovery.isScanning.value}")
        appendLine("ICCOA：未验证会话")
        appendLine("当前观察值：${discovery.devices.value.size}（不等于唯一设备数）")
        appendLine("本地进程：$runId；事件=${mutableEvents.value.size}；已省略的先前事件=$droppedEvents")
        appendLine("表单：${mutableCodeReadiness.value}；可见请求=${mutablePinRequest.value != null}；省略的键值")
        appendLine("本地尝试：$attemptNumber")
        appendLine("Candidatos UUID: ${discovery.devices.value.count { it.recognizedServices.isNotEmpty() }}")
        discovery.devices.value.forEach { peer ->
            appendLine("临时 ID=${peer.id}；传输=${peer.transport}；RSSI=${peer.rssi}；可连接=${peer.connectable}；已通告服务=${peer.observedServiceCount}")
            appendLine("静态 UUID 指示=${peer.recognizedServices.sorted().joinToString().ifEmpty { "ninguno" } }；兼容性=未知")
        }
        appendLine("不包括姓名、MAC 地址、PIN 码或原始广告数据。")
        val inspection = gatt.state.value
        appendLine("最近一次 GATT 检查：${inspection.stage}；临时 ID=${inspection.peerId}；服务=${inspection.serviceCount}；UnionShare=${inspection.unionSharePresent}；代码=${inspection.statusCode}")
        inspection.knownCharacteristics.forEach {
            appendLine("已知特征=${it.uuid}；属性=${it.properties}；未读取数值")
        }
        appendLine("GATT 结果不等于 ICCOA 会话；检查链接在结束时关闭。")
        val negotiation = bootstrap.state.value
        appendLine("Intercambio BLE: ${negotiation.stage}; MTU=${negotiation.mtu}; enviados=${negotiation.bytesSent}; recibidos=${negotiation.bytesReceived}")
        appendLine("交换模式=${negotiation.mode}；确认写入=${negotiation.writeConfirmed}")
        appendLine("Intercambio detalle=${negotiation.message}")
        appendLine("Preparaci\u00f3n: ${mutableConnectionNotice.value}")
        appendLine("网络：${network.state.value.stage}；模式=${network.state.value.mode}；${network.state.value.message}")
        appendLine("TCP AUTH 测试：${network.authProbe.value.stage}；结果 = ${network.authProbe.value.detail}；持续时间（毫秒）= ${network.authProbe.value.elapsedMs}；无负载")
        appendLine("此过程中的 TCP AUTH 测试：${network.authProbeCount}；最后保留的结果=${network.lastAuthProbe?.detail ?: "ninguno"}；持续时间（毫秒）=${network.lastAuthProbe?.elapsedMs}")
        appendLine("自动身份验证待处理：${pendingAutoPin.pending}；仅此一次尝试；代码已省略")
        appendLine("实验性 AUTH 请求：${network.authExchange.value.stage}；${network.authExchange.value.detail}；会话未确认")
        appendLine("PIN、MAC、SSID、PSK 和 ServerInfo 内容已省略。已连接的网络不涉及 ICCOA 身份验证。")
        val control = projection.control.value
        appendLine("控制通道：${control.stage}；已接收=${control.received}；已接收心跳信号=${control.heartbeatsReceived}；已发送=${control.heartbeatsSent}；ACK=${control.acksSent}；解密失败=${control.decryptFailures}；类别*1000+方法=${control.lastMethods}")
        appendLine("车辆配置：${control.carConfig}")
        val rtsp = projection.rtsp.value
        appendLine("RTSP WFD: ${rtsp.stage}; ${rtsp.detail}")
        appendLine("接收器 wfd_video_formats=${rtsp.sinkVideoFormats}")
        appendLine("接收器 wfd_client_rtp_ports=${rtsp.sinkRtpPorts}")
        appendLine("接收器其他参数 M3=${rtsp.sinkOther}")
        appendLine("接收器 wfd_audio_codecs=${rtsp.sinkAudioCodecs}；wfd_car_display_mode=${rtsp.carDisplayMode}")
        appendLine("接收器 wfd_uibc_capability=${rtsp.sinkUibc}")
        appendLine(projection.auxiliary.value)
        val video = projection.stream.value
        appendLine("投影模式：${if (projection.quality.carMode.value) "MODO COCHE (panel propio, pantalla apagada)" else "ESPEJO"}；" +
            "音乐/导航访问=${CarInfoListener.granted(getApplication())}；Android Auto 接收器=${OpenHeadunit.label(getApplication())}")
        appendLine("所选图像质量：${if (projection.quality.high.value) "ALTA (resolución de la pantalla del coche)" else "COMPATIBLE (1280x720)"}")
        appendLine("视频：${video.stage}；${video.detail}；单元=${video.accessUnits}；RTP 数据报=${video.datagrams}；准备就绪的捕获=${ProjectionService.projection != null}；帧/秒=${video.fps}；慢速写入=${video.slowWrites}")
        val captured = ProjectionService.observation.value
        appendLine("Android 截图：阶段=${captured.stage}；尺寸=${captured.width ?: "desconocido"}x${captured.height ?: "desconocido"}；可见=${captured.visible ?: "desconocido"}；未识别应用程序")
        appendLine("启动器：已激活=${savings.launcher.value}；水平=${savings.landscape.value}；已选应用=${CarLauncherActivity.chosenCount(getApplication())}")
        appendLine("省电：最低亮度=${savings.enabled.value}；设置权限=${savings.canWrite}；电池：${savings.summary()}")
        appendLine("音频：${video.audio}；AAC 帧数 = ${video.audioFrames}")
        val touch = projection.touch.value
        appendLine("UIBC 触摸：${touch.stage}；事件=${touch.events}；已应用=${touch.injected}；画面外=${touch.outside}；辅助功能已激活=${TouchInjectionService.instance != null}；无坐标")
        val cable = usb.state.value
        appendLine("USB：阶段=${cable.stage}；配件=${cable.accessories.size}；主机模式下的设备=${cable.hostDevices}；USB 报告的电源=${cable.usbPower}")
        cable.accessories.forEach { appendLine("临时附件=${it.id}；观察到的 ICCOA 标识符=${it.observedIccoa}；许可=${it.permission}") }
        appendLine("已接收的 USB =${cable.bytesRead}；帧数=${cable.frames}；已发送的实验请求=${cable.requestsSent}；已知端口=${cable.knownPorts.sorted()}")
        appendLine("USB 详情=${cable.message ?: "sin incidencias registradas"}")
        appendLine("不包括 USB 串行接口或有效载荷。USB 接口打开并不意味着 ICCOA 会话。")
        appendLine(virtualProbeJournal.snapshot())
        append(events.value.joinToString("\n"))
    }
    init {
        savings.restorePending()
        viewModelScope.launch { bootstrap.state.collect {
            event("Intercambio BLE: ${it.stage}; ${it.message}")
            if (it.stage in setOf(org.aionlink.bluetooth.BootstrapStage.ERROR, org.aionlink.bluetooth.BootstrapStage.CANCELLED) && bootstrap.state.value == it) {
                clearAutoAuth("由于 BLE 交换结束，自动身份验证已取消")
                if (network.state.value.stage == NetworkStage.READY) network.stop()
            }
        } }
        viewModelScope.launch { network.state.collect {
            event("网络：${it.stage}；${it.message}")
            // The car's network vanished during a session (typically: the owner left the car). Close everything so a
            // later connection does not meet a half-open session.
            if (it.stage == NetworkStage.ERROR && projection.active) stopAll("车机网络已丢失；会话已关闭")
            if (network.state.value == it && pendingAutoPin.pending) {
                if (it.stage == NetworkStage.CONNECTED && it.mode == org.aionlink.iccoa.NetworkMode.P2P) {
                    val pin = pendingAutoPin.take() ?: return@collect
                    prepareHandler.removeCallbacks(autoAuthExpiry)
                    event("P2P 网络已就绪；正在启动第 #$attemptNumber 次尝试的授权自动身份验证")
                    sendExperimentalAuthBytes(pin)
                } else if (it.stage in setOf(NetworkStage.ERROR, NetworkStage.CANCELLED) ||
                    (it.stage == NetworkStage.CONNECTED && it.mode != org.aionlink.iccoa.NetworkMode.P2P)) {
                    clearAutoAuth("自动身份验证已取消：P2P 网络不可用")
                }
            }
            if (it.stage == NetworkStage.ERROR && mutablePinRequest.value != null) {
                prepareHandler.removeCallbacks(prepareExpiry); prepared = null
                mutableCodeReadiness.value = CodeReadiness.BLOCKED
                mutableConnectionNotice.value = it.message
            }
        } }
        network.onSessionAuthenticated = { local, key -> projection.onAuthenticated(local, key) }
        viewModelScope.launch { network.authProbe.collect {
            event("TCP AUTH 测试：${it.stage}；${it.detail}；持续时间（毫秒）=${it.elapsedMs}；无有效载荷或 ICCOA 会话")
        } }
        viewModelScope.launch { network.authExchange.collect {
            event("实验性 AUTH 请求：${it.stage}；${it.detail}；会话未确认")
        } }
        viewModelScope.launch { discovery.devices.collect { devices ->
        if (devices.isNotEmpty() && session.state.value in setOf(ConnectionState.DISCOVERING, ConnectionState.DEVICE_FOUND)) session.deviceFound()
    } } }
    override fun onCleared() { stopHeadunitPreview(); stopOwnDisplayProbe(); VirtualProbeService.onReport = null; stopAll("ViewModel finalizado"); usb.close(); ProjectionService.stop(getApplication()) }
}

class MainActivity : ComponentActivity() {
    private lateinit var diagnostics: DiagnosticsViewModel
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        diagnostics = ViewModelProvider(this)[DiagnosticsViewModel::class.java]
        setContent { AionLinkTheme { AionLinkScreen(diagnostics) } }
    }
    override fun onResume() { super.onResume(); if (::diagnostics.isInitialized) diagnostics.let { it.resumed(); it.usb.refresh() } }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); diagnostics.usb.refresh() }
    override fun onStop() { if (::diagnostics.isInitialized) diagnostics.background(); super.onStop() }
}

@Composable fun AionLinkScreen(model: DiagnosticsViewModel = viewModel()) {
    val state by model.session.state.collectAsStateWithLifecycle()
    val devices by model.discovery.devices.collectAsStateWithLifecycle()
    val events by model.events.collectAsStateWithLifecycle()
    val scanning by model.discovery.isScanning.collectAsStateWithLifecycle()
    val inspection by model.gatt.state.collectAsStateWithLifecycle()
    val cable by model.usb.state.collectAsStateWithLifecycle()
    val negotiation by model.bootstrap.state.collectAsStateWithLifecycle()
    val network by model.network.state.collectAsStateWithLifecycle()
    val authProbe by model.network.authProbe.collectAsStateWithLifecycle()
    val authExchange by model.network.authExchange.collectAsStateWithLifecycle()
    val controlChannel by model.projection.control.collectAsStateWithLifecycle()
    val rtspSession by model.projection.rtsp.collectAsStateWithLifecycle()
    val videoStream by model.projection.stream.collectAsStateWithLifecycle()
    val touchState by model.projection.touch.collectAsStateWithLifecycle()
    val auxiliary by model.projection.auxiliary.collectAsStateWithLifecycle()
    val minBrightness by model.savings.enabled.collectAsStateWithLifecycle()
    val ownProbeRunning by model.probeRunning.collectAsStateWithLifecycle()
    val virtualProbeRunning by VirtualProbeService.running.collectAsStateWithLifecycle()
    val probeRunning = ownProbeRunning || virtualProbeRunning
    val carLauncher by model.savings.launcher.collectAsStateWithLifecycle()
    val highQuality by model.projection.quality.high.collectAsStateWithLifecycle()
    val carMode by model.projection.quality.carMode.collectAsStateWithLifecycle()
    val externalHeadunit by model.projection.quality.externalHeadunit.collectAsStateWithLifecycle()
    val headunitPreview by model.headunitPreview.collectAsStateWithLifecycle()
    val forceLandscape by model.savings.landscape.collectAsStateWithLifecycle()
    val captureObservation by ProjectionService.observation.collectAsStateWithLifecycle()
    val capture = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        model.captureGranted(result.resultCode, result.data)
    }
    val captureContext = androidx.compose.ui.platform.LocalContext.current
    val audioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        model.event(if (granted) "已授予录制播放的音频权限" else "音频权限被拒绝；将以无声模式播放。")
        val manager = captureContext.getSystemService(android.media.projection.MediaProjectionManager::class.java)
        capture.launch(manager.createScreenCaptureIntent())
    }
    val operationBusy = negotiation.busy || network.busy || authProbe.busy || authExchange.busy || cable.busy || inspection.stage in setOf(GattStage.CONNECTING, GattStage.LINK_CONNECTED, GattStage.DISCOVERING_SERVICES)
    val gattBusy = negotiation.busy || network.busy || network.stage == NetworkStage.CONNECTED || inspection.stage in setOf(GattStage.CONNECTING, GattStage.LINK_CONNECTED, GattStage.DISCOVERING_SERVICES)
    var showOthers by remember { mutableStateOf(false) }
    val candidates = devices.filter { it.recognizedServices.isNotEmpty() }
    var pendingPeer by remember { mutableStateOf<String?>(null) }
    val pendingConnect by model.pinRequest.collectAsStateWithLifecycle()
    val codeReadiness by model.codeReadiness.collectAsStateWithLifecycle()
    val connectionNotice by model.connectionNotice.collectAsStateWithLifecycle()
    val scroll = rememberScrollState()
    LaunchedEffect(connectionNotice) { scroll.animateScrollTo(0) }
    var pendingRead by remember { mutableStateOf<String?>(null) }
    var pendingAuthProbe by remember { mutableStateOf(false) }
    var pendingAuthExchange by remember { mutableStateOf(false) }
    var showCaptureGuide by remember { mutableStateOf(false) }
    var authorizedConnect by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val networkPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val request = authorizedConnect; authorizedConnect = null
        if (request != null && model.network.hasPermissions()) model.prepareConnection(request.first, request.second)
        else model.event("未授予 Wi-Fi 权限；未开始共享")
    }
    var pendingUsb by remember { mutableStateOf<Pair<String,Boolean>?>(null) }
    var requestedIccoaOnly by remember { mutableStateOf(true) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (model.discovery.hasPermissions()) model.scan(requestedIccoaOnly) else model.denied()
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val frozen = model.consumeExport()
        if (uri != null && frozen == null) {
            model.event("进程重建时截屏数据已丢失；请重新导出，文件未打开")
        } else if (uri != null && frozen != null) try {
            val stream = context.contentResolver.openOutputStream(uri) ?: error("无输出流")
            stream.bufferedWriter().use { writer -> writer.write(frozen) }
            model.event("已导出不含名称或蓝牙地址的选择器预诊断")
        } catch (_: Exception) { model.event("无法导出诊断结果") }

    }
    pendingPeer?.let { peerId ->
        AlertDialog(
            onDismissRequest = { pendingPeer = null },
            title = { Text("检查与您车辆的连接") },
            text = { Text("仅选择您停放的车辆。将打开一个 BLE 连接以发现服务，并在完成后关闭。不会发送 PIN 码或进行身份验证，且仍未进行投影。") },
            confirmButton = { TextButton(onClick = { pendingPeer = null; model.inspect(peerId) }) { Text("连接到我的车辆") } },
            dismissButton = { TextButton(onClick = { pendingPeer = null }) { Text("取消") } }
        )
    }
    if (pendingAuthProbe) AuthProbeDialog(
        onConfirm = { pendingAuthProbe = false; model.network.probeAuthChannel() },
        onDismiss = { pendingAuthProbe = false }
    )
    if (pendingAuthExchange) AuthExchangeDialog(onSubmit = { pin -> pendingAuthExchange = false; model.sendExperimentalAuth(pin) },
        onDismiss = { pendingAuthExchange = false })
    if (showCaptureGuide) CaptureAppGuide(onContinue = {
        showCaptureGuide = false
        audioPermission.launch(android.Manifest.permission.RECORD_AUDIO)
    }, onDismiss = { showCaptureGuide = false })
    pendingConnect?.let {
        ConnectionCodeDialog(codeReadiness, connectionNotice, onSubmit = model::submitPin,
            onClose = { model.cancelPrepared() })
    }
    pendingRead?.let { peerId ->
        AlertDialog(onDismissRequest = { pendingRead = null },
            title = { Text("查询我的车辆的诊断信息") },
            text = { Text("请确认这是您停放的车辆。将读取 ServerInfo 最多 15 秒，不使用 PIN 码，也不发送 ClientInfo。上述测试未获得响应。如果返回有效参数，系统将尝试建立您的网络；这不会对 ICCOA 进行身份验证。") },
            confirmButton = { TextButton(onClick = {
                pendingRead = null
                if (model.network.hasPermissions()) model.prepareConnection(peerId, true)
                else { authorizedConnect = peerId to true; networkPermission.launch(model.network.requiredPermissions()) }
            }) { Text("查询我的接收端") } },
            dismissButton = { TextButton(onClick = { pendingRead = null }) { Text("取消") } })
    }
    pendingUsb?.let { (id,bootstrap) ->
        AlertDialog(onDismissRequest = { pendingUsb = null },
            title = { Text(if (bootstrap) "Inicio USB experimental" else "打开 USB 配件") },
            text = { Text(if (bootstrap)
                "请确认该配件是您停放的车辆。将向三星发送两个通道请求，分别用于 RTSP 和 UIBC，并在 15 秒内读取响应。目前尚无身份验证或投影。尚未通过 AION 验证。"
                else "请确认这是您停放的车辆。如有必要，Android 将请求授权。AOA 通道将打开，系统将观察数据 15 秒，但不会发送消息。内容不会被保存。") },
            confirmButton = { TextButton(onClick = { pendingUsb = null; model.usb.request(id,bootstrap) }) { Text("继续使用我的车辆") } },
            dismissButton = { TextButton(onClick = { pendingUsb = null }) { Text("取消") } })
    }
    // Re-read permissions and services when the owner comes back from Android's settings.
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycle.addObserver(observer); onDispose { lifecycle.removeObserver(observer) }
    }
    val linkPermissions = remember { (model.discovery.requiredPermissions() + model.network.requiredPermissions()).distinct().toTypedArray() }
    val linkPermissionRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { resumeTick++ }
    val setup = remember(resumeTick, carMode, externalHeadunit) {
        buildList {
            add(SetupItem("蓝牙和附近设备", "查找车辆并创建 Wi-Fi Direct 网络",
                model.discovery.hasPermissions() && model.network.hasPermissions(), "允许") { linkPermissionRequest.launch(linkPermissions) })
            add(SetupItem("车机触控", "无障碍 → AionLink：触摸车载屏幕",
                TouchInjectionService.instance != null, "启用") {
                context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            })
            if (carMode && externalHeadunit) add(SetupItem("OpenHeadunit Lite", "在手机上接收 Android Auto 并投射到车机",
                OpenHeadunit.installed(context), null, null))
        }
    }
    val streaming = videoStream.stage == "STREAMING"
    val connecting = !streaming && (negotiation.busy || network.busy || pendingConnect != null || videoStream.stage == "STARTING" ||
        state in setOf(ConnectionState.CONNECTING, ConnectionState.PAIRING, ConnectionState.NEGOTIATING,
            ConnectionState.AUTHENTICATING, ConnectionState.SESSION_ESTABLISHED, ConnectionState.PROJECTION_ACTIVE))
    val status = when {
        streaming -> HomeStatus(if (carMode && externalHeadunit) "车机上的 Android Auto" else "正在投屏到车机",
            "您可以关闭手机屏幕。已发送 ${videoStream.accessUnits} 张照片。", HomeTone.LIVE)
        connecting -> HomeStatus("正在连接车辆", connectionNotice, HomeTone.BUSY)
        scanning -> HomeStatus("正在搜索你的车", "将车停好，在车载屏幕上打开 CarLink", HomeTone.BUSY)
        probeRunning || headunitPreview -> HomeStatus("本地测试正在进行中", "未向车辆发送任何信息", HomeTone.BUSY)
        state in setOf(ConnectionState.TIMEOUT, ConnectionState.AUTHENTICATION_FAILED, ConnectionState.TRANSPORT_ERROR,
            ConnectionState.PERMISSION_DENIED, ConnectionState.PROTOCOL_UNSUPPORTED) ->
            HomeStatus("无法连接", connectionNotice, HomeTone.PROBLEM)
        setup.any { !it.done } -> HomeStatus("还差一步", "请完成下方清单，然后返回本页面", HomeTone.IDLE)
        else -> HomeStatus("已准备好连接", "在车内打开 CarLink，然后点击“搜索我的车”", HomeTone.IDLE)
    }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val appName = remember { context.applicationInfo.loadLabel(context.packageManager).toString() }
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty().substringBefore("-") }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(scroll).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            HomeHeader(appName, version)
            StatusCard(status, busy = connecting || scanning)
            if (setup.any { !it.done }) SetupCard(setup)
            if (streaming || connecting) {
                Button(onClick = model::stop, modifier = Modifier.fillMaxWidth().height(56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("断开连接") }
            } else {
                Button(onClick = {
                    requestedIccoaOnly = true
                    if (model.discovery.hasPermissions()) model.scan() else permission.launch(model.discovery.requiredPermissions())
                }, enabled = !scanning && !gattBusy && !probeRunning && !headunitPreview, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text(if (scanning) "正在搜索…" else "搜索我的车", style = MaterialTheme.typography.titleMedium)
                }
                candidates.forEach { device ->
                    ReceiverRow(device.name, enabled = !gattBusy && device.connectable != false) {
                        if (model.network.hasPermissions()) model.prepareConnection(device.id)
                        else { authorizedConnect = device.id to false; networkPermission.launch(model.network.requiredPermissions()) }
                    }
                }
                if (carMode && externalHeadunit) Text("如果未显示 Android Auto：请前往设置，菜单 ⋮ → “启动主机服务器”。" +
                    "（在更新 Android Auto 或重启手机后再次出现）。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { showAdvanced = !showAdvanced }, modifier = Modifier.fillMaxWidth()) {
                Text(if (showAdvanced) "隐藏高级选项 ▴" else "高级选项和诊断 ▾")
            }
            if (showAdvanced) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("内部状态：$state", style = MaterialTheme.typography.titleSmall)
            Text(connectionNotice, style = MaterialTheme.typography.bodyMedium)
            if (network.stage == NetworkStage.CONNECTED && network.mode == org.aionlink.iccoa.NetworkMode.P2P) {
                Button(onClick = { pendingAuthExchange = true }, enabled = !authProbe.busy && !authExchange.busy) { Text("尝试实验性身份验证") }
                OutlinedButton(onClick = { pendingAuthProbe = true }, enabled = !authProbe.busy && !authExchange.busy) { Text("仅检查端口（无需身份验证）") }
            }
            Text("投屏", style = MaterialTheme.typography.titleLarge)
            OutlinedButton(onClick = { model.projection.quality.setCarMode(!carMode) }, enabled = !probeRunning,
                modifier = Modifier.fillMaxWidth()) {
                Text(if (carMode) "模式：车机（AionLink 面板，手机息屏）" else "模式：镜像（显示手机画面）")
            }
            if (carMode) {
                Text("车机模式：车机显示时钟、带控制按钮的音乐以及高德地图或 Waze 的导航提示。连接后可关闭手机屏幕。" +
                    "声音通过车机蓝牙播放；如果同时点击“准备截屏”，还会尝试通过 AionLink 发送。")
                OutlinedButton(onClick = {
                    context.startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (CarInfoListener.granted(context)) "音乐与导航：已授权访问" else "允许访问音乐与导航（通知使用权）")
                }
            } else Text("连接前请先授权截屏。AUTH 之后，手机会监听 CONTROL 和 RTSP；车机发送 PLAY 后开始传输视频。")
            Button(onClick = { audioPermission.launch(android.Manifest.permission.RECORD_AUDIO) }, enabled = !probeRunning,
                modifier = Modifier.fillMaxWidth()) { Text(if (carMode) "通过 AionLink 准备音频（可选）" else "准备截屏与音频采集") }
            if (carMode) {
                OutlinedButton(onClick = { model.projection.quality.setExternalHeadunit(!externalHeadunit) },
                    enabled = videoStream.stage != "STREAMING" && videoStream.stage != "STARTING", modifier = Modifier.fillMaxWidth()) {
                    Text(if (externalHeadunit) "下次连接来源：Android Auto（虚拟屏上的 OpenHeadunit Lite）" else "下次连接来源：AionLink 面板")
                }
                if (externalHeadunit) {
                    Text("实验性：版本兼容且签名一致的版本可以直接共享视频，无需虚拟屏中的 Activity。" +
                        "视频、息屏和音频尚未验证。此模式下尚未实现触控。")
                    OutlinedButton(onClick = { model.event(model.projection.showHeadunitOnCarDisplay(context)) },
                        modifier = Modifier.fillMaxWidth()) { Text("在虚拟屏上重新尝试 Android Auto") }
                    OutlinedButton(onClick = { if (headunitPreview) model.stopHeadunitPreview() else model.startHeadunitPreview(context) },
                        enabled = videoStream.stage != "STREAMING" && videoStream.stage != "STARTING", modifier = Modifier.fillMaxWidth()) {
                        Text(if (headunitPreview) "停止 Android Auto 本地测试" else "不连车机的本地测试：虚拟屏上的 Android Auto")
                    }
                    if (headunitPreview) OutlinedButton(onClick = { model.testHeadunitKey() }, modifier = Modifier.fillMaxWidth()) {
                        Text("测试方向盘按键：下一首")
                    }
                }
            }
            Text("Android Auto", style = MaterialTheme.typography.titleMedium)
            if (OpenHeadunit.installed(context)) {
                Text("OpenHeadunit Lite 在手机上显示 Android Auto；在镜像模式下，AionLink 将其带触控和声音投射到车机屏幕。" +
                    "需要保持屏幕点亮（会使用最低亮度）。")
                OutlinedButton(onClick = { model.event(OpenHeadunit.startSelfMode(context)) }, enabled = !carMode,
                    modifier = Modifier.fillMaxWidth()) { Text("打开 Android Auto（OpenHeadunit Lite，self mode）") }
            } else Text("要在车机上查看 Android Auto，请安装“OpenHeadunit Lite”（从 fork 编译，与 AionLink 使用相同签名），并在 Android Auto 开发者设置中启用“主单元服务器” " +
                "。它是第三方应用；AionLink 只负责打开它并共享其屏幕。")
            OutlinedButton(onClick = { model.projection.quality.setHigh(!highQuality) }, enabled = !probeRunning,
                modifier = Modifier.fillMaxWidth()) {
                Text(if (highQuality) "画质：高（车机原生分辨率，更清晰）" else "画质：兼容（1280x720）")
            }
            if (Build.VERSION.SDK_INT >= 34) {
                OutlinedButton(onClick = { showCaptureGuide = true }, enabled = !probeRunning, modifier = Modifier.fillMaxWidth()) { Text("共享单个应用（实验性）") }
            }
            Text("截图：${captureObservation.stage} • 可见性：${captureObservation.visible?.toString() ?: "未知"}")
            OutlinedButton(onClick = {
                context.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }, modifier = Modifier.fillMaxWidth()) { Text(if (TouchInjectionService.instance == null) "车机触控未启用：请点击并在无障碍设置中开启" else "车机触控已启用（无障碍）") }
            Button(onClick = { context.startActivity(Intent(context, CarLauncherActivity::class.java)) },
                modifier = Modifier.fillMaxWidth()) { Text("打开启动器并选择我的应用") }
            OutlinedButton(onClick = { model.savings.setLauncher(!carLauncher) },
                modifier = Modifier.fillMaxWidth()) { Text(if (carLauncher) "车机上打开 AionLink 时启动启动器：已开启" else "启动器已关闭：仅共享屏幕") }
            OutlinedButton(onClick = {
                if (forceLandscape || model.savings.canWrite) model.savings.setLandscape(!forceLandscape)
                else context.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    android.net.Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }, modifier = Modifier.fillMaxWidth()) { Text(if (forceLandscape) "投屏时横屏：已开启" else "投屏时横屏：已关闭") }
            OutlinedButton(onClick = {
                if (minBrightness || model.savings.canWrite) model.savings.setEnabled(!minBrightness)
                else context.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    android.net.Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }, modifier = Modifier.fillMaxWidth()) { Text(if (minBrightness) "投屏时最低亮度：已开启" else "投屏时最低亮度：已关闭") }
            OutlinedButton(onClick = { if (probeRunning) model.stopDisplayProbe() else model.startDisplayProbe() },
                modifier = Modifier.fillMaxWidth()) { Text(if (probeRunning) "停止本地测试" else "本地测试（不连车机）：自绘画面，最长 11 分钟") }
            OutlinedButton(onClick = { model.startVirtualDisplayProbe() }, enabled = !probeRunning,
                modifier = Modifier.fillMaxWidth()) { Text("本地测试（不连车机）：息屏虚拟屏，12 分钟") }
            Text("实验室测试：不会向车机发送任何内容。仅在手机上测量息屏时视频是否仍在生成。要在车机上查看手机画面，请使用“准备截屏与音频采集”然后连接。")
            if (probeRunning) Text("本地测试进行中：停止前无法连接车机。请用电源键关闭屏幕，等待后保存诊断信息。")
            Text("触控：${if (TouchInjectionService.instance != null) "服务已启用" else "服务未启用"} • UIBC ${touchState.stage} • 事件 ${touchState.events} • 已应用 ${touchState.injected}")
            Text("CONTROL: ${controlChannel.stage} • recibidos ${controlChannel.received} • heartbeats ${controlChannel.heartbeatsReceived}/${controlChannel.heartbeatsSent}")
            Text(auxiliary)
            Text("RTSP: ${rtspSession.stage} ${rtspSession.detail}")
            Text("视频：${videoStream.stage} ${videoStream.detail} • ${videoStream.accessUnits} 帧 • ${videoStream.datagrams} RTP")
            Text("音频：${videoStream.audio} • ${videoStream.audioFrames} 个 AAC 帧")
            Text("AUTH 通道：${authProbe.stage} • ${authProbe.detail}")
            Text("Solicitud AUTH: ${authExchange.stage} • ${authExchange.detail}")
            Text("搜索 ICCOA 接收端", style = MaterialTheme.typography.titleLarge)
            Button(onClick = { requestedIccoaOnly = true; if (model.discovery.hasPermissions()) model.scan() else permission.launch(model.discovery.requiredPermissions()) }, enabled = !scanning && !gattBusy, modifier = Modifier.fillMaxWidth()) { Text("搜索 ICCOA CarLink") }
            if (scanning) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("正在搜索 15 秒...") }
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Candidatos ICCOA: ${candidates.size}", style = MaterialTheme.typography.titleLarge)
                    if (candidates.isEmpty()) Text(if (scanning) "正在等待接收端广播..." else "没有发现 ICCOA 迹象。请在停稳的车机上打开 ICCOA 后重新搜索。如果仍未出现，请尝试通用搜索。")
                    candidates.forEach { device ->
                        Text(device.name, style = MaterialTheme.typography.titleMedium)
                        Text("${device.transport} | RSSI ${device.rssi ?: "?"} | ID ${device.id}")
                        Text("观测到兼容的 UUID；车辆身份尚未确认。")
                        Button(onClick = {
                            if (model.network.hasPermissions()) model.prepareConnection(device.id)
                            else { authorizedConnect = device.id to false; networkPermission.launch(model.network.requiredPermissions()) }
                        }, enabled = !gattBusy && device.connectable != false, modifier = Modifier.fillMaxWidth()) { Text("准备普通连接") }
                        OutlinedButton(onClick = { pendingPeer = device.id }, enabled = !gattBusy && device.connectable != false, modifier = Modifier.fillMaxWidth()) { Text("仅检查 BLE 服务") }
                        if (device.connectable == false) Text("当前广播不支持 BLE 连接。")
                        TextButton(onClick = { pendingRead = device.id }, enabled = !gattBusy && device.connectable != false) { Text("无 PIN 的实验性读取") }
                        HorizontalDivider()
                    }
                }
            }
            Text("Comprobaci\u00f3n BLE: ${inspection.stage}")
            Text("交互：${negotiation.stage} | 网络：${network.stage}", style = MaterialTheme.typography.titleMedium)
            Text(negotiation.message)
            Text(network.message)
            if (negotiation.busy || network.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (operationBusy) Text("等待结果后再保存诊断，或点击“停止”取消本次尝试。")
            OutlinedButton(onClick = model::stop) { Text("停止搜索 / 连接") }
            OutlinedButton(onClick = { requestedIccoaOnly = false; if (model.discovery.hasPermissions()) model.scan(false) else permission.launch(model.discovery.requiredPermissions()) }, enabled = !scanning && !gattBusy) { Text("B\u00fasqueda general Classic + BLE") }
            TextButton(onClick = { showOthers = !showOthers }) { Text("${if (showOthers) "隐藏" else "显示"}其他观测 (${devices.size - candidates.size})") }
            if (showOthers) devices.filter { it.recognizedServices.isEmpty() }.forEach { device ->
                Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                    Text(device.name, style = MaterialTheme.typography.titleMedium)
                    Text("${device.transport} | ID ${device.id} | RSSI ${device.rssi ?: "?"}")
                    Text("没有识别到 ICCOA UUID。名称并不能确定协议。")
                    if (device.transport == "BLE") OutlinedButton(onClick = { pendingPeer = device.id }, enabled = !gattBusy && device.connectable != false) { Text("检查 BLE 服务") }
                } }
            }
            OutlinedButton(enabled = !operationBusy, onClick = { if (model.captureExport()) export.launch("aionlink-diagnostics.txt") }) { Text("保存诊断") }
            Text("有线连接", style = MaterialTheme.typography.titleLarge)
            Text("USB: ${cable.stage} • Accesorios AOA: ${cable.accessories.size}")
            Text("USB 供电：${cable.usbPower} • 主机模式设备：${cable.hostDevices}")
            OutlinedButton(onClick = model.usb::refresh) { Text("刷新 USB") }
            if (cable.accessories.isEmpty()) Text("正在等待 AOA 配件。仅给手机充电或使用有线 ADB 并不代表 ICCOA 连接；需要接收端发起配件模式。")
            cable.accessories.forEach { accessory ->
                Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
                    Text(accessory.label)
                    Text("临时 ID ${accessory.id} • 权限：${accessory.permission}")
                    OutlinedButton(onClick = { pendingUsb = accessory.id to false }, enabled = !cable.busy) { Text("打开 USB 并观察") }
                    if (accessory.observedIccoa) OutlinedButton(onClick = { pendingUsb = accessory.id to true }, enabled = !cable.busy) { Text("启动 USB 通道（实验性）") }
                } }
            }
            if (cable.busy) OutlinedButton(onClick = { model.usb.stop("用户已取消") }) { Text("关闭 USB") }
            Text("USB: ${cable.bytesRead} bytes recibidos; ${cable.frames} frames; ${cable.requestsSent} solicitudes enviadas")
            cable.message?.let { Text(it) }
            Text("ICCOA 连接", style = MaterialTheme.typography.titleLarge)
            Text("GATT 连接：${inspection.stage}")
            if (inspection.stage == GattStage.INSPECTED) {
                Text("BLE 连接已检查并关闭。服务数：${inspection.serviceCount}。UnionShare 存在：${inspection.unionSharePresent}。")
                inspection.knownCharacteristics.forEach { Text("${it.uuid} • propiedades ${it.properties}", style = MaterialTheme.typography.bodySmall) }
                Text("ICCOA 协商尚未完成。此次检查不会启用投屏。")
            }
            inspection.error?.let { Text(it) }
            Text("目标：基于 ICCOA 的自研界面。Android Auto 与华为 Car 桥接尚未实现；本车未识别到 CarbitLink。")
            Text("研究配置：${VehicleProfiles.aionI60.brand} ${VehicleProfiles.aionI60.model} — 尚未验证")
            Text("诊断", style = MaterialTheme.typography.titleLarge)
            Text("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n已授予权限：${model.discovery.hasPermissions()}\n传输：Classic/BLE 发现；无会话通道")
            OutlinedButton(enabled = !operationBusy, onClick = { if (model.captureExport()) export.launch("aionlink-diagnostics.txt") }) { Text("导出匿名诊断") }
            events.takeLast(20).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}
