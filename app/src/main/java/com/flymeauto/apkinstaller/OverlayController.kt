package com.flymeauto.apkinstaller

import android.app.Application
import dadb.Dadb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicBoolean

internal sealed class OverlayScreen {
    object Idle : OverlayScreen()
    data class Apps(val target: OverlayTarget, val items: List<InstalledPackage>) : OverlayScreen()
    data class CarHelperApps(val target: OverlayTarget, val items: List<CarHelperAppInfo>) : OverlayScreen()
    data class Confirm(val target: OverlayTarget, val snapshot: OverlaySnapshot) : OverlayScreen()
    data class Message(val text: String) : OverlayScreen()
}

internal class OverlayController(
    private val application: Application,
    private val coordinator: TaskCoordinator,
    private val helperClient: CarHelperClient = CarHelperClient(),
    private val onUnauthorized: (String) -> Unit = {}
) {
    val screen = MutableStateFlow<OverlayScreen>(OverlayScreen.Idle)

    fun load(target: OverlayTarget) {
        if (target.mode == ConnectionMode.CAR_HELPER) {
            loadViaCarHelper(target)
            return
        }
        run(target, "读取已安装应用") { access, _ ->
            OverlayScreen.Apps(target, access.list())
        }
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

    fun setCarHelperOverlay(target: OverlayTarget, app: CarHelperAppInfo, allow: Boolean) {
        coordinator.launchExclusive("正在通过车机插件设置悬浮窗…", cancellable = false) { ctx ->
            val saved = CarHelperStore(application).load()
            if (saved == null) {
                val msg = "尚未配对车机插件，请先在「车机插件（L6Helper）」完成 6 位配对码绑定。"
                ctx.log("[悬浮窗] $msg")
                screen.value = OverlayScreen.Message(msg)
                return@launchExclusive
            }
            if (!saved.matchesTarget(target.host, target.port)) {
                val msg = "目标地址已变更，请重新配对后再操作悬浮窗。"
                ctx.log("[悬浮窗] 🚫 $msg")
                screen.value = OverlayScreen.Message(msg)
                return@launchExclusive
            }
            ctx.registerSecret(saved.token)
            screen.value = OverlayScreen.Message("正在设置 ${app.label} 悬浮窗权限并回读验证…")
            try {
                val res = helperClient.setOverlay(
                    rawHost = target.host,
                    port = target.port,
                    pairing = saved,
                    packageName = app.packageName,
                    allow = allow,
                    onConnectionOpened = ctx.registerResource,
                    onConnectionClosed = ctx.unregisterResource
                )
                val summary = "${app.label} (${app.packageName})\n" +
                    "修改前 ${res.beforeMode} → 回读后 ${res.afterMode}\n" +
                    if (res.ok && res.verified) {
                        "已生效（通道 ${res.via}）。如应用仍提示未授权，请重新打开应用。"
                    } else {
                        "未生效：${res.message}"
                    }
                ctx.log("[悬浮窗] (车机插件) $summary")
                screen.value = OverlayScreen.Message(summary)
            } catch (e: CarHelperIdentityMismatchException) {
                onUnauthorized(e.message ?: "车机设备身份不匹配，请重新配对")
                val msg = e.message ?: "车机设备身份不匹配，请前往「车机插件」重新配对。"
                ctx.log("[悬浮窗] 🚫 $msg")
                screen.value = OverlayScreen.Message(msg)
            } catch (e: CarHelperApiException) {
                if (e.statusCode == 401) {
                    onUnauthorized("配对凭证已失效，请重新配对")
                }
                val msg = if (e.statusCode == 401) {
                    "配对凭证已失效，请前往「车机插件」重新输入 6 位配对码。"
                } else {
                    "车机插件设置悬浮窗失败：${e.message ?: e.javaClass.simpleName}"
                }
                ctx.log("[悬浮窗] $msg")
                screen.value = OverlayScreen.Message(msg)
            } catch (e: Exception) {
                val msg = "车机插件设置悬浮窗失败：${e.message ?: e.javaClass.simpleName}"
                ctx.log("[悬浮窗] $msg")
                screen.value = OverlayScreen.Message(msg)
            } finally {
                ctx.unregisterSecret(saved.token)
            }
        }
    }

    private fun loadViaCarHelper(target: OverlayTarget) {
        coordinator.launchExclusive("正在从车机插件读取第三方应用…", cancellable = true) { ctx ->
            val saved = CarHelperStore(application).load()
            if (saved == null) {
                val msg = "尚未配对车机插件，请先在「车机插件（L6Helper）」完成 6 位配对码绑定。"
                ctx.log("[悬浮窗] $msg")
                screen.value = OverlayScreen.Message(msg)
                return@launchExclusive
            }
            if (!saved.matchesTarget(target.host, target.port)) {
                val msg = "目标地址已变更，请重新配对后再读取车机应用列表。"
                ctx.log("[悬浮窗] 🚫 $msg")
                screen.value = OverlayScreen.Message(msg)
                return@launchExclusive
            }
            ctx.registerSecret(saved.token)
            screen.value = OverlayScreen.Message("正在读取车机第三方应用及当前悬浮窗状态…")
            try {
                val apps = helperClient.listApps(
                    rawHost = target.host,
                    port = target.port,
                    pairing = saved,
                    onConnectionOpened = ctx.registerResource,
                    onConnectionClosed = ctx.unregisterResource
                )
                ctx.log("[悬浮窗] (车机插件) 已读取 ${apps.size} 个第三方应用")
                screen.value = OverlayScreen.CarHelperApps(target, apps)
            } catch (e: CancellationException) {
                screen.value = OverlayScreen.Idle
                throw e
            } catch (e: CarHelperIdentityMismatchException) {
                onUnauthorized(e.message ?: "车机设备身份不匹配，请重新配对")
                val msg = e.message ?: "车机设备身份不匹配，请前往「车机插件」重新配对。"
                ctx.log("[悬浮窗] 🚫 $msg")
                screen.value = if (ctx.isCancelled()) OverlayScreen.Idle else OverlayScreen.Message(msg)
            } catch (e: CarHelperApiException) {
                if (e.statusCode == 401) {
                    onUnauthorized("配对凭证已失效，请重新配对")
                }
                val msg = if (e.statusCode == 401) {
                    "配对凭证已失效，请前往「车机插件」重新输入 6 位配对码。"
                } else {
                    "读取车机插件应用列表失败：${e.message ?: e.javaClass.simpleName}"
                }
                ctx.log("[悬浮窗] $msg")
                screen.value = if (ctx.isCancelled()) OverlayScreen.Idle else OverlayScreen.Message(msg)
            } catch (e: Exception) {
                val msg = "读取车机插件应用列表失败：${e.message ?: e.javaClass.simpleName}"
                ctx.log("[悬浮窗] $msg")
                screen.value = if (ctx.isCancelled()) OverlayScreen.Idle else OverlayScreen.Message(msg)
            } finally {
                ctx.unregisterSecret(saved.token)
            }
        }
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
                        ConnectionMode.CAR_HELPER -> error("CAR_HELPER 应走专用 HTTP API 路径")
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
