package com.flymeauto.apkinstaller

import android.app.Application
import dadb.Dadb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean

internal sealed class OverlayScreen {
    object Idle : OverlayScreen()
    data class Apps(val target: OverlayTarget, val items: List<InstalledPackage>) : OverlayScreen()
    data class Confirm(val target: OverlayTarget, val snapshot: OverlaySnapshot) : OverlayScreen()
    data class Message(val text: String) : OverlayScreen()
}

internal class OverlayController(
    private val application: Application,
    private val coordinator: TaskCoordinator
) {
    val screen = MutableStateFlow<OverlayScreen>(OverlayScreen.Idle)

    fun load(target: OverlayTarget) = run(target, "读取已安装应用") { access, _ ->
        OverlayScreen.Apps(target, access.list())
    }

    fun preview(target: OverlayTarget, app: InstalledPackage) = run(target, "核对应用权限") { access, ctx ->
        val info = access.preview(app)
        ctx.log("[悬浮窗] (${target.channelName}) " + app.name + " · UID " + app.uid + " · v" + info.version +
            " · targetSdk " + info.targetSdk + " · " + info.mode)
        OverlayScreen.Confirm(target, info)
    }

    fun grant(target: OverlayTarget, before: OverlaySnapshot) = run(target, "授权并重新连接验证", true) { access, ctx ->
        OverlayScreen.Message(access.grant(before, ctx.log))
    }

    private fun run(
        target: OverlayTarget,
        title: String,
        writing: Boolean = false,
        action: (OverlayAccess, TaskExecutionContext) -> OverlayScreen
    ) {
        coordinator.launchExclusive("$title…", cancellable = !writing) { ctx ->
            var sessionAccess: OverlayAccess? = null
            screen.value = OverlayScreen.Message("$title…")
            try {
                val adbKey = if (target.mode == ConnectionMode.ADB) {
                    AdbIdentityStore.loadOrGenerateCarAdbKeyPair(application, ctx.log)
                } else {
                    null
                }
                val access = OverlayAccess {
                    if (ctx.isCancelled()) throw CancellationException()
                    when (target.mode) {
                        ConnectionMode.TELNET_HTTP -> {
                            val telnet = TelnetClient(target.host, target.port, connectTimeoutMs = 8_000)
                            ctx.registerResource(telnet)
                            try {
                                telnet.connect {}
                            } catch (e: Throwable) {
                                ctx.unregisterResource(telnet)
                                telnet.close()
                                throw e
                            }
                            TelnetOverlaySession(
                                telnet = telnet,
                                isCancelled = ctx.isCancelled,
                                onClose = { ctx.unregisterResource(telnet) }
                            )
                        }
                        ConnectionMode.ADB -> {
                            val adb = Dadb.create(target.host, target.port, requireNotNull(adbKey))
                            object : OverlaySession {
                                private val closed = AtomicBoolean(false)
                                override fun read(command: String): String {
                                    if (ctx.isCancelled()) throw CancellationException()
                                    val response = adb.shell(command)
                                    check(response.exitCode == 0) { "车机拒绝请求或命令失败，退出码 " + response.exitCode }
                                    return response.allOutput.trim()
                                }
                                override fun close() {
                                    if (closed.compareAndSet(false, true)) {
                                        ctx.unregisterResource(this)
                                        adb.close()
                                    }
                                }
                            }.also { ctx.registerResource(it) }
                        }
                    }
                }
                sessionAccess = access
                val next = action(access, ctx)
                if (next is OverlayScreen.Message) ctx.log("[悬浮窗] " + next.text)
                screen.value = next
            } catch (e: CancellationException) {
                screen.value = OverlayScreen.Idle
                throw e
            } catch (e: Exception) {
                val prefix = when {
                    sessionAccess?.writeAttempted == true -> "结果未确认，请重新查询。"
                    writing -> "授权前检查失败，未执行写入。"
                    target.mode == ConnectionMode.ADB -> "请检查车机 ADB 连接和授权。"
                    else -> "请检查车机 Telnet 连接。"
                }
                val message = prefix + "\n" + (e.message ?: e.javaClass.simpleName)
                ctx.log("[悬浮窗] $message")
                screen.value = if (ctx.isCancelled()) OverlayScreen.Idle else OverlayScreen.Message(message)
            }
        }
    }
}
