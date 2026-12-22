package com.aurora.console.control

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.aurora.console.MainActivity

/**
 * 自检页 HTTP 服务的前台保活壳。
 *
 * 为什么需要:自检页(`http://127.0.0.1:<port>/selftest`)由 Console 进程提供。内核窗口
 * 打开后 Console 退到后台,国产 ROM/低内存时后台进程会被冻结或回收 —— 表现为内核窗口
 * 白屏转圈(端口还在但不 accept)或黑屏(端口没了 connection refused),看起来像"内核坏了"。
 * 这里用前台服务(带常驻通知)把 Console 进程稳住,让自检页在整个内核运行期间都可访问。
 *
 * 生命周期:启动环境时 [ensureRunning];所有环境都停止后 [stop];另外空闲 30 分钟自动退出,
 * 避免忘记停环境时通知常驻。
 */
class SelfTestService : Service() {

    companion object {
        private const val CHANNEL_ID = "aurora_selftest"
        private const val NOTIF_ID = 1001
        private const val IDLE_TIMEOUT_MS = 30 * 60 * 1000L

        fun ensureRunning(context: Context) {
            val intent = Intent(context, SelfTestService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, SelfTestService::class.java)) }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val idleStop = Runnable { stopSelf() }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        // 回报落盘逻辑装到这里:进程被系统重启(Activity 不在了)时依然能记录自检结果。
        SelfTestHost.setSink { envId, report ->
            ControlClient.applyReport(applicationContext, envId, report)
        }
        runCatching { SelfTestHost.server(this).ensureStarted() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching { SelfTestHost.server(this).ensureStarted() }
        startForegroundCompat()
        handler.removeCallbacks(idleStop)
        handler.postDelayed(idleStop, IDLE_TIMEOUT_MS)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleStop)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Aurora Console 自检服务")
            .setContentText("正在提供本机自检页,让内核环境可验证")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "内核自检服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "内核启动期间保持自检页可访问"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }
}
