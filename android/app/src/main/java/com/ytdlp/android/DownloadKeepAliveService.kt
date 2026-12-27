package com.ytdlp.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.ytdlp.android.engine.Engine

/**
 * 下载保活前台服务（v2.2.2）。
 *
 * 解决的问题：用户切到底部其他页签或退到后台后，大文件下载到一半被系统
 * 冻结 / 回收进程，表现为「下载中断并失败」。
 *
 * 做法：
 *  - 下载 active 时启动 `dataSync` 前台服务，挂一条低优先级常驻通知，
 *    让系统把进程当「正在执行用户可见任务」对待，不进入 cached 冻结；
 *  - 持有一个 PARTIAL_WAKE_LOCK，避免息屏后 CPU 休眠把下载线程停住；
 *  - 自己轮询 Engine.downloadState，进度更新到通知文案；任务结束（完成 /
 *    失败 / 空闲）自动 stopSelf 并释放锁，不常驻；
 *  - 不主动刷新界面：完成提示条的 500ms 停留 + 2000ms 渐隐由原有
 *    DownloadBar 动画负责，退后台暂停计时、回前台继续的现有行为保持不变。
 */
class DownloadKeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "download_keepalive"
        private const val NOTIFICATION_ID = 9001
    }

    @Volatile
    private var stopped = false
    private var monitor: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        startForegroundCompat(buildNotification("正在准备下载…"))
        acquireWakeLock()
        if (monitor?.isAlive != true) {
            stopped = false
            monitor = Thread({ watch() }, "download-keepalive").also { it.start() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopped = true
        monitor?.interrupt()
        monitor = null
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID, "下载任务", NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "下载进行中的常驻通知"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("水印工坊")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(text)) }
    }

    /** 每秒看一次引擎里的下载状态；结束 / 失败 / 空闲就自己停掉。 */
    private fun watch() {
        var failures = 0
        var lastText = ""
        while (!stopped) {
            val st = runCatching { Engine.downloadState(applicationContext) }.getOrNull()
            if (st == null) {
                failures++
                // Python 尚未就绪或状态读取失败：连续几次失败就不再空转保活
                if (failures >= 5) {
                    runCatching { stopSelf() }
                    return
                }
            } else {
                failures = 0
                if (!st.active) {
                    // active=false 涵盖 idle / done / error：没有进行中的任务，收工
                    runCatching { stopSelf() }
                    return
                }
                val text = when (st.type) {
                    "starting" -> "正在准备下载…"
                    "processing" -> "正在合并音视频…"
                    else -> {
                        val pct = st.percent
                        if (pct != null) "正在下载 ${pct.toInt().coerceIn(0, 100)}%" else "正在下载…"
                    }
                }
                if (text != lastText) {
                    lastText = text
                    updateNotification(text)
                }
            }
            try {
                Thread.sleep(1000L)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun acquireWakeLock() {
        val held = wakeLock?.isHeld == true
        if (held) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "ytdlp:download",
        ).apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }
}
