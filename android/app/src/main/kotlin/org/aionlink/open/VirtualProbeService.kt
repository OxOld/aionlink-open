package org.aionlink.open

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Runs the virtual-display probe inside a foreground service, the same way a future screen-off car mode would
 * run, so that a screen-off result measures the display/encoder path rather than Android freezing a background
 * activity. Type connectedDevice matches that future car-link use; the probe itself still sends nothing to the car.
 * Results go to the private journal, which survives the activity and is included in the exported diagnostic.
 */
class VirtualProbeService : Service() {
    companion object {
        private const val CHANNEL = "aionlink-probe"
        private const val ACTION_STOP = "org.aionlink.open.STOP_VIRTUAL_PROBE"
        /** Long enough for ten minutes with the screen off plus time to switch it off and back on. */
        const val MAX_MS = 12 * 60_000L
        private val mutableRunning = MutableStateFlow(false)
        val running = mutableRunning.asStateFlow()
        @Volatile var onReport: ((String) -> Unit)? = null

        fun start(context: Context) { context.startForegroundService(Intent(context, VirtualProbeService::class.java)) }
        fun stop(context: Context) {
            if (running.value) context.startService(Intent(context, VirtualProbeService::class.java).setAction(ACTION_STOP))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var probe: VirtualDisplayVideoProbe? = null
    private lateinit var journal: VirtualProbeJournal
    private val deadline = Runnable { finish("12 分钟上限") }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { finish("用户已停止"); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "息屏测试", NotificationManager.IMPORTANCE_LOW))
        val notification = Notification.Builder(this, CHANNEL).setContentTitle("AionLink：息屏测试")
            .setContentText("虚拟屏上的自绘图案；不会向车机发送任何内容").setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true).build()
        try {
            startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (error: RuntimeException) {
            onReport?.invoke("虚拟探针：前台服务被拒绝（${error.javaClass.simpleName}）")
            stopSelf(); return START_NOT_STICKY
        }
        if (probe != null) return START_NOT_STICKY
        journal = VirtualProbeJournal(this)
        journal.start()
        try {
            probe = VirtualDisplayVideoProbe(applicationContext) { message -> journal.sample(message); onReport?.invoke(message) }
                .also { it.start() }
            mutableRunning.value = true
            journal.sample("前台服务运行中；类型 connectedDevice；最长 12 分钟")
            handler.postDelayed(deadline, MAX_MS)
        } catch (error: Exception) {
            val message = "虚拟探针启动失败：${error.javaClass.simpleName}"
            journal.finish(message); onReport?.invoke(message)
            probe = null; stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun finish(reason: String) {
        handler.removeCallbacks(deadline)
        probe?.let {
            val summary = "自建虚拟屏已结束（$reason）；已绘制=${it.drawnFrames}；H264=${it.encodedFrames}； " +
                "TS/RTP 帧=${it.muxedFrames}；包数=${it.rtpPackets}；无效包=${it.invalidPackets}；并非 DeX"
            journal.finish(summary); onReport?.invoke(summary); it.close()
        }
        probe = null
        mutableRunning.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (probe != null) finish("服务被系统销毁")
        super.onDestroy()
    }
}
