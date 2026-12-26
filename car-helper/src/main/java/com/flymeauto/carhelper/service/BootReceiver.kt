package com.flymeauto.carhelper.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 可选开机自启广播接收器（仅在用户于车机端显式开启「开机自启」开关后拉起后台服务）。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences(CarHelperRuntime.PREFS_NAME, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(CarHelperRuntime.KEY_BOOT_AUTO_START, false)
        if (enabled) {
            CarHelperService.start(context.applicationContext)
        }
    }
}
