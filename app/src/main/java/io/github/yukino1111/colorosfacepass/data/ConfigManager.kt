package io.github.yukino1111.colorosfacepass.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import org.json.JSONArray
import org.json.JSONObject

object ConfigManager {
    const val PREFS_NAME = "config"
    const val KEY_MODE = "mode"
    const val KEY_PACKAGES = "packages"
    const val KEY_HARDWARE_CRYPTO = "hardware_crypto"
    const val KEY_LOCKSCREEN_PAY = "lockscreen_pay"
    const val KEY_FACE_HINT = "face_hint"

    const val MODE_WHITELIST = "whitelist"
    const val MODE_BLACKLIST = "blacklist"

    private const val TAG = "ColorOSFacePass"

    private var xposedService: XposedService? = null
    private var isServiceInitialized = false

    fun init(context: Context) {
        if (isServiceInitialized) return
        isServiceInitialized = true

        runCatching {
            XposedServiceHelper.registerListener(
                object : XposedServiceHelper.OnServiceListener {
                    override fun onServiceBind(service: XposedService) {
                        xposedService = service
                        Log.i(TAG, "XposedService bound successfully")
                        // Sync local settings to remote service on bind
                        syncToRemote(context)
                    }

                    override fun onServiceDied(service: XposedService) {
                        xposedService = null
                        Log.w(TAG, "XposedService died")
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "Failed to register XposedService listener: ${it.message}")
        }
    }

    private fun getLocalPrefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getMode(context: Context): String = getLocalPrefs(context).getString(KEY_MODE, MODE_WHITELIST) ?: MODE_WHITELIST

    fun getPackages(context: Context): Set<String> = getLocalPrefs(context).getStringSet(KEY_PACKAGES, emptySet()) ?: emptySet()

    fun isHardwareCryptoEnabled(context: Context): Boolean = getLocalPrefs(context).getBoolean(KEY_HARDWARE_CRYPTO, false)

    fun setHardwareCryptoEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        persistConfig(context, getMode(context), getPackages(context), enabled, isLockscreenPayEnabled(context), isFaceHintEnabled(context))
    }

    fun isLockscreenPayEnabled(context: Context): Boolean = getLocalPrefs(context).getBoolean(KEY_LOCKSCREEN_PAY, false)

    fun setLockscreenPayEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        persistConfig(
            context,
            getMode(context),
            getPackages(context),
            isHardwareCryptoEnabled(context),
            enabled,
            isFaceHintEnabled(context),
        )
    }

    fun isFaceHintEnabled(context: Context): Boolean = getLocalPrefs(context).getBoolean(KEY_FACE_HINT, false)

    fun setFaceHintEnabled(
        context: Context,
        enabled: Boolean,
    ) {
        persistConfig(
            context,
            getMode(context),
            getPackages(context),
            isHardwareCryptoEnabled(context),
            isLockscreenPayEnabled(context),
            enabled,
        )
    }

    fun saveConfig(
        context: Context,
        mode: String,
        packages: Set<String>,
    ) {
        persistConfig(
            context,
            mode,
            packages,
            isHardwareCryptoEnabled(context),
            isLockscreenPayEnabled(context),
            isFaceHintEnabled(context),
        )
    }

    private fun persistConfig(
        context: Context,
        mode: String,
        packages: Set<String>,
        hardwareCrypto: Boolean,
        lockscreenPay: Boolean,
        faceHint: Boolean,
    ) {
        getLocalPrefs(context)
            .edit()
            .putString(KEY_MODE, mode)
            .putStringSet(KEY_PACKAGES, packages)
            .putBoolean(KEY_HARDWARE_CRYPTO, hardwareCrypto)
            .putBoolean(KEY_LOCKSCREEN_PAY, lockscreenPay)
            .putBoolean(KEY_FACE_HINT, faceHint)
            .apply()

        syncValuesToRemote(mode, packages, hardwareCrypto, lockscreenPay, faceHint)
    }

    private fun syncToRemote(context: Context) {
        syncValuesToRemote(
            mode = getMode(context),
            packages = getPackages(context),
            hardwareCrypto = isHardwareCryptoEnabled(context),
            lockscreenPay = isLockscreenPayEnabled(context),
            faceHint = isFaceHintEnabled(context),
        )
    }

    private fun syncValuesToRemote(
        mode: String,
        packages: Set<String>,
        hardwareCrypto: Boolean,
        lockscreenPay: Boolean,
        faceHint: Boolean,
    ) {
        runCatching {
            xposedService?.let { service ->
                service
                    .getRemotePreferences(PREFS_NAME)
                    .edit()
                    .putString(KEY_MODE, mode)
                    .putStringSet(KEY_PACKAGES, packages)
                    .putBoolean(KEY_HARDWARE_CRYPTO, hardwareCrypto)
                    .putBoolean(KEY_LOCKSCREEN_PAY, lockscreenPay)
                    .putBoolean(KEY_FACE_HINT, faceHint)
                    .commit()
            }
        }.onFailure {
            Log.w(TAG, "Error writing to remote preferences: ${it.message}")
        }
    }

    fun exportToJson(context: Context): String {
        val root = JSONObject()
        root.put(KEY_MODE, getMode(context))
        val array = JSONArray()
        getPackages(context).forEach { array.put(it) }
        root.put(KEY_PACKAGES, array)
        root.put(KEY_HARDWARE_CRYPTO, isHardwareCryptoEnabled(context))
        root.put(KEY_LOCKSCREEN_PAY, isLockscreenPayEnabled(context))
        root.put(KEY_FACE_HINT, isFaceHintEnabled(context))
        return root.toString(2)
    }

    fun importFromJson(
        context: Context,
        jsonStr: String,
    ): Boolean =
        runCatching {
            val root = JSONObject(jsonStr)
            val mode = root.optString(KEY_MODE, MODE_WHITELIST)
            val jsonArray = root.optJSONArray(KEY_PACKAGES) ?: JSONArray()
            val packages = mutableSetOf<String>()
            for (i in 0 until jsonArray.length()) {
                packages.add(jsonArray.getString(i))
            }
            val hardwareCrypto =
                if (root.has(KEY_HARDWARE_CRYPTO)) {
                    root.optBoolean(KEY_HARDWARE_CRYPTO, false)
                } else {
                    isHardwareCryptoEnabled(context)
                }
            val lockscreenPay =
                if (root.has(KEY_LOCKSCREEN_PAY)) {
                    root.optBoolean(KEY_LOCKSCREEN_PAY, false)
                } else {
                    isLockscreenPayEnabled(context)
                }
            val faceHint =
                if (root.has(KEY_FACE_HINT)) {
                    root.optBoolean(KEY_FACE_HINT, false)
                } else {
                    isFaceHintEnabled(context)
                }
            persistConfig(context, mode, packages, hardwareCrypto, lockscreenPay, faceHint)
            true
        }.getOrDefault(false)
}
