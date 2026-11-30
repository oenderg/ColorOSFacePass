package io.github.yukino1111.colorosfacepass.hook

import android.annotation.SuppressLint
import android.os.SystemClock
import android.util.Log
import android.view.View
import io.github.yukino1111.colorosfacepass.TAG
import io.github.yukino1111.colorosfacepass.data.ConfigClient
import io.github.yukino1111.colorosfacepass.module
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

object BiometricBypassHook {
    private const val TYPE_FACE = 8 // android.hardware.biometrics.BiometricAuthenticator.TYPE_FACE

    private const val AUTH_CONTROLLER_CLASS = "com.android.systemui.biometrics.AuthController"
    private val TARGET_CLASSES =
        listOf(
            "com.android.systemui.biometrics.prompt.ui.AuthContainerView",
            "com.android.systemui.biometrics.AuthContainerView",
        )
    private const val TARGET_METHOD_ANIMATED_IN = "onDialogAnimatedIn"
    private const val TARGET_METHOD_ADD_BIOMETRIC_VIEW = "addBiometricView"
    private const val PROMPT_VIEW_MODEL_CLASS = "com.android.systemui.biometrics.ui.viewmodel.PromptViewModel"
    private const val CONFIG_FIELD = "mConfig"
    private const val OP_PACKAGE_FIELD = "mOpPackageName"
    private const val SENSOR_IDS_FIELD = "mSensorIds"
    private const val REQUIRE_CONFIRMATION_FIELD = "mRequireConfirmation"
    private const val FP_PROPS_FIELD = "mFpProps"
    private const val FACE_PROPS_FIELD = "mFaceProps"
    private const val PROMPT_VIEW_MODEL_FIELD = "mPromptViewModel"
    private const val BUTTON_CONFIRM_ID = "button_confirm"

    private const val EVENT_MAX_WAIT_MS = 1_000L
    private const val DEFERRED_FALLBACK_TIMEOUT_MS = 600L

    private const val CONTAINER_STATE_ANIMATING_IN = 1
    private const val CONTAINER_STATE_PENDING_DISMISS = 2
    private const val DISMISSED_BUTTON_POSITIVE = 1
    private const val DISMISSED_USER_CANCELED = 3
    private const val DISMISSED_BIOMETRIC_AUTHENTICATED = 4
    private const val DISMISSED_CREDENTIAL_AUTHENTICATED = 7

    private var configField: Field? = null
    private var opPackageNameField: Field? = null
    private var sensorIdsField: Field? = null
    private var requireConfirmationField: Field? = null
    private var fpPropsField: Field? = null
    private var facePropsField: Field? = null
    private var promptViewModelField: Field? = null
    private var sensorPropIdField: Field? = null
    private var ensureFingerprintStartedMethod: Method? = null
    private var currentDialogField: Field? = null
    private var containerStateField: Field? = null

    @Volatile
    private var usesLegacyCoexStartFlag = false

    private var activeContainerView: WeakReference<View>? = null
    private val animatedInViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val pendingConfirmViews = Collections.synchronizedMap(WeakHashMap<View, String>())
    private val confirmedViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val pendingDismissReasons = Collections.synchronizedMap(WeakHashMap<View, Int>())
    private val replayingDismissReason = ThreadLocal<Pair<View, Int>?>()

    @Volatile
    private var confirmButtonId: Int = 0

    fun hook(classLoader: ClassLoader) {
        hookAuthContainerView(classLoader)
        hookAuthController(classLoader)
    }

    private fun hookAuthContainerView(classLoader: ClassLoader) {
        val targetClass =
            TARGET_CLASSES.firstNotNullOfOrNull { name ->
                runCatching { classLoader.loadClass(name) }.getOrNull()
            } ?: run {
                module.log(Log.WARN, TAG, "AuthContainerView not found on known paths $TARGET_CLASSES")
                return
            }

        configField = targetClass.fieldByBaseName(CONFIG_FIELD)
        opPackageNameField = configField?.type?.fieldByBaseName(OP_PACKAGE_FIELD)
        sensorIdsField = configField?.type?.fieldByBaseName(SENSOR_IDS_FIELD)
        requireConfirmationField = configField?.type?.fieldByBaseName(REQUIRE_CONFIRMATION_FIELD)
        fpPropsField = targetClass.fieldByBaseName(FP_PROPS_FIELD)
        facePropsField = targetClass.fieldByBaseName(FACE_PROPS_FIELD)
        promptViewModelField = targetClass.fieldByBaseName(PROMPT_VIEW_MODEL_FIELD)
        containerStateField = targetClass.fieldByBaseName("mContainerState")

        // 0. Hook addBiometricView (or constructor fallback on ColorOS 16) to enable simultaneous Coex immediately
        hookSimultaneousCoexInit(targetClass)

        // 1. Hook onDialogAnimatedIn for tracking, restoring deferred success reasons, and executing deferred confirms
        val animInMethod = targetClass.zeroArgMethodByBaseName(TARGET_METHOD_ANIMATED_IN)
        if (animInMethod != null) {
            animInMethod.isAccessible = true
            module.hook(animInMethod).intercept { chain ->
                val authContainerView = chain.thisObject as? View
                val deferredReason =
                    if (authContainerView != null) {
                        val saved = pendingDismissReasons.remove(authContainerView)
                        if (saved != null && readContainerState(authContainerView) == CONTAINER_STATE_PENDING_DISMISS) {
                            saved
                        } else {
                            null
                        }
                    } else {
                        null
                    }

                val overriddenConfig =
                    if (usesLegacyCoexStartFlag && authContainerView != null) {
                        overrideRequireConfirmationForCoex(authContainerView)
                    } else {
                        null
                    }

                val result =
                    try {
                        if (deferredReason != null && authContainerView != null) {
                            replayingDismissReason.set(authContainerView to deferredReason)
                        }
                        chain.proceed()
                    } finally {
                        if (deferredReason != null) {
                            replayingDismissReason.remove()
                        }
                        if (overriddenConfig != null) {
                            runCatching { requireConfirmationField?.setBoolean(overriddenConfig, false) }
                        }
                    }

                if (authContainerView == null) return@intercept result
                activeContainerView = WeakReference(authContainerView)
                animatedInViews.add(authContainerView)

                // If face was recognized before the dialog finished animating in, execute deferred confirm now
                val pendingPkg = pendingConfirmViews.remove(authContainerView)
                if (pendingPkg != null && !confirmedViews.contains(authContainerView)) {
                    module.log(
                        Log.INFO,
                        TAG,
                        "dialog animated in, executing deferred face confirm pkg=$pendingPkg",
                    )
                    authContainerView.post {
                        triggerFaceConfirm(authContainerView, pendingPkg)
                    }
                }

                result
            }
            module.log(Log.INFO, TAG, "hooked animated-in on ${targetClass.name}#${animInMethod.name}")
        }

        // 2. Hook animateAway to preserve success dismiss reasons when called during STATE_ANIMATING_IN
        hookAnimateAway(targetClass)

        // 3. Fallback for older Android (10-14): hook onAuthenticationSucceeded(int modality) directly on AuthContainerView if present
        val authSucceedMethod =
            targetClass.declaredMethods.firstOrNull {
                it.name == "onAuthenticationSucceeded" &&
                    it.parameterCount >= 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }
        if (authSucceedMethod != null) {
            authSucceedMethod.isAccessible = true
            module.hook(authSucceedMethod).intercept { chain ->
                val modality = chain.getArg(0) as? Int ?: 0
                val result = chain.proceed()

                if (modality != TYPE_FACE) {
                    module.log(Log.DEBUG, TAG, "ignored non-face modality=$modality on AuthContainerView")
                    return@intercept result
                }

                val authContainerView = chain.thisObject as? View ?: return@intercept result
                val context = authContainerView.context
                val opPackageName = readOpPackageName(authContainerView)

                if (!ConfigClient.isAllowed(context, opPackageName)) {
                    module.log(Log.INFO, TAG, "skipped face confirm by rule for pkg=$opPackageName")
                    return@intercept result
                }

                scheduleFaceConfirm(authContainerView, opPackageName)
                result
            }
            module.log(Log.INFO, TAG, "hooked onAuthenticationSucceeded fallback on ${targetClass.name}")
        }
    }

    /**
     * Enables simultaneous Face + Fingerprint (Coex) immediately by transitioning PromptViewModel
     * from FingerprintStartMode.Pending -> FingerprintStartMode.Normal before BiometricViewBinder
     * attaches/collects flows. Supports both ColorOS 17+ (addBiometricView) and ColorOS 16 (<init>).
     */
    private fun hookSimultaneousCoexInit(targetClass: Class<*>) {
        val addBiometricViewMethod =
            targetClass.declaredMethods.firstOrNull {
                it.name == TARGET_METHOD_ADD_BIOMETRIC_VIEW &&
                    it.parameterCount >= 1 &&
                    it.parameterTypes[0].name == PROMPT_VIEW_MODEL_CLASS
            }

        if (addBiometricViewMethod != null) {
            usesLegacyCoexStartFlag = false
            addBiometricViewMethod.isAccessible = true
            module.hook(addBiometricViewMethod).intercept { chain ->
                val authContainerView = chain.thisObject as? View
                val promptViewModel = chain.getArg(0)

                if (authContainerView != null && promptViewModel != null) {
                    maybeEnableSimultaneousCoex(authContainerView, promptViewModel)
                }

                chain.proceed()
            }
            module.log(
                Log.INFO,
                TAG,
                "hooked ${addBiometricViewMethod.name}(params=${addBiometricViewMethod.parameterCount}) on ${targetClass.name}",
            )
            return
        }

        usesLegacyCoexStartFlag = true
        val constructors =
            targetClass.declaredConstructors.filter { ctor ->
                ctor.parameterTypes.any { it.name == PROMPT_VIEW_MODEL_CLASS }
            }
        if (constructors.isEmpty()) {
            module.log(Log.WARN, TAG, "$TARGET_METHOD_ADD_BIOMETRIC_VIEW and PromptViewModel constructor not found on ${targetClass.name}")
            return
        }

        constructors.forEach { ctor ->
            ctor.isAccessible = true
            module.hook(ctor).intercept { chain ->
                val result = chain.proceed()
                val authContainerView = chain.thisObject as? View
                val promptViewModel =
                    authContainerView?.let { runCatching { promptViewModelField?.get(it) }.getOrNull() }
                        ?: chain.args.firstOrNull { it != null && it.javaClass.name == PROMPT_VIEW_MODEL_CLASS }
                if (authContainerView != null && promptViewModel != null) {
                    maybeEnableSimultaneousCoex(authContainerView, promptViewModel)
                }
                result
            }
        }
        module.log(
            Log.INFO,
            TAG,
            "hooked AuthContainerView constructor Coex fallback count=${constructors.size} on ${targetClass.name}",
        )
    }

    private fun maybeEnableSimultaneousCoex(
        authContainerView: View,
        promptViewModel: Any,
    ) {
        val opPackageName = readOpPackageName(authContainerView)
        val isAllowed = ConfigClient.isAllowed(authContainerView.context, opPackageName)
        if (isAllowed && isCoexPrompt(authContainerView)) {
            enableSimultaneousCoex(promptViewModel, opPackageName)
        }
    }

    private fun overrideRequireConfirmationForCoex(authContainerView: View): Any? {
        val field = requireConfirmationField ?: return null
        val opPackageName = readOpPackageName(authContainerView)
        if (!ConfigClient.isAllowed(authContainerView.context, opPackageName) || !isCoexPrompt(authContainerView)) {
            return null
        }
        val config = runCatching { configField?.get(authContainerView) }.getOrNull() ?: return null
        val prev = runCatching { field.getBoolean(config) }.getOrNull() ?: return null
        if (prev) return null
        return runCatching {
            field.setBoolean(config, true)
            module.log(Log.INFO, TAG, "forced startFingerprintNow=true during onDialogAnimatedIn pkg=$opPackageName")
            config
        }.getOrNull()
    }

    private fun isCoexPrompt(authContainerView: View): Boolean {
        val config = runCatching { configField?.get(authContainerView) }.getOrNull() ?: return false
        val sensorIds = runCatching { sensorIdsField?.get(config) as? IntArray }.getOrNull() ?: return false
        if (sensorIds.size < 2) return false

        val fpProps = runCatching { fpPropsField?.get(authContainerView) as? List<*> }.getOrNull() ?: return false
        val faceProps = runCatching { facePropsField?.get(authContainerView) as? List<*> }.getOrNull() ?: return false
        if (fpProps.isEmpty() || faceProps.isEmpty()) return false

        return hasMatchingSensor(fpProps, sensorIds) && hasMatchingSensor(faceProps, sensorIds)
    }

    private fun hasMatchingSensor(
        props: List<*>,
        sensorIds: IntArray,
    ): Boolean =
        props.any { prop ->
            val id = readSensorPropId(prop) ?: return@any false
            id in sensorIds
        }

    private fun readSensorPropId(prop: Any?): Int? {
        if (prop == null) return null
        val field =
            sensorPropIdField ?: run {
                var current: Class<*>? = prop.javaClass
                var found: Field? = null
                while (current != null && found == null) {
                    found = current.declaredFields.firstOrNull { it.name == "sensorId" }
                    current = current.superclass
                }
                found?.apply { isAccessible = true }?.also { sensorPropIdField = it }
            }
        return runCatching { field?.getInt(prop) }.getOrNull()
    }

    private fun enableSimultaneousCoex(
        promptViewModel: Any,
        opPackageName: String,
    ) {
        runCatching {
            val method =
                ensureFingerprintStartedMethod ?: promptViewModel.javaClass.declaredMethods
                    .firstOrNull {
                        it.name == "ensureFingerprintHasStarted" &&
                            it.parameterCount == 1 &&
                            it.parameterTypes[0] == Boolean::class.javaPrimitiveType
                    }?.apply { isAccessible = true }
                    ?.also { ensureFingerprintStartedMethod = it }

            if (method == null) {
                module.log(Log.WARN, TAG, "ensureFingerprintHasStarted(boolean) not found on ${promptViewModel.javaClass.name}")
                return
            }

            // isDelayed = false -> sets _fingerprintStartMode = FingerprintStartMode.Normal
            method.invoke(promptViewModel, false)
            module.log(Log.INFO, TAG, "enabled simultaneous face+fingerprint coex pkg=$opPackageName")
        }.onFailure {
            module.log(Log.ERROR, TAG, "failed to enable simultaneous coex pkg=$opPackageName", it)
        }
    }

    /**
     * Preserves success dismissal reasons across AOSP/ColorOS's STATE_ANIMATING_IN -> STATE_PENDING_DISMISS
     * deferral so onDialogAnimatedIn() does not overwrite biometric confirmation with DISMISSED_USER_CANCELED.
     */
    private fun hookAnimateAway(targetClass: Class<*>) {
        val animateAwayMethod =
            targetClass.declaredMethods.firstOrNull {
                it.name == "animateAway" &&
                    it.parameterCount == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }
                ?: targetClass.declaredMethods.firstOrNull {
                    it.name == "animateAway" &&
                        it.parameterCount == 1 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType
                }

        if (animateAwayMethod == null) {
            module.log(Log.WARN, TAG, "animateAway not found on ${targetClass.name}")
            return
        }

        animateAwayMethod.isAccessible = true
        module.hook(animateAwayMethod).intercept { chain ->
            val authContainerView = chain.thisObject as? View
            val reason = chain.getArg(0) as? Int
            if (authContainerView == null || reason == null) {
                return@intercept chain.proceed()
            }

            val sendReason =
                if (chain.args.size >= 2) {
                    chain.getArg(1) as? Boolean ?: true
                } else {
                    true
                }

            val replay = replayingDismissReason.get()
            if (replay != null && replay.first === authContainerView) {
                replayingDismissReason.remove()
                if (reason == DISMISSED_USER_CANCELED) {
                    val restoredReason = replay.second
                    val opPackageName = readOpPackageName(authContainerView)
                    module.log(
                        Log.INFO,
                        TAG,
                        "restored deferred dismiss reason=$restoredReason (was USER_CANCELED) pkg=$opPackageName",
                    )
                    val updatedArgs = chain.args.toTypedArray()
                    updatedArgs[0] = restoredReason
                    return@intercept chain.proceed(updatedArgs)
                }
            }

            val containerState = readContainerState(authContainerView)
            if (containerState == CONTAINER_STATE_ANIMATING_IN && sendReason && isSuccessDismissReason(reason)) {
                pendingDismissReasons[authContainerView] = reason
                confirmedViews.add(authContainerView)
                pendingConfirmViews.remove(authContainerView)
                val opPackageName = readOpPackageName(authContainerView)
                module.log(
                    Log.INFO,
                    TAG,
                    "saved deferred dismiss reason=$reason during animate-in pkg=$opPackageName",
                )
            } else {
                if (containerState != CONTAINER_STATE_ANIMATING_IN) {
                    pendingDismissReasons.remove(authContainerView)
                }
                if (sendReason && isSuccessDismissReason(reason)) {
                    confirmedViews.add(authContainerView)
                    pendingConfirmViews.remove(authContainerView)
                }
            }

            chain.proceed()
        }
        module.log(
            Log.INFO,
            TAG,
            "hooked ${animateAwayMethod.name}(params=${animateAwayMethod.parameterCount}) on ${targetClass.name}",
        )
    }

    private fun hookAuthController(classLoader: ClassLoader) {
        val authControllerClass = runCatching { classLoader.loadClass(AUTH_CONTROLLER_CLASS) }.getOrNull()
        if (authControllerClass == null) {
            module.log(Log.WARN, TAG, "AuthController not found in classloader")
            return
        }

        currentDialogField = authControllerClass.fieldByBaseName("mCurrentDialog")

        // Hook onBiometricAuthenticated(int modality)
        val onBiometricAuthenticatedMethod =
            authControllerClass.declaredMethods.firstOrNull {
                it.name == "onBiometricAuthenticated" &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType
            }

        if (onBiometricAuthenticatedMethod != null) {
            onBiometricAuthenticatedMethod.isAccessible = true
            module.hook(onBiometricAuthenticatedMethod).intercept { chain ->
                val modality = chain.getArg(0) as? Int ?: 0
                val result = chain.proceed()

                // 严格限定认证模态：只有人脸认证成功 (TYPE_FACE == 8) 才触发自动继续
                if (modality != TYPE_FACE) {
                    module.log(Log.DEBUG, TAG, "ignored non-face modality=$modality on AuthController")
                    return@intercept result
                }

                val currentDialog =
                    (currentDialogField?.get(chain.thisObject) as? View)
                        ?: activeContainerView?.get()

                if (currentDialog == null) {
                    module.log(Log.WARN, TAG, "face authenticated but current dialog is null")
                    return@intercept result
                }

                val context = currentDialog.context
                val opPackageName = readOpPackageName(currentDialog)

                if (!ConfigClient.isAllowed(context, opPackageName)) {
                    module.log(Log.INFO, TAG, "skipped face confirm by rule for pkg=$opPackageName")
                    return@intercept result
                }

                // 调度人脸确认：若入场动画尚未完成，则延迟至入场后确认，避免底层触发 USER_CANCELED 状态竞态
                scheduleFaceConfirm(currentDialog, opPackageName)
                result
            }
            module.log(Log.INFO, TAG, "hooked onBiometricAuthenticated on ${authControllerClass.name}")
        } else {
            module.log(Log.WARN, TAG, "onBiometricAuthenticated not found on ${authControllerClass.name}")
        }
    }

    private fun scheduleFaceConfirm(
        authContainerView: View,
        opPackageName: String,
    ) {
        if (confirmedViews.contains(authContainerView)) {
            return
        }

        val isAnimatedIn = animatedInViews.contains(authContainerView) || isContainerStateReady(authContainerView)
        if (isAnimatedIn) {
            module.log(Log.INFO, TAG, "face authenticated after dialog ready, confirming pkg=$opPackageName")
            authContainerView.post {
                triggerFaceConfirm(authContainerView, opPackageName)
            }
        } else {
            module.log(
                Log.INFO,
                TAG,
                "face authenticated before dialog animated in, deferring confirm pkg=$opPackageName",
            )
            pendingConfirmViews[authContainerView] = opPackageName

            // Fallback timeout to prevent permanent hang if onDialogAnimatedIn is skipped on certain vendor ROMs
            authContainerView.postDelayed({
                val pendingPkg = pendingConfirmViews.remove(authContainerView)
                if (pendingPkg != null && !confirmedViews.contains(authContainerView)) {
                    module.log(Log.WARN, TAG, "fallback confirm triggered after timeout for pkg=$pendingPkg")
                    triggerFaceConfirm(authContainerView, pendingPkg)
                }
            }, DEFERRED_FALLBACK_TIMEOUT_MS)
        }
    }

    private fun isSuccessDismissReason(reason: Int): Boolean =
        reason == DISMISSED_BUTTON_POSITIVE ||
            reason == DISMISSED_BIOMETRIC_AUTHENTICATED ||
            reason == DISMISSED_CREDENTIAL_AUTHENTICATED

    private fun readContainerState(authContainerView: View): Int? =
        runCatching {
            containerStateField?.getInt(authContainerView)
        }.getOrNull()

    private fun isContainerStateReady(authContainerView: View): Boolean {
        val state = readContainerState(authContainerView) ?: return false
        // STATE_ANIMATING_IN is typically 1; states >= 3 represent fully shown/ready states
        return state >= 3
    }

    private fun triggerFaceConfirm(
        authContainerView: View,
        opPackageName: String,
    ) {
        if (confirmedViews.contains(authContainerView)) {
            return
        }
        confirmedViews.add(authContainerView)

        val context = authContainerView.context
        if (confirmButtonId == 0) {
            @SuppressLint("DiscouragedApi")
            val id = context.resources.getIdentifier(BUTTON_CONFIRM_ID, "id", context.packageName)
            confirmButtonId = id
        }
        val buttonId = confirmButtonId

        if (buttonId == 0) {
            module.log(Log.WARN, TAG, "confirm button missing id pkg=$opPackageName")
            return
        }

        val startUptimeMs = SystemClock.uptimeMillis()
        if (clickConfirm(authContainerView, buttonId, opPackageName, startUptimeMs)) {
            return
        }

        retryUntilShown(authContainerView, buttonId, opPackageName, startUptimeMs)
    }

    private fun Class<*>.zeroArgMethodByBaseName(base: String): Method? {
        val zeroArg = declaredMethods.filter { it.parameterCount == 0 }
        return zeroArg.firstOrNull { it.name == base }
            ?: zeroArg.firstOrNull { it.name.startsWith("$base\$") }
    }

    private fun Class<*>.fieldByBaseName(base: String): Field? {
        val field =
            declaredFields.firstOrNull { it.name == base }
                ?: declaredFields.firstOrNull { it.name.startsWith("$base\$") }
        return field?.apply { isAccessible = true }
    }

    private fun readOpPackageName(authContainerView: View): String {
        // Try getOpPackageName()
        runCatching {
            val m =
                authContainerView.javaClass.methods.firstOrNull {
                    it.name == "getOpPackageName" && it.parameterCount == 0
                }
            (m?.invoke(authContainerView) as? String)?.takeIf { it.isNotBlank() }
        }.getOrNull()?.let { return it }

        // Fallback to mConfig.mOpPackageName
        return runCatching {
            val config = configField?.get(authContainerView) ?: return@runCatching null
            opPackageNameField?.get(config) as? String
        }.getOrNull() ?: "unknown"
    }

    private fun clickConfirm(
        parentView: View,
        buttonId: Int,
        opPackageName: String,
        startUptimeMs: Long,
    ): Boolean {
        val button = parentView.findViewById<View?>(buttonId)
        if (button == null || !button.isShown || !button.isEnabled) return false
        button.performClick()
        val latencyMs = SystemClock.uptimeMillis() - startUptimeMs
        module.log(Log.INFO, TAG, "face confirm clicked pkg=$opPackageName latencyMs=$latencyMs")
        return true
    }

    private fun retryUntilShown(
        parentView: View,
        buttonId: Int,
        opPackageName: String,
        startUptimeMs: Long,
    ) {
        parentView.postOnAnimation {
            if (clickConfirm(parentView, buttonId, opPackageName, startUptimeMs)) {
                return@postOnAnimation
            }
            val elapsedMs = SystemClock.uptimeMillis() - startUptimeMs
            if (elapsedMs >= EVENT_MAX_WAIT_MS) {
                module.log(Log.WARN, TAG, "face confirm button not found pkg=$opPackageName waitMs=$elapsedMs")
                return@postOnAnimation
            }
            retryUntilShown(parentView, buttonId, opPackageName, startUptimeMs)
        }
    }
}
