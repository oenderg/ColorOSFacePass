package io.github.yukino1111.colorosfacepass.hook

import android.content.Context
import android.os.Binder
import android.os.UserManager
import android.util.Log
import io.github.yukino1111.colorosfacepass.data.BiometricPolicy
import io.github.yukino1111.colorosfacepass.data.ConfigClient
import io.github.yukino1111.colorosfacepass.module
import java.util.concurrent.ConcurrentHashMap

/**
 * Face for ColorOS app clones ("MultiApp" users of type profile.CLONE: 999, 998, 997, …). ColorOS already maps a clone's fingerprint requests to the
 * main user (`[MultiAppBio] … map userId=999 to USER_SYSTEM`); face has no such mapping, so PreAuthInfo reports
 * face as not enrolled (status 7) for the clone. For allowed apps and requests without a Keystore key, this hooks
 * the face authenticator so the clone uses the main user's face:
 *
 * - `FaceAuthenticator#hasEnrolledTemplates(userId, opPackageName)`: eligibility (called inside PreAuthInfo.create).
 * - `FaceAuthenticator#prepareForAuthentication(…, operationId, userId, …, opPackageName, …)`: the face client.
 *
 * By default neither `getAuthenticatorId` nor the enrolment check inside `getAuthenticatorIds` is mapped: the clone's existing keys only carry
 * the fingerprint id, and a new face id in `getAuthenticatorIds` makes Android report them as permanently invalidated. With the opt-in
 * `clone_face_keys` setting (and Hardware Keystore Face Unlock) both are mapped inside `getAuthenticatorIds`, and key-bound clone requests are
 * mapped too: existing clone keys are invalidated once, and keys created afterwards accept face.
 */
object MultiAppFaceHook {
    private const val TAG = "MultiAppFace"
    private const val FACE_AUTHENTICATOR = "com.android.server.biometrics.sensors.face.FaceAuthenticator"

    fun hook(classLoader: ClassLoader) {
        runCatching {
            val authenticator = Class.forName(FACE_AUTHENTICATOR, false, classLoader)
            val int = Int::class.javaPrimitiveType
            val long = Long::class.javaPrimitiveType

            val hasEnrolled =
                authenticator.getDeclaredMethod("hasEnrolledTemplates", int, String::class.java).apply { isAccessible = true }
            module.hook(hasEnrolled).intercept { chain ->
                val userId = chain.getArg(0) as? Int ?: return@intercept chain.proceed()
                val pkg = chain.getArg(1) as? String ?: return@intercept chain.proceed()
                // Keystore's id list (getAuthenticatorIds) also asks this. A face id appearing there for a clone makes
                // its existing keys look invalidated, so it is only reported with the clone keys toggle on.
                if (ColorOSFaceFixHook.isInGetAuthenticatorIds()) {
                    val listUser = idListUser(userId) ?: return@intercept chain.proceed()
                    val result = chain.proceed(arrayOf(listUser, pkg))
                    module.log(Log.INFO, TAG, "clone id list: face enrolment user=$userId -> $listUser enrolled=$result")
                    return@intercept result
                }
                if (!ColorOSFaceFixHook.isCheckingPromptSensors()) return@intercept chain.proceed()
                val operationId = ColorOSFaceFixHook.currentOperationIdForCreate()
                val mapped = mappedUser(userId, operationId, pkg) ?: return@intercept chain.proceed()
                val result = chain.proceed(arrayOf(mapped, pkg))
                module.log(Log.INFO, TAG, "clone face enrolment pkg=$pkg user=$userId -> $mapped enrolled=$result")
                result
            }

            val authenticatorId =
                authenticator.getDeclaredMethod("getAuthenticatorId", int).apply { isAccessible = true }
            module.hook(authenticatorId).intercept { chain ->
                if (!ColorOSFaceFixHook.isInGetAuthenticatorIds()) return@intercept chain.proceed()
                val userId = chain.getArg(0) as? Int ?: return@intercept chain.proceed()
                val listUser = idListUser(userId) ?: return@intercept chain.proceed()
                val result = chain.proceed(arrayOf(listUser))
                module.log(Log.INFO, TAG, "clone id list: face authenticatorId user=$userId -> $listUser")
                result
            }

            val prepare =
                authenticator.declaredMethods.firstOrNull {
                    it.name == "prepareForAuthentication" && it.parameterTypes.size >= 6
                } ?: throw NoSuchMethodException("FaceAuthenticator#prepareForAuthentication not found")
            prepare.isAccessible = true
            val types = prepare.parameterTypes
            val operationIndex = types.indexOf(long)
            // (requireConfirmation, token, operationId, userId, sensorReceiver, opPackageName, …): first int after the long.
            val userIndex = (operationIndex + 1 until types.size).firstOrNull { types[it] == int } ?: -1
            val packageIndex = types.indexOfFirst { it == String::class.java }
            check(operationIndex >= 0 && userIndex >= 0 && packageIndex >= 0) { "unexpected signature $prepare" }

            module.hook(prepare).intercept { chain ->
                val userId = chain.getArg(userIndex) as? Int ?: return@intercept chain.proceed()
                val pkg = chain.getArg(packageIndex) as? String ?: return@intercept chain.proceed()
                val operationId = chain.getArg(operationIndex) as? Long ?: 0L
                val mapped = mappedUser(userId, operationId, pkg) ?: return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                args[userIndex] = mapped
                module.log(Log.INFO, TAG, "clone face authentication pkg=$pkg user=$userId -> $mapped")
                chain.proceed(args)
            }
            module.log(Log.INFO, TAG, "hooked FaceAuthenticator for app clones")
        }.onFailure {
            module.log(Log.ERROR, TAG, "failed to hook FaceAuthenticator for app clones", it)
        }
    }

    private fun mappedUser(
        userId: Int,
        operationId: Long,
        pkg: String,
    ): Int? {
        if (userId == BiometricPolicy.USER_SYSTEM || pkg == "android") return null
        val parent = cloneParentOf(userId) ?: return null
        return BiometricPolicy.faceUserForCloneRequest(
            userId,
            parent,
            operationId,
            ColorOSFaceFixHook.isPackageAllowed(pkg),
            cloneKeysEnabled = operationId != 0L && cloneKeysEnabled(),
        )
    }

    /** The user whose face to report in a clone's Keystore id list, or null (toggle off / not a clone). */
    private fun idListUser(userId: Int): Int? {
        if (userId == BiometricPolicy.USER_SYSTEM) return null
        val parent = cloneParentOf(userId) ?: return null
        return BiometricPolicy.faceUserForCloneIdList(userId, parent, cloneKeysEnabled())
    }

    /** clone_face_keys only counts with hardware_crypto on: face tokens are only promoted for keys then. */
    private fun cloneKeysEnabled(): Boolean =
        ColorOSFaceFixHook.isHardwareCryptoOn() && ConfigClient.isCloneFaceKeysEnabled(systemContext())

    /** userId -> parent user if it is an app clone, else -1. Clone ids are stable, so lookups are cached. */
    private val cloneParents = ConcurrentHashMap<Int, Int>()

    private fun cloneParentOf(userId: Int): Int? {
        cloneParents[userId]?.let { return it.takeIf { p -> p >= 0 } }
        val ident = Binder.clearCallingIdentity()
        val parent =
            runCatching {
                val context = systemContext() ?: error("no system context")
                val userManager = context.getSystemService(UserManager::class.java) ?: error("no UserManager")
                val info =
                    UserManager::class.java
                        .getMethod("getUserInfo", Int::class.javaPrimitiveType)
                        .invoke(userManager, userId) ?: return@runCatching -1
                val type = info.javaClass.getField("userType").get(info) as? String
                val group = info.javaClass.getField("profileGroupId").getInt(info)
                if (type == BiometricPolicy.CLONE_USER_TYPE && group >= 0 && group != userId) group else -1
            }.also { Binder.restoreCallingIdentity(ident) }
                .getOrElse {
                    module.log(Log.WARN, TAG, "user $userId lookup failed (${it.javaClass.simpleName}); assuming 999 is the only clone")
                    return if (userId == BiometricPolicy.MULTI_APP_USER_ID) BiometricPolicy.USER_SYSTEM else null
                }
        cloneParents[userId] = parent
        if (parent >= 0) module.log(Log.INFO, TAG, "user $userId is an app clone of user $parent")
        return parent.takeIf { it >= 0 }
    }

    private fun systemContext(): Context? =
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val current = at.getDeclaredMethod("currentActivityThread").invoke(null) ?: return null
            at.getDeclaredMethod("getSystemContext").invoke(current) as? Context
        }.getOrNull()
}
