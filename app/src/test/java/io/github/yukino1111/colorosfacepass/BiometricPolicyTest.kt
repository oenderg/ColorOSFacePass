package io.github.yukino1111.colorosfacepass

import io.github.yukino1111.colorosfacepass.data.BiometricPolicy
import io.github.yukino1111.colorosfacepass.data.ConfigManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiometricPolicyTest {
    @Test
    fun `package rule handles whitelist and blacklist`() {
        val packages = setOf("com.example.allowed")

        assertTrue(BiometricPolicy.isPackageAllowedByRule(ConfigManager.MODE_WHITELIST, packages, "com.example.allowed"))
        assertFalse(BiometricPolicy.isPackageAllowedByRule(ConfigManager.MODE_WHITELIST, packages, "com.example.other"))

        assertFalse(BiometricPolicy.isPackageAllowedByRule(ConfigManager.MODE_BLACKLIST, packages, "com.example.allowed"))
        assertTrue(BiometricPolicy.isPackageAllowedByRule(ConfigManager.MODE_BLACKLIST, packages, "com.example.other"))
    }

    @Test
    fun `upgrade eligibility blocks systemui codebook and non-face modalities`() {
        val alwaysAllow: (String) -> Boolean = { true }

        assertFalse(
            BiometricPolicy.shouldUpgradeFaceEligibility(
                packageName = null,
                modality = BiometricPolicy.TYPE_FACE,
                operationId = 0L,
                hardwareCryptoEnabled = true,
                isPackageAllowed = alwaysAllow,
            ),
        )
        assertFalse(
            BiometricPolicy.shouldUpgradeFaceEligibility(
                packageName = BiometricPolicy.SYSTEM_UI_PACKAGE,
                modality = BiometricPolicy.TYPE_FACE,
                operationId = 0L,
                hardwareCryptoEnabled = true,
                isPackageAllowed = alwaysAllow,
            ),
        )
        assertFalse(
            BiometricPolicy.shouldUpgradeFaceEligibility(
                packageName = BiometricPolicy.CODEBOOK_PACKAGE,
                modality = BiometricPolicy.TYPE_FACE,
                operationId = 0L,
                hardwareCryptoEnabled = true,
                isPackageAllowed = alwaysAllow,
            ),
        )
        assertFalse(
            BiometricPolicy.shouldUpgradeFaceEligibility(
                packageName = "com.example.app",
                modality = 2,
                operationId = 0L,
                hardwareCryptoEnabled = true,
                isPackageAllowed = alwaysAllow,
            ),
        )
    }

    @Test
    fun `upgrade eligibility gates key-bound requests on hardware crypto toggle`() {
        val pkg = "com.example.bank"

        assertTrue(
            BiometricPolicy.shouldUpgradeFaceEligibility(
                packageName = pkg,
                modality = BiometricPolicy.TYPE_FACE,
                operationId = 0L,
                hardwareCryptoEnabled = false,
                isPackageAllowed = { true },
            ),
        )
        assertFalse(
            BiometricPolicy.shouldUpgradeFaceEligibility(
                packageName = pkg,
                modality = BiometricPolicy.TYPE_FACE,
                operationId = 12345L,
                hardwareCryptoEnabled = false,
                isPackageAllowed = { true },
            ),
        )
        assertTrue(
            BiometricPolicy.shouldUpgradeFaceEligibility(
                packageName = pkg,
                modality = BiometricPolicy.TYPE_FACE,
                operationId = 12345L,
                hardwareCryptoEnabled = true,
                isPackageAllowed = { true },
            ),
        )
        assertFalse(
            BiometricPolicy.shouldUpgradeFaceEligibility(
                packageName = pkg,
                modality = BiometricPolicy.TYPE_FACE,
                operationId = 12345L,
                hardwareCryptoEnabled = true,
                isPackageAllowed = { false },
            ),
        )
    }

    @Test
    fun `native strength check matches ColorOS bitmask semantics`() {
        assertTrue(BiometricPolicy.isAtLeastStrengthNative(15, 15))
        assertTrue(BiometricPolicy.isAtLeastStrengthNative(15, 255))
        assertTrue(BiometricPolicy.isAtLeastStrengthNative(255, 255))
        assertFalse(BiometricPolicy.isAtLeastStrengthNative(255, 15))
        assertFalse(BiometricPolicy.isAtLeastStrengthNative(4095, 15))
        assertFalse(BiometricPolicy.isAtLeastStrengthNative(4095, 255))
    }

    @Test
    fun `hardware auth token MAC validation checks length and MAC slice`() {
        assertFalse(BiometricPolicy.hasValidHardwareAuthTokenMac(null))
        assertFalse(BiometricPolicy.hasValidHardwareAuthTokenMac(ByteArray(68)))
        assertFalse(BiometricPolicy.hasValidHardwareAuthTokenMac(ByteArray(69)))

        val headerOnly = ByteArray(69)
        headerOnly[0] = 1
        headerOnly[36] = 2
        assertFalse(BiometricPolicy.hasValidHardwareAuthTokenMac(headerOnly))

        val valid = ByteArray(69)
        valid[68] = 1
        assertTrue(BiometricPolicy.hasValidHardwareAuthTokenMac(valid))
    }

    @Test
    fun `authenticator id filter drops zeros and preserves nulls`() {
        assertNull(BiometricPolicy.filterNonZeroAuthenticatorIds(null))
        assertArrayEquals(
            longArrayOf(-819562300676786069L, 1688448399366335924L),
            BiometricPolicy.filterNonZeroAuthenticatorIds(
                longArrayOf(-819562300676786069L, 0L, 1688448399366335924L),
            ),
        )
    }

    @Test
    fun `coex sensor set requires both fingerprint and face in active sensors`() {
        assertFalse(BiometricPolicy.isCoexSensorSet(null, listOf(1), listOf(4)))
        assertFalse(BiometricPolicy.isCoexSensorSet(intArrayOf(4), listOf(1), listOf(4)))
        assertFalse(BiometricPolicy.isCoexSensorSet(intArrayOf(1, 2), listOf(1), listOf(4)))
        assertFalse(BiometricPolicy.isCoexSensorSet(intArrayOf(1, 4), emptyList(), listOf(4)))
        assertTrue(BiometricPolicy.isCoexSensorSet(intArrayOf(1, 4), listOf(1), listOf(4)))
    }

    @Test
    fun `legacy prompt sensor list gains face only when it holds exactly one other sensor`() {
        assertEquals(listOf(1, 4), BiometricPolicy.legacyPromptSensorIdsWithFace(listOf(1), faceSensorId = 4))
        assertNull(BiometricPolicy.legacyPromptSensorIdsWithFace(emptyList<Int>(), faceSensorId = 4))
        assertNull(BiometricPolicy.legacyPromptSensorIdsWithFace(listOf(4), faceSensorId = 4))
        assertNull(BiometricPolicy.legacyPromptSensorIdsWithFace(listOf(1, 4), faceSensorId = 4))
        assertNull(BiometricPolicy.legacyPromptSensorIdsWithFace(null, faceSensorId = 4))
    }

    @Test
    fun `clone face requests map to the parent user only without a key and for allowed apps`() {
        for (clone in listOf(999, 998, 997)) {
            assertEquals(0, BiometricPolicy.faceUserForCloneRequest(clone, cloneParent = 0, operationId = 0L, packageAllowed = true))
        }
        assertNull(BiometricPolicy.faceUserForCloneRequest(999, cloneParent = 0, operationId = 42L, packageAllowed = true))
        assertNull(BiometricPolicy.faceUserForCloneRequest(999, cloneParent = 0, operationId = 0L, packageAllowed = false))
        assertNull(BiometricPolicy.faceUserForCloneRequest(0, cloneParent = null, operationId = 0L, packageAllowed = true))
        assertNull(BiometricPolicy.faceUserForCloneRequest(10, cloneParent = null, operationId = 0L, packageAllowed = true))
        assertNull(BiometricPolicy.faceUserForCloneRequest(5, cloneParent = 5, operationId = 0L, packageAllowed = true))
    }

    @Test
    fun `clone key-bound requests and id lists need the clone keys toggle`() {
        assertNull(BiometricPolicy.faceUserForCloneRequest(999, 0, operationId = 42L, packageAllowed = true, cloneKeysEnabled = false))
        assertEquals(0, BiometricPolicy.faceUserForCloneRequest(999, 0, operationId = 42L, packageAllowed = true, cloneKeysEnabled = true))
        assertNull(BiometricPolicy.faceUserForCloneRequest(999, 0, operationId = 42L, packageAllowed = false, cloneKeysEnabled = true))

        assertNull(BiometricPolicy.faceUserForCloneIdList(999, cloneParent = 0, cloneKeysEnabled = false))
        assertEquals(0, BiometricPolicy.faceUserForCloneIdList(998, cloneParent = 0, cloneKeysEnabled = true))
        assertNull(BiometricPolicy.faceUserForCloneIdList(0, cloneParent = null, cloneKeysEnabled = true))
    }
}
