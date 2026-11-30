package io.github.yukino1111.colorosfacepass

import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import io.github.yukino1111.colorosfacepass.data.ConfigClient
import io.github.yukino1111.colorosfacepass.hook.BiometricBypassHook
import io.github.yukino1111.colorosfacepass.hook.ColorOSFaceFixHook
import io.github.yukino1111.colorosfacepass.hook.FaceHintHook
import io.github.yukino1111.colorosfacepass.hook.LiveUpdatesGrantHook
import io.github.yukino1111.colorosfacepass.hook.LockscreenPayHook
import io.github.yukino1111.colorosfacepass.hook.MultiAppFaceHook

internal const val TAG = "ColorOSFacePass"
private const val TARGET_PACKAGE = "com.android.systemui"

@PublishedApi
internal lateinit var module: ColorOSFacePassModule

class ColorOSFacePassModule : XposedModule() {
    private lateinit var processName: String

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        module = this
        processName = param.processName
        log(Log.INFO, TAG, "loaded version=${BuildConfig.VERSION_NAME} proc=$processName")
        ConfigClient.refresh(null)
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        module = this
        log(Log.INFO, TAG, "hooking biometrics in system_server (ColorOS Face Fix)...")
        ConfigClient.refresh(null)
        try {
            ColorOSFaceFixHook.hook(param.classLoader)
        } catch (e: Throwable) {
            log(Log.ERROR, TAG, "failed to install ColorOSFaceFixHook", e)
        }
        try {
            LockscreenPayHook.hook(param.classLoader)
        } catch (e: Throwable) {
            log(Log.ERROR, TAG, "failed to install LockscreenPayHook", e)
        }
        try {
            FaceHintHook.hook(param.classLoader)
        } catch (e: Throwable) {
            log(Log.ERROR, TAG, "failed to install FaceHintHook", e)
        }
        try {
            LiveUpdatesGrantHook.hook(param.classLoader, systemReady = false)
        } catch (e: Throwable) {
            log(Log.ERROR, TAG, "failed to install LiveUpdatesGrantHook", e)
        }
        try {
            MultiAppFaceHook.hook(param.classLoader)
        } catch (e: Throwable) {
            log(Log.ERROR, TAG, "failed to install MultiAppFaceHook", e)
        }
    }

    override fun onPackageReady(param: PackageReadyParam) {
        // only the main process hosts the auth dialog
        if (processName != TARGET_PACKAGE || !param.isFirstPackage) return

        try {
            BiometricBypassHook.hook(param.classLoader)
        } catch (e: Exception) {
            log(Log.ERROR, TAG, "hook failed pkg=$TARGET_PACKAGE", e)
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean = true

    override fun onHotReloaded(param: HotReloadedParam) {
        module = this
        processName = param.processName
        val classLoader =
            param.oldHookHandles
                .firstOrNull()
                ?.executable
                ?.declaringClass
                ?.classLoader
                ?: Thread.currentThread().contextClassLoader
                ?: return
        param.oldHookHandles.forEach { runCatching { it.unhook() } }
        ConfigClient.refresh(null)
        if (processName == TARGET_PACKAGE) {
            try {
                BiometricBypassHook.hook(classLoader)
            } catch (e: Throwable) {
                log(Log.ERROR, TAG, "hot-reload hook failed pkg=$TARGET_PACKAGE", e)
            }
        } else {
            try {
                ColorOSFaceFixHook.hook(classLoader)
            } catch (e: Throwable) {
                log(Log.ERROR, TAG, "hot-reload failed to install ColorOSFaceFixHook", e)
            }
            try {
                LockscreenPayHook.hook(classLoader)
            } catch (e: Throwable) {
                log(Log.ERROR, TAG, "hot-reload failed to install LockscreenPayHook", e)
            }
            try {
                FaceHintHook.hook(classLoader)
            } catch (e: Throwable) {
                log(Log.ERROR, TAG, "hot-reload failed to install FaceHintHook", e)
            }
            try {
                LiveUpdatesGrantHook.hook(classLoader, systemReady = true)
            } catch (e: Throwable) {
                log(Log.ERROR, TAG, "hot-reload failed to install LiveUpdatesGrantHook", e)
            }
            try {
                MultiAppFaceHook.hook(classLoader)
            } catch (e: Throwable) {
                log(Log.ERROR, TAG, "hot-reload failed to install MultiAppFaceHook", e)
            }
        }
    }
}
