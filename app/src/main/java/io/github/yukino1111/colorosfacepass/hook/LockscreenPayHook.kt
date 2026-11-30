package io.github.yukino1111.colorosfacepass.hook

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import io.github.yukino1111.colorosfacepass.data.ConfigClient
import io.github.yukino1111.colorosfacepass.data.LockscreenPayPolicy
import io.github.yukino1111.colorosfacepass.module
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Opt-in (`lockscreen_pay`, default off): after a lockscreen face unlock, lets NFC tap-to-pay work
 * without swiping up. Pure `system_server` hook.
 *
 * - `AuthenticationClient#onAuthenticated`: on a successful keyguard (non-BiometricPrompt) face unlock,
 *   opens a short window and sends a targeted `ACTION_USER_PRESENT` to NFC and GMS.
 * - `WindowManagerService#isKeyguardLocked`: during that window, reports `false` only to NFC, Google's
 *   payment packages and allowed HCE payment apps (see [LockscreenPayPolicy.shouldReportUnlocked]).
 * - The window closes on screen off, `lockNow`, normal keyguard dismissal, or after 3 minutes.
 */
object LockscreenPayHook {
    private const val TAG = "LockscreenPayHook"

    private val faceUnlockedOnLockscreen = AtomicBoolean(false)
    private val faceUnlockElapsedMs = AtomicLong(0L)

    /** Per-window cache of the decision for each calling UID; `isKeyguardLocked` is called very often. */
    private val decisionByUid = ConcurrentHashMap<Int, Boolean>()

    @Volatile
    private var authSuccessField: Field? = null

    @Volatile
    private var isBiometricPromptMethod: Method? = null

    @Volatile
    private var getContextMethod: Method? = null

    @Volatile
    private var getTargetUserIdMethod: Method? = null

    @Volatile
    private var wmsContextField: Field? = null

    fun hook(classLoader: ClassLoader) {
        closeWindow()
        hookAuthenticationClient(classLoader)
        hookWindowManagerService(classLoader)
    }

    private fun openWindow() {
        decisionByUid.clear()
        faceUnlockElapsedMs.set(SystemClock.elapsedRealtime())
        faceUnlockedOnLockscreen.set(true)
    }

    private fun closeWindow() {
        faceUnlockedOnLockscreen.set(false)
        decisionByUid.clear()
    }

    private fun hookAuthenticationClient(classLoader: ClassLoader) {
        runCatching {
            val authClientClass =
                Class.forName(
                    "com.android.server.biometrics.sensors.AuthenticationClient",
                    false,
                    classLoader,
                )
            val method =
                authClientClass.declaredMethods.firstOrNull {
                    it.name == "onAuthenticated" && it.parameterCount == 3
                } ?: throw NoSuchMethodException("AuthenticationClient#onAuthenticated not found")
            method.isAccessible = true

            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                val authenticated = chain.getArg(1) as? Boolean ?: false
                if (!authenticated) return@intercept result

                val client = chain.thisObject ?: return@intercept result
                if (!client.javaClass.name.contains("Face", ignoreCase = true)) {
                    return@intercept result
                }

                runCatching {
                    if (invokeIsBiometricPrompt(client)) return@intercept result
                    if (!readAuthSuccess(client)) return@intercept result

                    val context = invokeGetContext(client) ?: return@intercept result
                    if (!ConfigClient.isLockscreenPayEnabled(context)) {
                        return@intercept result
                    }

                    val targetUserId = invokeGetTargetUserId(client)
                    openWindow()
                    sendTargetedUserPresent(context, targetUserId)
                    module.log(
                        Log.INFO,
                        TAG,
                        "lockscreen face unlock succeeded (user=$targetUserId), notified NFC & GMS",
                    )
                }.onFailure {
                    module.log(Log.WARN, TAG, "onAuthenticated post-hook error: ${it.message}")
                }
                result
            }
            module.log(Log.INFO, TAG, "hooked AuthenticationClient#onAuthenticated")
        }.onFailure {
            module.log(Log.ERROR, TAG, "failed to hook AuthenticationClient#onAuthenticated", it)
        }
    }

    private fun hookWindowManagerService(classLoader: ClassLoader) {
        runCatching {
            val wmsClass =
                Class.forName(
                    "com.android.server.wm.WindowManagerService",
                    false,
                    classLoader,
                )
            val isKeyguardLockedMethod =
                wmsClass.getDeclaredMethod("isKeyguardLocked").apply {
                    isAccessible = true
                }

            module.hook(isKeyguardLockedMethod).intercept { chain ->
                val locked = chain.proceed() as? Boolean ?: return@intercept false
                if (!faceUnlockedOnLockscreen.get()) return@intercept locked

                if (!locked) {
                    // Keyguard was dismissed normally (user swiped up).
                    closeWindow()
                    return@intercept false
                }

                if (LockscreenPayPolicy.isWindowExpired(SystemClock.elapsedRealtime(), faceUnlockElapsedMs.get())) {
                    closeWindow()
                    return@intercept true
                }

                val wms = chain.thisObject ?: return@intercept true
                val context = readWmsContext(wms) ?: return@intercept true

                val powerManager = context.getSystemService(PowerManager::class.java)
                if (powerManager != null && !powerManager.isInteractive) {
                    closeWindow()
                    return@intercept true
                }

                if (!ConfigClient.isLockscreenPayEnabled(context)) {
                    return@intercept true
                }

                val callingUid = Binder.getCallingUid()
                !decisionByUid.getOrPut(callingUid) { decideForUid(context, callingUid) }
            }
            module.log(Log.INFO, TAG, "hooked WindowManagerService#isKeyguardLocked")

            wmsClass.declaredMethods
                .filter { it.name == "lockNow" }
                .forEach { lockNowMethod ->
                    lockNowMethod.isAccessible = true
                    module.hook(lockNowMethod).intercept { chain ->
                        closeWindow()
                        chain.proceed()
                    }
                }
        }.onFailure {
            module.log(Log.ERROR, TAG, "failed to hook WindowManagerService", it)
        }
    }

    private fun decideForUid(
        context: Context,
        callingUid: Int,
    ): Boolean {
        val ident = Binder.clearCallingIdentity()
        return try {
            val appId = LockscreenPayPolicy.appIdOf(callingUid)
            val packages =
                if (appId >= LockscreenPayPolicy.FIRST_APP_UID) {
                    context.packageManager
                        .getPackagesForUid(callingUid)
                        ?.toList()
                        .orEmpty()
                } else {
                    emptyList()
                }
            // Context#createContextAsUser is a @SystemApi, so it is called reflectively.
            val userPm =
                runCatching {
                    val userContext =
                        Context::class.java
                            .getMethod("createContextAsUser", UserHandle::class.java, Int::class.javaPrimitiveType)
                            .invoke(context, UserHandle.getUserHandleForUid(callingUid), 0) as Context
                    userContext.packageManager
                }.getOrDefault(context.packageManager)

            val unlocked =
                LockscreenPayPolicy.shouldReportUnlocked(
                    callingUid = callingUid,
                    packages = packages,
                    isPackageAllowed = { ConfigClient.isAllowed(context, it) },
                    hasHostApduService = { pkg ->
                        val intent = Intent(LockscreenPayPolicy.HOST_APDU_SERVICE_ACTION).setPackage(pkg)
                        userPm.queryIntentServices(intent, 0).isNotEmpty()
                    },
                )
            if (unlocked) {
                module.log(Log.INFO, TAG, "reporting keyguard unlocked to uid=$callingUid pkgs=$packages")
            }
            unlocked
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "decideForUid($callingUid) failed: ${t.message}")
            false
        } finally {
            Binder.restoreCallingIdentity(ident)
        }
    }

    private fun sendTargetedUserPresent(
        context: Context,
        userId: Int,
    ) {
        val userHandle = UserHandle.getUserHandleForUid(LockscreenPayPolicy.firstUidOfUser(userId))
        val ident = Binder.clearCallingIdentity()
        try {
            val sendBroadcastAsUser =
                Context::class.java.getMethod(
                    "sendBroadcastAsUser",
                    Intent::class.java,
                    UserHandle::class.java,
                )
            for (pkg in LockscreenPayPolicy.USER_PRESENT_TARGET_PACKAGES) {
                val intent =
                    Intent(Intent.ACTION_USER_PRESENT)
                        .setPackage(pkg)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                runCatching {
                    sendBroadcastAsUser.invoke(context, intent, userHandle)
                }.onFailure {
                    module.log(Log.WARN, TAG, "failed to send USER_PRESENT to $pkg: ${it.message}")
                }
            }
        } finally {
            Binder.restoreCallingIdentity(ident)
        }
    }

    // If isBiometricPrompt cannot be resolved, fail closed: treat it as a BiometricPrompt (no window).
    private fun invokeIsBiometricPrompt(client: Any): Boolean {
        val method =
            isBiometricPromptMethod
                ?: client.javaClass.findMethodInHierarchy("isBiometricPrompt")?.also { isBiometricPromptMethod = it }
                ?: return true
        return method.invoke(client) as? Boolean ?: true
    }

    private fun readAuthSuccess(client: Any): Boolean {
        val field =
            authSuccessField
                ?: client.javaClass.findFieldInHierarchy("mAuthSuccess")?.also { authSuccessField = it }
                ?: return true
        return field.getBoolean(client)
    }

    private fun invokeGetContext(client: Any): Context? {
        val method =
            getContextMethod
                ?: client.javaClass.findMethodInHierarchy("getContext")?.also { getContextMethod = it }
                ?: return null
        return method.invoke(client) as? Context
    }

    private fun invokeGetTargetUserId(client: Any): Int {
        val method =
            getTargetUserIdMethod
                ?: client.javaClass.findMethodInHierarchy("getTargetUserId")?.also { getTargetUserIdMethod = it }
                ?: return 0
        return method.invoke(client) as? Int ?: 0
    }

    private fun readWmsContext(wms: Any): Context? {
        val field =
            wmsContextField
                ?: wms.javaClass.findFieldInHierarchy("mContext")?.also { wmsContextField = it }
                ?: return null
        return field.get(wms) as? Context
    }
}
