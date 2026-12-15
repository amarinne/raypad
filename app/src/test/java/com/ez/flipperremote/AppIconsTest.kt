package com.ez.flipperremote

import com.ez.flipperremote.ui.AppIcons
import org.junit.Assert.assertTrue
import org.junit.Test

class AppIconsTest {
    @Test
    fun allAppIconsLoadValidNonEmptyVectors() {
        val getters = AppIcons::class.java.declaredMethods
            .filter { it.name.startsWith("get") && it.parameterCount == 0 && it.returnType.name.endsWith("ImageVector") }
        assertTrue("Expected >= 80 icon getters, found ${getters.size}", getters.size >= 80)
        for (m in getters) {
            val vec = m.invoke(AppIcons) as androidx.compose.ui.graphics.vector.ImageVector
            assertTrue("Icon ${m.name} should have non-empty root paths", vec.root.size > 0)
        }
    }
}
