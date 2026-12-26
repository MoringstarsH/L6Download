package com.flymeauto.carhelper.service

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
import androidx.core.app.NotificationCompat
import com.flymeauto.carhelper.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

data class NotificationContent(
    val title: String,
    val text: String
)

/**
 * 通知内容去重器：仅当标题或正文实际变化时才允许重新触发 notify()，
 * 避免每秒配对码倒计时刷新导致系统通知栏刷屏 enqueue。
 */
internal class NotificationDeduplicator(
    initial: NotificationContent? = null
) {
    private var lastContent: NotificationContent? = initial

    @Synchronized
    fun shouldNotify(next: NotificationContent): Boolean {
        if (next == lastContent) return false
        lastContent = next
        return true
    }
}

/**
 * 轻量前台保活服务：
 * - 启动车机端局域网受控 HTTP API 服务；
 * - 异步初始化本机 RootService + 本机无线 ADB Shell；
 * - 仅在通知标题或状态文案真正变化时更新前台通知。
 */
class CarHelperService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val runtime = CarHelperRuntime.getInstance(this)
        val initialContent = buildNotificationContent(runtime.uiState.value)
        val deduplicator = NotificationDeduplicator(initialContent)
        val initialNotif = buildNotification(initialContent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, initialNotif)
        }

        runtime.startHttpServerIfNeeded()
        runtime.ensureAdbShellAsync()

        scope.launch {
            runtime.uiState.collectLatest { st ->
                val content = buildNotificationContent(st)
                if (deduplicator.shouldNotify(content)) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIF_ID, buildNotification(content))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        CarHelperRuntime.getInstance(this).startHttpServerIfNeeded()
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        CarHelperRuntime.getInstance(this).stopHttpServer()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "L6Helper 车机后台服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 L6Helper 局域网 API 与本机无线 ADB Shell 运行"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: NotificationContent): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "l6helper_service"
        const val NOTIF_ID = 18623

        internal fun buildNotificationContent(st: CarHelperUiState): NotificationContent {
            val firstIp = st.lanAddresses.firstOrNull() ?: "局域网未就绪"
            val adbText = if (st.adbStatus.adbConnected) {
                "本机 ADB TLS:${st.adbStatus.tlsPort} uid=${st.adbStatus.adbShellUid}"
            } else {
                st.adbStatus.stage
            }
            return NotificationContent(
                title = "L6Helper 运行中 · 端口 ${st.serverPort}",
                text = "$firstIp · $adbText"
            )
        }

        fun start(context: Context) {
            val intent = Intent(context, CarHelperService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
