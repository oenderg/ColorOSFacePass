package io.github.yukino1111.colorosfacepass.data

/**
 * Pure decision logic for the opt-in lockscreen face unlock NFC pay feature.
 *
 * After a lockscreen face unlock, `WindowManagerService#isKeyguardLocked()` is reported as `false`
 * only to the callers that need it for a tap-to-pay transaction, and only for a short window.
 */
internal object LockscreenPayPolicy {
    const val NFC_UID = 1027
    const val FIRST_APP_UID = 10_000
    const val PER_USER_RANGE = 100_000
    const val MAX_UNLOCK_WINDOW_MS = 180_000L

    /** Action of `android.nfc.cardemulation.HostApduService`; apps declaring it can handle tap-to-pay (HCE). */
    const val HOST_APDU_SERVICE_ACTION = "android.nfc.cardemulation.action.HOST_APDU_SERVICE"

    /** Packages that receive a targeted `ACTION_USER_PRESENT` after a lockscreen face unlock. */
    val USER_PRESENT_TARGET_PACKAGES = listOf("com.android.nfc", "com.google.android.gms")

    /** Google payment packages that are always eligible, regardless of the whitelist/blacklist rule. */
    val SYSTEM_PAYMENT_PACKAGES =
        setOf(
            "com.android.nfc",
            "com.google.android.gms",
            "com.google.android.apps.walletnfcrel",
        )

    fun appIdOf(uid: Int): Int = uid % PER_USER_RANGE

    fun firstUidOfUser(userId: Int): Int = userId * PER_USER_RANGE

    fun isWindowExpired(
        nowElapsedMs: Long,
        unlockedAtElapsedMs: Long,
    ): Boolean = nowElapsedMs - unlockedAtElapsedMs > MAX_UNLOCK_WINDOW_MS

    /**
     * Whether a caller with [callingUid] (owning [packages]) should see the keyguard as unlocked.
     *
     * - The NFC service is always eligible.
     * - Other system UIDs are never eligible.
     * - App UIDs are eligible only for Google's payment packages, or for HCE payment apps that the
     *   whitelist/blacklist rule allows. All other apps keep seeing the real keyguard state.
     */
    fun shouldReportUnlocked(
        callingUid: Int,
        packages: Collection<String>,
        isPackageAllowed: (String) -> Boolean,
        hasHostApduService: (String) -> Boolean,
    ): Boolean {
        val appId = appIdOf(callingUid)
        if (appId == NFC_UID) return true
        if (appId < FIRST_APP_UID) return false
        return packages.any { pkg ->
            pkg in SYSTEM_PAYMENT_PACKAGES || (hasHostApduService(pkg) && isPackageAllowed(pkg))
        }
    }
}
