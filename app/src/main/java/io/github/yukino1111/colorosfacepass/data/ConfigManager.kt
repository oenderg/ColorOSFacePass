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
    const val KEY_CLONE_FACE_KEYS = "clone_face_keys"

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

    /** Every on/off setting, all default off. Adding one here covers local + remote prefs and export/import. */
    private val FLAG_KEYS = listOf(KEY_HARDWARE_CRYPTO, KEY_LOCKSCREEN_PAY, KEY_FACE_HINT, KEY_CLONE_FACE_KEYS)

    private fun getFlag(
        context: Context,
        key: String,
    ): Boolean = getLocalPrefs(context).getBoolean(key, false)

    private fun currentFlags(context: Context): Map<String, Boolean> = FLAG_KEYS.associateWith { getFlag(context, it) }

    private fun setFlag(
        context: Context,
        key: String,
        enabled: Boolean,
    ) {
        persistConfig(context, getMode(context), getPackages(context), currentFlags(context) + (key to enabled))
    }

    fun isHardwareCryptoEnabled(context: Context): Boolean = getFlag(context, KEY_HARDWARE_CRYPTO)

    fun setHardwareCryptoEnabled(
        context: Context,
        enabled: Boolean,
    ) = setFlag(context, KEY_HARDWARE_CRYPTO, enabled)

    fun isLockscreenPayEnabled(context: Context): Boolean = getFlag(context, KEY_LOCKSCREEN_PAY)

    fun setLockscreenPayEnabled(
        context: Context,
        enabled: Boolean,
    ) = setFlag(context, KEY_LOCKSCREEN_PAY, enabled)

    fun isFaceHintEnabled(context: Context): Boolean = getFlag(context, KEY_FACE_HINT)

    fun setFaceHintEnabled(
        context: Context,
        enabled: Boolean,
    ) = setFlag(context, KEY_FACE_HINT, enabled)

    fun isCloneFaceKeysEnabled(context: Context): Boolean = getFlag(context, KEY_CLONE_FACE_KEYS)

    fun setCloneFaceKeysEnabled(
        context: Context,
        enabled: Boolean,
    ) = setFlag(context, KEY_CLONE_FACE_KEYS, enabled)

    fun saveConfig(
        context: Context,
        mode: String,
        packages: Set<String>,
    ) {
        persistConfig(context, mode, packages, currentFlags(context))
    }

    private fun persistConfig(
        context: Context,
        mode: String,
        packages: Set<String>,
        flags: Map<String, Boolean>,
    ) {
        val editor =
            getLocalPrefs(context)
                .edit()
                .putString(KEY_MODE, mode)
                .putStringSet(KEY_PACKAGES, packages)
        flags.forEach { (key, value) -> editor.putBoolean(key, value) }
        editor.apply()

        syncValuesToRemote(mode, packages, flags)
    }

    private fun syncToRemote(context: Context) {
        syncValuesToRemote(getMode(context), getPackages(context), currentFlags(context))
    }

    private fun syncValuesToRemote(
        mode: String,
        packages: Set<String>,
        flags: Map<String, Boolean>,
    ) {
        runCatching {
            xposedService?.let { service ->
                val editor =
                    service
                        .getRemotePreferences(PREFS_NAME)
                        .edit()
                        .putString(KEY_MODE, mode)
                        .putStringSet(KEY_PACKAGES, packages)
                flags.forEach { (key, value) -> editor.putBoolean(key, value) }
                editor.commit()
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
        currentFlags(context).forEach { (key, value) -> root.put(key, value) }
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
            // Keys missing from the JSON keep their current value.
            val flags =
                FLAG_KEYS.associateWith { key ->
                    if (root.has(key)) root.optBoolean(key, false) else getFlag(context, key)
                }
            persistConfig(context, mode, packages, flags)
            true
        }.getOrDefault(false)
}
