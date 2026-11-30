package io.github.yukino1111.colorosfacepass

import io.github.yukino1111.colorosfacepass.hook.fieldByBaseName
import io.github.yukino1111.colorosfacepass.hook.findFieldInHierarchy
import io.github.yukino1111.colorosfacepass.hook.findMethodInHierarchy
import io.github.yukino1111.colorosfacepass.hook.zeroArgMethodByBaseName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ReflectionExtTest {
    private open class BaseSensor(
        @Suppress("unused") val sensorId: Int,
    ) {
        @Suppress("unused")
        private fun isBiometricPrompt(): Boolean = false
    }

    private class ChildFaceSensor(
        sensorId: Int,
        @Suppress("unused") val modality: Int,
    ) : BaseSensor(sensorId) {
        @Suppress("unused")
        private fun describe(prefix: String): String = "$prefix:$modality"
    }

    private class ObfuscatedContainer {
        @Suppress("ktlint:standard:property-naming", "unused")
        private val `configField$1` = "ok"

        @Suppress("unused")
        fun `onDialogAnimatedIn$1`(): String = "animated"

        @Suppress("unused")
        fun `onDialogAnimatedIn$1`(ignored: Int): String = "ignored:$ignored"
    }

    @Test
    fun `findFieldInHierarchy locates inherited and direct fields`() {
        val instance = ChildFaceSensor(sensorId = 4, modality = 8)
        val idField = instance.javaClass.findFieldInHierarchy("sensorId")
        val modalityField = instance.javaClass.findFieldInHierarchy("modality")

        assertNotNull(idField)
        assertNotNull(modalityField)
        assertEquals(4, idField?.getInt(instance))
        assertEquals(8, modalityField?.getInt(instance))
        assertNull(instance.javaClass.findFieldInHierarchy("missing"))
    }

    @Test
    fun `base name helpers match suffixed Kotlin or vendor members`() {
        val container = ObfuscatedContainer()
        val configField = container.javaClass.fieldByBaseName("configField")
        val animMethod = container.javaClass.zeroArgMethodByBaseName("onDialogAnimatedIn")

        assertNotNull(configField)
        assertEquals("ok", configField?.get(container))
        assertNotNull(animMethod)
        assertEquals("animated", animMethod?.invoke(container))
    }

    @Test
    fun `findMethodInHierarchy locates inherited private and parameterized methods`() {
        val instance = ChildFaceSensor(sensorId = 4, modality = 8)
        val inherited = instance.javaClass.findMethodInHierarchy("isBiometricPrompt")
        val direct = instance.javaClass.findMethodInHierarchy("describe", String::class.java)

        assertNotNull(inherited)
        assertEquals(false, inherited?.invoke(instance))
        assertNotNull(direct)
        assertEquals("face:8", direct?.invoke(instance, "face"))
        assertNull(instance.javaClass.findMethodInHierarchy("describe"))
        assertNull(instance.javaClass.findMethodInHierarchy("missing"))
    }
}
