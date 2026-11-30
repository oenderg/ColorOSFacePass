package io.github.yukino1111.colorosfacepass

import io.github.yukino1111.colorosfacepass.data.LockscreenPayPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockscreenPayPolicyTest {
    private val allowAll: (String) -> Boolean = { true }
    private val denyAll: (String) -> Boolean = { false }
    private val hceApps = setOf("com.example.bank")
    private val hasHce: (String) -> Boolean = { it in hceApps }

    @Test
    fun `app id and user uid math`() {
        assertEquals(1027, LockscreenPayPolicy.appIdOf(1027))
        assertEquals(1027, LockscreenPayPolicy.appIdOf(1_001_027))
        assertEquals(10_123, LockscreenPayPolicy.appIdOf(1_010_123))
        assertEquals(0, LockscreenPayPolicy.firstUidOfUser(0))
        assertEquals(1_000_000, LockscreenPayPolicy.firstUidOfUser(10))
    }

    @Test
    fun `window expires after three minutes`() {
        val start = 1_000L
        assertFalse(LockscreenPayPolicy.isWindowExpired(start, start))
        assertFalse(LockscreenPayPolicy.isWindowExpired(start + LockscreenPayPolicy.MAX_UNLOCK_WINDOW_MS, start))
        assertTrue(LockscreenPayPolicy.isWindowExpired(start + LockscreenPayPolicy.MAX_UNLOCK_WINDOW_MS + 1, start))
    }

    @Test
    fun `nfc service is eligible in every user`() {
        assertTrue(LockscreenPayPolicy.shouldReportUnlocked(1027, emptyList(), denyAll, hasHce))
        assertTrue(LockscreenPayPolicy.shouldReportUnlocked(1_001_027, emptyList(), denyAll, hasHce))
    }

    @Test
    fun `other system uids are never eligible`() {
        assertFalse(LockscreenPayPolicy.shouldReportUnlocked(1000, listOf("android"), allowAll) { true })
        assertFalse(LockscreenPayPolicy.shouldReportUnlocked(9_999, listOf("com.android.nfc"), allowAll) { true })
    }

    @Test
    fun `google payment packages are eligible regardless of package rule`() {
        for (pkg in LockscreenPayPolicy.SYSTEM_PAYMENT_PACKAGES) {
            assertTrue(LockscreenPayPolicy.shouldReportUnlocked(10_100, listOf(pkg), denyAll, hasHce))
        }
    }

    @Test
    fun `hce payment apps are eligible only when the package rule allows them`() {
        assertTrue(LockscreenPayPolicy.shouldReportUnlocked(10_200, listOf("com.example.bank"), allowAll, hasHce))
        assertFalse(LockscreenPayPolicy.shouldReportUnlocked(10_200, listOf("com.example.bank"), denyAll, hasHce))
    }

    @Test
    fun `allowed apps without an hce service keep the real keyguard state`() {
        assertFalse(LockscreenPayPolicy.shouldReportUnlocked(10_300, listOf("com.example.game"), allowAll, hasHce))
        assertFalse(LockscreenPayPolicy.shouldReportUnlocked(10_300, emptyList(), allowAll, hasHce))
    }

    @Test
    fun `shared uid is eligible when any package qualifies`() {
        val shared = listOf("com.example.game", "com.example.bank")
        assertTrue(LockscreenPayPolicy.shouldReportUnlocked(10_400, shared, allowAll, hasHce))
    }
}
