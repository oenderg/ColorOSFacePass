package io.github.yukino1111.colorosfacepass.hook

import java.lang.reflect.Field
import java.lang.reflect.Method

internal fun Class<*>.findFieldInHierarchy(name: String): Field? {
    var current: Class<*>? = this
    while (current != null) {
        current.declaredFields
            .firstOrNull { it.name == name }
            ?.let { return it.apply { isAccessible = true } }
        current = current.superclass
    }
    return null
}

internal fun Class<*>.findMethodInHierarchy(
    name: String,
    vararg parameterTypes: Class<*>,
): Method? {
    var current: Class<*>? = this
    while (current != null) {
        runCatching { current.getDeclaredMethod(name, *parameterTypes) }
            .getOrNull()
            ?.let { return it.apply { isAccessible = true } }
        current = current.superclass
    }
    return null
}

internal fun Class<*>.fieldByBaseName(base: String): Field? {
    val field =
        declaredFields.firstOrNull { it.name == base }
            ?: declaredFields.firstOrNull { it.name.startsWith("$base\$") }
    return field?.apply { isAccessible = true }
}

internal fun Class<*>.zeroArgMethodByBaseName(base: String): Method? {
    val zeroArg = declaredMethods.filter { it.parameterCount == 0 }
    return zeroArg.firstOrNull { it.name == base }
        ?: zeroArg.firstOrNull { it.name.startsWith("$base\$") }
}
