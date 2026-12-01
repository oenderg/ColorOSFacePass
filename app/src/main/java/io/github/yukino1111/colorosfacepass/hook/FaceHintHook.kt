package io.github.yukino1111.colorosfacepass.hook

import android.app.Notification
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Binder
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.yukino1111.colorosfacepass.R
import io.github.yukino1111.colorosfacepass.data.BiometricPolicy
import io.github.yukino1111.colorosfacepass.data.ConfigClient
import io.github.yukino1111.colorosfacepass.data.FaceHintNotifications
import io.github.yukino1111.colorosfacepass.module
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * Opt-in (`face_hint`, default off): while face recognition runs in a BiometricPrompt for an allowed app,
 * shows a "Looking for your face" Live Update, which ColorOS displays in Fluid Cloud. Pure system_server hook.
 *
 * Posted as the module app through NotificationManagerInternal, so the module app needs notification
 * permission and "Live updates" allowed (its settings screen says so); otherwise the system posts a plain,
 * unpromoted notification or drops it. Keyguard face unlock does not use AuthSession and is never shown.
 */
object FaceHintHook {
    private const val TAG = "FaceHintHook"
    private const val AUTH_SESSION = "com.android.server.biometrics.AuthSession"
    private const val NOTIFICATIONS = "com.android.server.notification.NotificationManagerInternal"
    private const val MODULE_PACKAGE = "io.github.yukino1111.colorosfacepass"

    /** A hint on screen: the face sensors of its session and the user it was posted to. */
    private class Shown(
        val faceSensorIds: Set<Int>,
        val userId: Int,
    )

    private val showing = Collections.synchronizedMap(WeakHashMap<Any, Shown>())

    /** Reached lazily: the notification service starts after the hooks are installed. */
    private class Poster(
        val service: Any,
        val enqueue: Method,
        val cancel: Method,
        val moduleContext: Context,
        val moduleUid: Int,
    )

    @Volatile
    private var classLoader: ClassLoader? = null

    @Volatile
    private var poster: Poster? = null

    @Volatile
    private var opPackageField: Field? = null

    @Volatile
    private var userIdField: Field? = null

    @Volatile
    private var preAuthInfoField: Field? = null

    fun hook(classLoader: ClassLoader) {
        this.classLoader = classLoader
        poster = null
        showing.clear()
        runCatching {
            val session = Class.forName(AUTH_SESSION, false, classLoader)
            opPackageField = session.findFieldInHierarchy("mOpPackageName")
            userIdField = session.findFieldInHierarchy("mUserId")
            preAuthInfoField = session.findFieldInHierarchy("mPreAuthInfo")

            fun on(
                name: String,
                block: (Any, List<Any?>) -> Unit,
                after: Boolean,
            ) {
                val methods = session.declaredMethods.filter { it.name == name && !it.isSynthetic }
                if (methods.isEmpty()) {
                    module.log(Log.WARN, TAG, "AuthSession#$name not found")
                    return
                }
                methods.forEach { method ->
                    method.isAccessible = true
                    module.hook(method).intercept { chain ->
                        val self = chain.thisObject
                        if (!after && self != null) runCatching { block(self, chain.args) }.onFailure { logFailure(name, it) }
                        val result = chain.proceed()
                        if (after && self != null) runCatching { block(self, chain.args) }.onFailure { logFailure(name, it) }
                        result
                    }
                }
            }

            // Face starts.
            on("startAllPreparedSensorsExceptFingerprint", { s, _ -> show(s) }, after = true)
            on("startAllPreparedSensors", { s, _ -> show(s) }, after = true)
            // The whole session ends.
            listOf("onAuthenticationSucceeded", "onDialogDismissed", "onCancelAuthSession", "onClientDied").forEach {
                on(it, { s, _ -> hide(s) }, after = false)
            }
            // Face stops while the prompt stays (fingerprint may continue): (sensorId, ...).
            listOf("onAuthenticationTimedOut", "onErrorReceived", "onAuthenticationRejected").forEach {
                on(it, { s, args -> hideIfFace(s, args.firstOrNull() as? Int) }, after = false)
            }
            module.log(Log.INFO, TAG, "hooked AuthSession for Fluid Cloud face hint")
        }.onFailure {
            module.log(Log.ERROR, TAG, "failed to hook AuthSession for face hint", it)
        }
    }

    private fun show(session: Any) {
        if (session in showing) return
        val pkg = opPackageField?.get(session) as? String ?: return
        if (pkg == BiometricPolicy.SYSTEM_UI_PACKAGE || pkg == BiometricPolicy.CODEBOOK_PACKAGE) return
        val poster = poster() ?: return
        val systemContext = systemContext() ?: return
        if (!ConfigClient.isFaceHintEnabled(systemContext)) return
        if (!ConfigClient.isAllowed(systemContext, pkg)) return
        val faceIds = faceSensorIds(session)
        if (faceIds.isEmpty()) return

        val userId = currentUser() ?: (userIdField?.get(session) as? Int ?: 0)
        val notification = buildNotification(poster.moduleContext)
        withSystemIdentity {
            poster.enqueue.invoke(
                poster.service,
                MODULE_PACKAGE,
                MODULE_PACKAGE,
                poster.moduleUid,
                Process.myPid(),
                null,
                FaceHintNotifications.NOTIFICATION_ID,
                notification,
                userId,
            )
        }
        showing[session] = Shown(faceIds, userId)
        module.log(Log.INFO, TAG, "face hint shown pkg=$pkg faceSensors=$faceIds user=$userId")
    }

    private fun hideIfFace(
        session: Any,
        sensorId: Int?,
    ) {
        val shown = showing[session] ?: return
        if (sensorId != null && sensorId in shown.faceSensorIds) hide(session)
    }

    private fun hide(session: Any) {
        val shown = showing.remove(session) ?: return
        val poster = poster() ?: return
        withSystemIdentity {
            poster.cancel.invoke(
                poster.service,
                MODULE_PACKAGE,
                MODULE_PACKAGE,
                poster.moduleUid,
                Process.myPid(),
                null,
                FaceHintNotifications.NOTIFICATION_ID,
                shown.userId,
            )
        }
        module.log(Log.INFO, TAG, "face hint removed")
    }

    private fun buildNotification(context: Context): Notification {
        val builder =
            Notification
                .Builder(context, FaceHintNotifications.CHANNEL_ID)
                .setSmallIcon(Icon.createWithResource(MODULE_PACKAGE, R.drawable.ic_stat_face))
                .setContentTitle(context.getString(R.string.face_hint_notif_title))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_STATUS)
        if (Build.VERSION.SDK_INT >= 36) {
            builder.setShortCriticalText(context.getString(R.string.face_hint_chip))
        }
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
            runCatching { builder.setRequestPromotedOngoing(true) }
        }
        return builder.build()
    }

    private fun faceSensorIds(session: Any): Set<Int> {
        val preAuthInfo = preAuthInfoField?.get(session) ?: return emptySet()
        val sensors = preAuthInfo.javaClass.findFieldInHierarchy("eligibleSensors")?.get(preAuthInfo) as? List<*> ?: return emptySet()
        return sensors
            .mapNotNull { sensor ->
                sensor ?: return@mapNotNull null
                val cls = sensor.javaClass
                val modality = cls.findFieldInHierarchy("modality")?.getInt(sensor)
                val id = cls.findFieldInHierarchy("id")?.getInt(sensor)
                if (modality == BiometricPolicy.TYPE_FACE) id else null
            }.toSet()
    }

    @Synchronized
    private fun poster(): Poster? {
        poster?.let { return it }
        val loader = classLoader ?: return null
        return runCatching {
            val internal = Class.forName(NOTIFICATIONS, false, loader)
            val service =
                Class
                    .forName("com.android.server.LocalServices", false, loader)
                    .getMethod("getService", Class::class.java)
                    .invoke(null, internal) ?: error("NotificationManagerInternal not ready")
            val systemContext = systemContext() ?: error("no system context")
            val moduleContext = systemContext.createPackageContext(MODULE_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
            Poster(
                service = service,
                enqueue = internal.methods.first { it.name == "enqueueNotification" && it.parameterCount == 8 },
                cancel = internal.methods.first { it.name == "cancelNotification" && it.parameterCount == 7 },
                moduleContext = moduleContext,
                moduleUid = moduleContext.applicationInfo.uid.also { check(it > 0) { "module uid unknown" } },
            )
        }.onFailure { module.log(Log.WARN, TAG, "notification service not ready: ${it.message}") }
            .getOrNull()
            ?.also { poster = it }
    }

    private fun systemContext(): Context? =
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val current = at.getDeclaredMethod("currentActivityThread").invoke(null)
            at.getDeclaredMethod("getSystemContext").invoke(current) as? Context
        }.getOrNull()

    /** The foreground user; an app clone (user 999) asks from beside it, and Fluid Cloud lives there. */
    private fun currentUser(): Int? =
        runCatching {
            Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null) as? Int
        }.getOrNull()

    private inline fun withSystemIdentity(block: () -> Unit) {
        val ident = Binder.clearCallingIdentity()
        try {
            block()
        } finally {
            Binder.restoreCallingIdentity(ident)
        }
    }

    private fun logFailure(
        where: String,
        t: Throwable,
    ) {
        module.log(Log.WARN, TAG, "face hint $where failed: ${t.javaClass.simpleName}: ${t.message}")
    }
}
