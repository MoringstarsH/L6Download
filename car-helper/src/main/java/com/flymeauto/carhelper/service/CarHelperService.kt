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

/**
 * 轻量前台保活服务：
 * - 启动车机端局域网受控 HTTP API 服务；
 * - 异步初始化本机 RootService + EVCC 本机 ADB Shell；
 * - 在通知栏展示当前局域网地址、端口与 ADB Shell 状态。
 */
class CarHelperService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val runtime = CarHelperRuntime.getInstance(this)
        val initialNotif = buildNotification(runtime.uiState.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, initialNotif)
        }

        runtime.startHttpServerIfNeeded()
        runtime.ensureAdbShellAsync()

        scope.launch {
            runtime.uiState.collectLatest { st ->
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification(st))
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
                description = "保持 L6Helper 局域网 API 与本机 ADB Shell 状态运行"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(st: CarHelperUiState): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags)
        val firstIp = st.lanAddresses.firstOrNull() ?: "局域网未就绪"
        val adbText = if (st.adbStatus.adbConnected) {
            "ADB TLS:${st.adbStatus.tlsPort} uid=${st.adbStatus.adbShellUid}"
        } else {
            st.adbStatus.stage
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("L6Helper 运行中 · 端口 ${st.serverPort}")
            .setContentText("$firstIp · $adbText")
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "l6helper_service"
        const val NOTIF_ID = 18623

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
