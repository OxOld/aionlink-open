package org.aionlink.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.aionlink.iccoa.*
import java.util.UUID

enum class BootstrapStage { IDLE, CONNECTING, MTU, SERVICES, SUBSCRIBING, WRITING, WAITING_SERVER, READING_SERVER, SERVER_RECEIVED, ERROR, CANCELLED }
data class BootstrapStatus(val stage: BootstrapStage = BootstrapStage.IDLE, val mtu: Int = 23,
                           val bytesSent: Int = 0, val bytesReceived: Int = 0, val message: String = "无交互",
                           val mode: String = "NONE", val writeConfirmed: Boolean = false) {
    val busy get() = stage in setOf(BootstrapStage.CONNECTING, BootstrapStage.MTU, BootstrapStage.SERVICES,
        BootstrapStage.SUBSCRIBING, BootstrapStage.WRITING, BootstrapStage.WAITING_SERVER, BootstrapStage.READING_SERVER)
}

/** One bounded, user-authorized normal bootstrap. No OEM code, auth credentials or raw logging. */
@SuppressLint("MissingPermission")
class BleNegotiator(context: Context) {
    private val context = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val mutable = MutableStateFlow(BootstrapStatus())
    val state = mutable.asStateFlow()
    private var generation = 0
    private var active: BluetoothGatt? = null
    private var payload: ByteArray? = null
    private var output: ((ServerInfo) -> Unit)? = null
    private var client: BluetoothGattCharacteristic? = null
    private var server: BluetoothGattCharacteristic? = null
    private val delivery = BootstrapDelivery()
    private var timeout: Runnable? = null
    private val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb") // Bluetooth SIG CCCD

    fun start(device: BluetoothDevice, info: ClientInfo, onServer: (ServerInfo) -> Unit) {
        startInternal(device, info, onServer)
    }
    /** A public read of the characteristic observed as READ, without an invented ClientInfo MAC.
     * The receiver may return empty/not-ready. This does not perform or bypass authentication.
     */
    fun readAvailableServerInfo(device: BluetoothDevice, onServer: (ServerInfo) -> Unit) {
        startInternal(device, null, onServer)
    }
    private fun startInternal(device: BluetoothDevice, info: ClientInfo?, onServer: (ServerInfo) -> Unit) {
        check(Looper.myLooper() == Looper.getMainLooper())
        cancel()
        val ticket = generation
        payload = info?.encode(); output = onServer
        mutable.value = BootstrapStatus(BootstrapStage.CONNECTING, message = "正在打开 BLE 连接",
            mode = when {
                info == null -> "READ_ONLY_NO_PIN"
                info.usesAnonymizedMetadata -> "CLIENT_INFO_PLATFORM_ANONYMIZED_EXPERIMENT"
                else -> "NORMAL_CLIENT_INFO"
            })
        fun dispatch(gatt: BluetoothGatt, block: () -> Unit) { handler.post {
            if (generation == ticket && active === gatt) try { block() }
            catch (_: SecurityException) { fail("蓝牙权限被撤销") }
            catch (_: IllegalArgumentException) { fail("不支持 BLE 参数；数据已省略") }
            catch (_: IllegalStateException) { fail("蓝牙不可用") }
        } }
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) = dispatch(gatt) {
                if (status != BluetoothGatt.GATT_SUCCESS) fail("GATT 连接错误（$status）；Android 状态=$newState；阶段=${mutable.value.stage}；写入确认=${mutable.value.writeConfirmed}；不能据此判断原因或 PIN 是否被拒绝")
                else if (newState == BluetoothProfile.STATE_CONNECTED && mutable.value.stage == BootstrapStage.CONNECTING) {
                    update(BootstrapStage.MTU, "正在协商 GATT 大小")
                    if (!gatt.requestMtu(512)) discover(gatt)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) fail("接收端在交互过程中关闭了 BLE")
            }
            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = dispatch(gatt) {
                if (mutable.value.stage == BootstrapStage.MTU) {
                    if (status == BluetoothGatt.GATT_SUCCESS) mutable.value = mutable.value.copy(mtu = mtu)
                    discover(gatt)
                }
            }
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) = dispatch(gatt) {
                if (mutable.value.stage != BootstrapStage.SERVICES) return@dispatch
                if (status != BluetoothGatt.GATT_SUCCESS) { fail("GATT 发现失败（$status）"); return@dispatch }
                val service = gatt.getService(UUID.fromString(AdvertisementEvidence.GATT_SERVICE))
                client = service?.getCharacteristic(UUID.fromString(AdvertisementEvidence.CLIENT_INFO))
                server = service?.getCharacteristic(UUID.fromString(AdvertisementEvidence.SERVER_INFO))
                val tx = client; val rx = server
                if (info == null) {
                    if (rx == null || rx.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) {
                        fail("ServerInfo 不允许读取；需要带上真实本地 P2P 数据的 ClientInfo"); return@dispatch
                    }
                    update(BootstrapStage.READING_SERVER, "正在查询可读的 ServerInfo；不发送 ClientInfo 或 PIN")
                    timeout?.let(handler::removeCallbacks)
                    timeout = Runnable {
                        if (ticket == generation) fail("ServerInfo 在 15 秒内未响应读取。未发送 ClientInfo 或 PIN")
                    }.also { handler.postDelayed(it, 15000) }
                    if (!gatt.readCharacteristic(rx)) fail("Android 未发起 ServerInfo 读取")
                    return@dispatch
                }
                if (tx == null || rx == null || tx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0 ||
                    rx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0) {
                    fail("缺少 UnionShare 的写入/通知特征"); return@dispatch
                }
                if ((payload?.size ?: 0) > minOf(512, mutable.value.mtu - 3)) {
                    fail("MTU 不足以发送 ClientInfo；未经验证的协议下不做分片"); return@dispatch
                }
                update(BootstrapStage.SUBSCRIBING, "Preparando respuesta ServerInfo")
                if (!gatt.setCharacteristicNotification(rx, true)) { fail("未启用本地通知"); return@dispatch }
                val descriptor = rx.getDescriptor(cccd)
                if (descriptor == null) write(gatt) // OEM inspected client also enables local notifications only.
                else {
                    val ok = if (Build.VERSION.SDK_INT >= 33) gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    else { @Suppress("DEPRECATION")
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION") gatt.writeDescriptor(descriptor)
                    }
                    if (!ok) fail("Android 拒绝了订阅请求")
                }
            }
            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = dispatch(gatt) {
                if (mutable.value.stage == BootstrapStage.SUBSCRIBING && descriptor.uuid == cccd) {
                    if (status == BluetoothGatt.GATT_SUCCESS) write(gatt) else fail("GATT 订阅失败（$status）")
                }
            }
            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = dispatch(gatt) {
                if (mutable.value.stage != BootstrapStage.WRITING || characteristic.uuid != client?.uuid) return@dispatch
                if (status != BluetoothGatt.GATT_SUCCESS) { fail("ClientInfo 未被确认（$status）"); return@dispatch }
                mutable.value = mutable.value.copy(writeConfirmed = true)
                payload?.fill(0); payload = null
                update(BootstrapStage.WAITING_SERVER, "ClientInfo 已确认；正在等待接收端响应")
                delivery.acknowledge()?.let { accept(it) }
            }
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                receive(gatt, characteristic, value)
            }
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                readResult(gatt, characteristic, value, status)
            }
            @Deprecated("Legacy Android callback")
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                if (Build.VERSION.SDK_INT < 33) { @Suppress("DEPRECATION")
                    readResult(gatt, characteristic, characteristic.value ?: byteArrayOf(), status)
                }
            }
            private fun readResult(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                if (characteristic.uuid != UUID.fromString(AdvertisementEvidence.SERVER_INFO)) return
                if (value.size > 4096) { dispatch(gatt) { fail("ServerInfo 超出长度限制") }; return }
                val copy = value.copyOf()
                handler.post {
                    try {
                        if (ticket != generation || active !== gatt || mutable.value.stage != BootstrapStage.READING_SERVER) return@post
                        if (status != BluetoothGatt.GATT_SUCCESS) { fail("ServerInfo 读取被拒绝（$status）；不会尝试绕过"); return@post }
                        mutable.value = mutable.value.copy(bytesReceived = copy.size)
                        val parsed = try { ServerInfo.parseForNetwork(copy) } catch (error: IllegalArgumentException) {
                            val reason = (error as? ServerInfoException)?.fault?.name ?: "UNKNOWN"
                            fail("ServerInfo 读取无效（$reason）；未发送 ClientInfo 或 PIN。内容已省略")
                            return@post
                        }
                        accept(parsed)
                    } finally { copy.fill(0) }
                }
            }
            @Deprecated("Legacy Android callback")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < 33) { @Suppress("DEPRECATION")
                    receive(gatt, characteristic, characteristic.value ?: byteArrayOf())
                }
            }
            private fun receive(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                if (characteristic.uuid != UUID.fromString(AdvertisementEvidence.SERVER_INFO)) return
                if (value.size > 4096) { dispatch(gatt) { fail("ServerInfo 超出长度限制") }; return }
                val copy = value.copyOf()
                handler.post {
                    try {
                        if (generation != ticket || active !== gatt || mutable.value.stage !in setOf(BootstrapStage.WRITING, BootstrapStage.WAITING_SERVER)) return@post
                        mutable.value = mutable.value.copy(bytesReceived = copy.size)
                        val parsed = try { ServerInfo.parseForNetwork(copy) } catch (error: IllegalArgumentException) {
                            val reason = (error as? ServerInfoException)?.fault?.name ?: "UNKNOWN"
                            fail("ServerInfo 被本地解析器拒绝（$reason）；内容已省略"); return@post
                        }
                        delivery.response(parsed)?.let { accept(it) }
                    } finally { copy.fill(0) }
                }
            }
        }
        timeout = Runnable { if (ticket == generation) fail("BLE 交互超过 30 秒；这不能证明认证被拒绝") }
            .also { handler.postDelayed(it, 30000) }
        try {
            active = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (active == null) fail("Android 未创建 BLE 连接")
        } catch (_: SecurityException) { fail("蓝牙权限待授予") }
        catch (_: IllegalArgumentException) { fail("BLE 设备无效") }
        catch (_: IllegalStateException) { fail("蓝牙不可用") }
    }
    private fun discover(gatt: BluetoothGatt) {
        update(BootstrapStage.SERVICES, "正在查找 UnionShare 特征")
        if (!gatt.discoverServices()) fail("未启动 GATT 发现")
    }
    private fun write(gatt: BluetoothGatt) {
        val tx = client ?: return fail("ClientInfo 不可用")
        val bytes = payload ?: return fail("初始消息不可用")
        update(BootstrapStage.WRITING, "正在发送本地 ClientInfo")
        mutable.value = mutable.value.copy(bytesSent = bytes.size)
        val ok = if (Build.VERSION.SDK_INT >= 33) gatt.writeCharacteristic(tx, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        else { @Suppress("DEPRECATION")
            tx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            tx.value = bytes
            @Suppress("DEPRECATION") gatt.writeCharacteristic(tx)
        }
        if (!ok) fail("Android 未接受 ClientInfo 写入")
    }
    private fun accept(info: ServerInfo) {
        val next = output
        cleanup()
        update(BootstrapStage.SERVER_RECEIVED, "收到网络 ServerInfo；模式=${info.mode}；端口=${info.portStatus}；范围=${info.portRange}。BLE 已关闭；ICCOA 认证待完成")
        next?.invoke(info)
    }
    private fun update(stage: BootstrapStage, message: String) { mutable.value = mutable.value.copy(stage = stage, message = message) }
    private fun fail(message: String) { cleanup(); update(BootstrapStage.ERROR, message) }
    fun reset() {
        cancel("新的尝试")
        mutable.value = BootstrapStatus(message = "新尝试的交互尚未开始")
    }
    fun cancel(reason: String = "已请求取消") {
        check(Looper.myLooper() == Looper.getMainLooper())
        val busy = mutable.value.busy
        cleanup()
        if (busy) update(BootstrapStage.CANCELLED, "$reason；上一阶段=${mutable.value.stage}；模式=${mutable.value.mode}")
    }
    private fun cleanup() {
        generation++
        timeout?.let(handler::removeCallbacks); timeout = null
        payload?.fill(0); payload = null; output = null; delivery.clear()
        client = null; server = null
        val link = active; active = null
        try { link?.disconnect() } catch (_: SecurityException) { }
        try { link?.close() } catch (_: SecurityException) { }
    }
}
