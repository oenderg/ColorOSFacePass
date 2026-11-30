package io.github.yukino1111.colorosfacepass.data

internal object BiometricPolicy {
    const val OEM_STRENGTH_MASK = 4095
    const val STRONG_AUTHENTICATORS = 15
    const val WEAK_AUTHENTICATORS = 255
    const val TYPE_FACE = 8
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    const val CODEBOOK_PACKAGE = "com.coloros.codebook"

    /** The first ColorOS app-clone ("MultiApp") user; further clones get 998, 997, … They have no face of their own. */
    const val MULTI_APP_USER_ID = 999
    const val CLONE_USER_TYPE = "android.os.usertype.profile.CLONE"
    const val USER_SYSTEM = 0

    private const val HAT_LENGTH_BYTES = 69
    private const val HAT_MAC_START_INDEX = 37

    fun isPackageAllowedByRule(
        mode: String,
        packages: Set<String>,
        packageName: String,
    ): Boolean {
        val inList = packages.contains(packageName)
        return when (mode) {
            ConfigManager.MODE_WHITELIST -> inList
            ConfigManager.MODE_BLACKLIST -> !inList
            else -> true
        }
    }

    fun shouldUpgradeFaceEligibility(
        packageName: String?,
        modality: Int?,
        operationId: Long,
        hardwareCryptoEnabled: Boolean,
        isPackageAllowed: (String) -> Boolean,
    ): Boolean {
        if (packageName == null || packageName == SYSTEM_UI_PACKAGE || packageName == CODEBOOK_PACKAGE) {
            return false
        }
        if (modality != TYPE_FACE) {
            return false
        }
        if (operationId != 0L && !hardwareCryptoEnabled) {
            return false
        }
        return isPackageAllowed(packageName)
    }

    fun isAtLeastStrengthNative(
        sensorStrength: Int,
        requestedStrength: Int,
    ): Boolean {
        val maskedStrength = sensorStrength and 32767
        if (((requestedStrength.inv()) and maskedStrength) != 0) return false
        var candidate = 1
        while (candidate <= requestedStrength) {
            if (candidate == maskedStrength) return true
            candidate = (candidate shl 1) or 1
        }
        return false
    }

    fun hasValidHardwareAuthTokenMac(token: ByteArray?): Boolean =
        token != null &&
            token.size == HAT_LENGTH_BYTES &&
            (HAT_MAC_START_INDEX until HAT_LENGTH_BYTES).any { token[it].toInt() != 0 }

    fun filterNonZeroAuthenticatorIds(ids: LongArray?): LongArray? = ids?.filter { it != 0L }?.toLongArray()

    /**
     * A legacy FingerprintManager prompt (`PromptInfo#isForLegacyFingerprintManager`) is limited to the one
     * fingerprint sensor. Returns that sensor list with [faceSensorId] added, or null when the list is not
     * exactly one other sensor (nothing to widen).
     */
    fun legacyPromptSensorIdsWithFace(
        requestedSensorIds: List<*>?,
        faceSensorId: Int,
    ): List<Int>? {
        val only = requestedSensorIds?.singleOrNull() as? Int ?: return null
        if (only == faceSensorId) return null
        return listOf(only, faceSensorId)
    }

    fun isCoexSensorSet(
        sensorIds: IntArray?,
        fpSensorIds: Collection<Int>,
        faceSensorIds: Collection<Int>,
    ): Boolean {
        if (sensorIds == null || sensorIds.size < 2) return false
        if (fpSensorIds.isEmpty() || faceSensorIds.isEmpty()) return false
        return fpSensorIds.any { it in sensorIds } && faceSensorIds.any { it in sensorIds }
    }

    /**
     * ColorOS lends an app clone (a `profile.CLONE` user such as 999, 998, 997) the main user's fingerprint by mapping
     * its user id to its parent; face gets no such mapping. Returns the user whose face should answer a clone's
     * prompt, or null to leave it alone. [cloneParent] is the parent of [userId] if it is a clone, else null.
     * Key-bound requests (operationId != 0) need [cloneKeysEnabled]: only then does the clone's biometric id list
     * contain face, so the clone's keys can accept a face token.
     */
    fun faceUserForCloneRequest(
        userId: Int,
        cloneParent: Int?,
        operationId: Long,
        packageAllowed: Boolean,
        cloneKeysEnabled: Boolean = false,
    ): Int? {
        if (cloneParent == null || cloneParent == userId || !packageAllowed) return null
        if (operationId != 0L && !cloneKeysEnabled) return null
        return cloneParent
    }

    /**
     * For Keystore's biometric id list of a clone (getAuthenticatorIds): the user whose face id to report, or null to
     * leave face out. Off by default, because a new id in that list makes Android report every existing biometric
     * key of the clone's apps as permanently invalidated (one-time re-enrolment in those apps).
     */
    fun faceUserForCloneIdList(
        userId: Int,
        cloneParent: Int?,
        cloneKeysEnabled: Boolean,
    ): Int? = if (cloneKeysEnabled && cloneParent != null && cloneParent != userId) cloneParent else null
}
