package io.github.yukino1111.colorosfacepass.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import io.github.yukino1111.colorosfacepass.data.FaceHintNotifications
import io.github.yukino1111.colorosfacepass.module

/**
 * Lets the module app turn on "Live updates" for itself (needed for the Fluid Cloud face hint) with one tap.
 *
 * system_server registers a receiver for [FaceHintNotifications.ACTION_ALLOW_LIVE_UPDATES] that only senders
 * holding the module's signature permission can reach. On receipt it calls
 * `INotificationManager.setCanBePromoted(modulePackage, moduleUid, true, fromUser = true)`, the same call the
 * system's own Live updates switch makes. It never acts on any package other than the module app.
 */
object LiveUpdatesGrantHook {
    private const val TAG = "LiveUpdatesGrant"
    private const val NMS = "com.android.server.notification.NotificationManagerService"

    /** SystemService.PHASE_ACTIVITY_MANAGER_READY: receivers can be registered from here on. */
    private const val PHASE_ACTIVITY_MANAGER_READY = 550

    @Volatile
    private var registered: BroadcastReceiver? = null

    /** [systemReady]: true on hot reload (register now); false at system_server start (wait for the boot phase). */
    fun hook(
        classLoader: ClassLoader,
        systemReady: Boolean,
    ) {
        unregister()
        if (!systemReady || !tryRegister()) {
            runCatching {
                val nms = Class.forName(NMS, false, classLoader)
                nms.declaredMethods
                    .filter { it.name == "onBootPhase" && it.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType }
                    .forEach { method ->
                        method.isAccessible = true
                        module.hook(method).intercept { chain ->
                            val result = chain.proceed()
                            val phase = chain.getArg(0) as? Int ?: 0
                            if (phase >= PHASE_ACTIVITY_MANAGER_READY && registered == null) tryRegister()
                            result
                        }
                    }
                module.log(Log.INFO, TAG, "waiting for boot phase to register")
            }.onFailure { module.log(Log.ERROR, TAG, "failed to hook NotificationManagerService#onBootPhase", it) }
        }
    }

    @Synchronized
    private fun tryRegister(): Boolean {
        if (registered != null) return true
        val context = systemContext() ?: return false
        return runCatching {
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        context: Context,
                        intent: Intent,
                    ) {
                        if (intent.action == FaceHintNotifications.ACTION_ALLOW_LIVE_UPDATES) allowForModule(context)
                    }
                }
            context.registerReceiver(
                receiver,
                IntentFilter(FaceHintNotifications.ACTION_ALLOW_LIVE_UPDATES),
                FaceHintNotifications.PERMISSION_MODULE_CONTROL,
                null,
                Context.RECEIVER_EXPORTED,
            )
            registered = receiver
            module.log(Log.INFO, TAG, "registered Live updates grant receiver")
            true
        }.getOrElse {
            module.log(Log.DEBUG, TAG, "receiver not registered yet: ${it.javaClass.simpleName}")
            false
        }
    }

    private fun allowForModule(context: Context) {
        runCatching {
            val pkg = FaceHintNotifications.MODULE_PACKAGE
            val uid = context.packageManager.getApplicationInfo(pkg, 0).uid
            val service =
                Class
                    .forName("android.app.NotificationManager")
                    .getMethod("getService")
                    .invoke(null) ?: error("no INotificationManager")
            service.javaClass
                .getMethod(
                    "setCanBePromoted",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                ).invoke(service, pkg, uid, true, true)
            module.log(Log.INFO, TAG, "Live updates allowed for $pkg (uid=$uid)")
        }.onFailure {
            module.log(Log.ERROR, TAG, "could not allow Live updates", it)
        }
    }

    private fun unregister() {
        val receiver = registered ?: return
        runCatching { systemContext()?.unregisterReceiver(receiver) }
        registered = null
    }

    private fun systemContext(): Context? =
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val current = at.getDeclaredMethod("currentActivityThread").invoke(null) ?: return null
            at.getDeclaredMethod("getSystemContext").invoke(current) as? Context
        }.getOrNull()
}
