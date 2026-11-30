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
        getLocalPrefs(context)
            .edit()
            .putBoolean(KEY_HARDWARE_CRYPTO, enabled)
            .apply()

        runCatching {
            xposedService?.let { service ->
                val remotePrefs = service.getRemotePreferences(PREFS_NAME)
                remotePrefs
                    .edit()
                    .putBoolean(KEY_HARDWARE_CRYPTO, enabled)
                    .commit()
            }
        }.onFailure {
            Log.w(TAG, "Error writing hardware_crypto to remote preferences: ${it.message}")
        }
    }

    fun saveConfig(
        context: Context,
        mode: String,
        packages: Set<String>,
    ) {
        val hardwareCrypto = isHardwareCryptoEnabled(context)
        val localPrefs = getLocalPrefs(context)
        localPrefs
            .edit()
            .putString(KEY_MODE, mode)
            .putStringSet(KEY_PACKAGES, packages)
            .putBoolean(KEY_HARDWARE_CRYPTO, hardwareCrypto)
            .apply()

        // Also write to Xposed remote preferences
        runCatching {
            xposedService?.let { service ->
                val remotePrefs = service.getRemotePreferences(PREFS_NAME)
                remotePrefs
                    .edit()
                    .putString(KEY_MODE, mode)
                    .putStringSet(KEY_PACKAGES, packages)
                    .putBoolean(KEY_HARDWARE_CRYPTO, hardwareCrypto)
                    .commit()
            }
        }.onFailure {
            Log.w(TAG, "Error writing to remote preferences: ${it.message}")
        }
    }

    private fun syncToRemote(context: Context) {
        val mode = getMode(context)
        val packages = getPackages(context)
        val hardwareCrypto = isHardwareCryptoEnabled(context)
        runCatching {
            xposedService?.let { service ->
                val remotePrefs = service.getRemotePreferences(PREFS_NAME)
                remotePrefs
                    .edit()
                    .putString(KEY_MODE, mode)
                    .putStringSet(KEY_PACKAGES, packages)
                    .putBoolean(KEY_HARDWARE_CRYPTO, hardwareCrypto)
                    .commit()
            }
        }
    }

    fun exportToJson(context: Context): String {
        val root = JSONObject()
        root.put(KEY_MODE, getMode(context))
        val array = JSONArray()
        getPackages(context).forEach { array.put(it) }
        root.put(KEY_PACKAGES, array)
        root.put(KEY_HARDWARE_CRYPTO, isHardwareCryptoEnabled(context))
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
            if (root.has(KEY_HARDWARE_CRYPTO)) {
                setHardwareCryptoEnabled(context, root.optBoolean(KEY_HARDWARE_CRYPTO, false))
            }
            saveConfig(context, mode, packages)
            true
        }.getOrDefault(false)
}
