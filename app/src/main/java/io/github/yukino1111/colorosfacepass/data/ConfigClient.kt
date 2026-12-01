package io.github.yukino1111.colorosfacepass.data

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import io.github.yukino1111.colorosfacepass.TAG
import io.github.yukino1111.colorosfacepass.module

object ConfigClient {
    private const val URI_STRING = "content://io.github.yukino1111.colorosfacepass.config"
    private const val TTL_MS = 500L

    @Volatile
    private var lastFetchTime = 0L

    @Volatile
    private var hasLoadedValidConfig = false

    @Volatile
    var cachedMode = "whitelist"
        private set

    @Volatile
    var cachedPackages: Set<String> = emptySet()
        private set

    @Volatile
    var cachedHardwareCrypto: Boolean = false
        private set

    @Volatile
    var cachedCloneFaceKeys: Boolean = false
        private set

    fun refresh(context: Context? = null) {
        val now = SystemClock.uptimeMillis()
        if (now - lastFetchTime < TTL_MS && lastFetchTime != 0L) {
            return
        }

        var fetched = false

        // 1. Try ContentProvider (fast IPC if UI app is running)
        if (context != null) {
            runCatching {
                val uri = Uri.parse(URI_STRING)
                val bundle = context.contentResolver.call(uri, "getConfig", null, null)
                if (bundle != null && (bundle.containsKey("packages") || bundle.containsKey("mode"))) {
                    cachedMode = bundle.getString("mode", "whitelist") ?: "whitelist"
                    cachedPackages = bundle.getStringArrayList("packages")?.toSet() ?: emptySet()
                    cachedHardwareCrypto = bundle.getBoolean(ConfigProvider.KEY_HARDWARE_CRYPTO, false)
                    cachedCloneFaceKeys = bundle.getBoolean(ConfigProvider.KEY_CLONE_FACE_KEYS, false)
                    lastFetchTime = now
                    hasLoadedValidConfig = true
                    fetched = true
                    runCatching {
                        module.log(
                            Log.INFO,
                            TAG,
                            "ConfigClient refreshed via ContentProvider: mode=$cachedMode, count=${cachedPackages.size}, hwCrypto=$cachedHardwareCrypto, cloneKeys=$cachedCloneFaceKeys",
                        )
                    }
                }
            }.onFailure {
                runCatching {
                    module.log(Log.WARN, TAG, "ConfigClient provider fetch failed: ${it.message}")
                }
            }
        }

        // 2. Fallback to Xposed remote preferences (persisted across reboots by LSPosed daemon)
        if (!fetched) {
            runCatching {
                val prefs = module.getRemotePreferences("config")
                if (prefs.contains("packages") || prefs.contains("mode")) {
                    cachedMode = prefs.getString("mode", "whitelist") ?: "whitelist"
                    cachedPackages = prefs.getStringSet("packages", emptySet()) ?: emptySet()
                    cachedHardwareCrypto = prefs.getBoolean(ConfigManager.KEY_HARDWARE_CRYPTO, false)
                    cachedCloneFaceKeys = prefs.getBoolean(ConfigManager.KEY_CLONE_FACE_KEYS, false)
                    lastFetchTime = now
                    hasLoadedValidConfig = true
                    fetched = true
                    runCatching {
                        module.log(
                            Log.INFO,
                            TAG,
                            "ConfigClient refreshed via remotePrefs: mode=$cachedMode, count=${cachedPackages.size}, hwCrypto=$cachedHardwareCrypto, cloneKeys=$cachedCloneFaceKeys, pkgs=$cachedPackages",
                        )
                    }
                } else {
                    runCatching {
                        module.log(Log.WARN, TAG, "ConfigClient remotePrefs returned uninitialized prefs, keeping current cache")
                    }
                }
            }.onFailure {
                runCatching {
                    module.log(Log.WARN, TAG, "ConfigClient remotePrefs fetch failed: ${it.message}")
                }
            }
        }
    }

    fun isAllowed(
        context: Context?,
        packageName: String,
    ): Boolean {
        refresh(context)
        // If configuration has never been loaded yet (e.g. immediately upon system boot before IPC settles),
        // fail-safe to allowed=false so unconfigured/unauthorized apps do not bypass biometric strength checks.
        if (!hasLoadedValidConfig && cachedPackages.isEmpty()) {
            runCatching {
                module.log(Log.INFO, TAG, "isAllowed pkg=$packageName fallback safe deny (no valid config loaded yet)")
            }
            return false
        }

        val allowed = BiometricPolicy.isPackageAllowedByRule(cachedMode, cachedPackages, packageName)
        runCatching {
            module.log(
                Log.INFO,
                TAG,
                "isAllowed pkg=$packageName mode=$cachedMode inList=${cachedPackages.contains(packageName)} -> $allowed",
            )
        }
        return allowed
    }

    fun isHardwareCryptoEnabled(context: Context?): Boolean {
        refresh(context)
        if (!hasLoadedValidConfig) {
            return false
        }
        return cachedHardwareCrypto
    }

    fun isCloneFaceKeysEnabled(context: Context?): Boolean {
        refresh(context)
        if (!hasLoadedValidConfig) {
            return false
        }
        return cachedCloneFaceKeys
    }
}
