package io.github.yukino1111.colorosfacepass.hook

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import io.github.yukino1111.colorosfacepass.data.ConfigClient
import io.github.yukino1111.colorosfacepass.module
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object LockscreenPayHook {
    private const val TAG = "LockscreenPayHook"

    private const val NFC_UID = 1027
    private const val FIRST_APP_UID = 10_000
    private const val PER_USER_RANGE = 100_000
    private const val MAX_LOCKSCREEN_UNLOCK_MS = 180_000L

    private val TARGET_BROADCAST_PACKAGES =
        listOf(
            "com.android.nfc",
            "com.google.android.gms",
        )

    private val ALWAYS_ALLOWED_PACKAGES =
        setOf(
            "com.android.nfc",
            "com.google.android.gms",
            "com.google.android.apps.walletnfcrel",
        )

    private val faceUnlockedOnLockscreen = AtomicBoolean(false)
    private val faceUnlockElapsedMs = AtomicLong(0L)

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
        faceUnlockedOnLockscreen.set(false)
        faceUnlockElapsedMs.set(0L)
        hookAuthenticationClient(classLoader)
        hookWindowManagerService(classLoader)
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
                    val isBp = invokeIsBiometricPrompt(client)
                    if (isBp) return@intercept result

                    val authSuccess = readAuthSuccess(client)
                    if (!authSuccess) return@intercept result

                    val context = invokeGetContext(client) ?: return@intercept result
                    if (!ConfigClient.isLockscreenPayEnabled(context)) {
                        return@intercept result
                    }

                    val targetUserId = invokeGetTargetUserId(client)
                    faceUnlockedOnLockscreen.set(true)
                    faceUnlockElapsedMs.set(SystemClock.elapsedRealtime())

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
                    faceUnlockedOnLockscreen.set(false)
                    return@intercept false
                }

                if (SystemClock.elapsedRealtime() - faceUnlockElapsedMs.get() > MAX_LOCKSCREEN_UNLOCK_MS) {
                    faceUnlockedOnLockscreen.set(false)
                    return@intercept true
                }

                val wms = chain.thisObject ?: return@intercept true
                val context = readWmsContext(wms) ?: return@intercept true

                val powerManager = context.getSystemService(PowerManager::class.java)
                if (powerManager != null && !powerManager.isInteractive) {
                    faceUnlockedOnLockscreen.set(false)
                    return@intercept true
                }

                if (!ConfigClient.isLockscreenPayEnabled(context)) {
                    return@intercept true
                }

                val callingUid = Binder.getCallingUid()
                if (isSpoofTargetUid(context, callingUid)) {
                    return@intercept false
                }

                true
            }
            module.log(Log.INFO, TAG, "hooked WindowManagerService#isKeyguardLocked")

            wmsClass.declaredMethods
                .filter { it.name == "lockNow" }
                .forEach { lockNowMethod ->
                    lockNowMethod.isAccessible = true
                    module.hook(lockNowMethod).intercept { chain ->
                        faceUnlockedOnLockscreen.set(false)
                        chain.proceed()
                    }
                }
        }.onFailure {
            module.log(Log.ERROR, TAG, "failed to hook WindowManagerService", it)
        }
    }

    private fun isSpoofTargetUid(
        context: Context,
        callingUid: Int,
    ): Boolean {
        val appId = callingUid % PER_USER_RANGE
        if (appId == NFC_UID) return true
        if (appId < FIRST_APP_UID) return false

        val ident = Binder.clearCallingIdentity()
        return try {
            val packages = context.packageManager.getPackagesForUid(callingUid) ?: return false
            packages.any { pkg ->
                pkg in ALWAYS_ALLOWED_PACKAGES || ConfigClient.isAllowed(context, pkg)
            }
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(ident)
        }
    }

    private fun sendTargetedUserPresent(
        context: Context,
        userId: Int,
    ) {
        val userHandle = UserHandle.getUserHandleForUid(userId * PER_USER_RANGE)
        val ident = Binder.clearCallingIdentity()
        try {
            val sendBroadcastAsUser =
                Context::class.java.getMethod(
                    "sendBroadcastAsUser",
                    Intent::class.java,
                    UserHandle::class.java,
                )
            for (pkg in TARGET_BROADCAST_PACKAGES) {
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

    private fun invokeIsBiometricPrompt(client: Any): Boolean {
        val method =
            isBiometricPromptMethod ?: findMethod(client.javaClass, "isBiometricPrompt")?.also {
                isBiometricPromptMethod = it
            } ?: return true
        return method.invoke(client) as? Boolean ?: true
    }

    private fun readAuthSuccess(client: Any): Boolean {
        val field =
            authSuccessField ?: findField(client.javaClass, "mAuthSuccess")?.also {
                authSuccessField = it
            } ?: return true
        return field.getBoolean(client)
    }

    private fun invokeGetContext(client: Any): Context? {
        val method =
            getContextMethod ?: findMethod(client.javaClass, "getContext")?.also {
                getContextMethod = it
            } ?: return null
        return method.invoke(client) as? Context
    }

    private fun invokeGetTargetUserId(client: Any): Int {
        val method =
            getTargetUserIdMethod ?: findMethod(client.javaClass, "getTargetUserId")?.also {
                getTargetUserIdMethod = it
            } ?: return 0
        return method.invoke(client) as? Int ?: 0
    }

    private fun readWmsContext(wms: Any): Context? {
        val field =
            wmsContextField ?: findField(wms.javaClass, "mContext")?.also {
                wmsContextField = it
            } ?: return null
        return field.get(wms) as? Context
    }

    private fun findField(
        clazz: Class<*>,
        name: String,
    ): Field? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            runCatching {
                return current.getDeclaredField(name).apply { isAccessible = true }
            }
            current = current.superclass
        }
        return null
    }

    private fun findMethod(
        clazz: Class<*>,
        name: String,
    ): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            runCatching {
                return current.getDeclaredMethod(name).apply { isAccessible = true }
            }
            current = current.superclass
        }
        return null
    }
}
