package com.ez.flipperremote.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class AppIconOptionTest {
    @Test
    fun catalogHasUniqueAliasesAndSingleDefault() {
        val options = AppIconOption.entries
        assertEquals(11, options.size)
        assertEquals(options.size, options.map { it.aliasClassName }.distinct().size)
        assertEquals(listOf(AppIconOption.REMOTE), options.filter { it.isDefault })
        assertTrue(options.all { it.aliasClassName.startsWith(".Launcher") && it.label.isNotBlank() })
    }

    @Test
    fun concurrentApplyActiveIconNeverDisablesAllAliases() {
        val enabledMap = ConcurrentHashMap<AppIconOption, Boolean>().apply {
            AppIconOption.entries.forEach { put(it, it == AppIconOption.REMOTE) }
        }
        val zeroAliasesSeen = AtomicBoolean(false)
        val threads = 8
        val iterations = 40
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threads)
        val options = AppIconOption.entries

        repeat(threads) { t ->
            Thread {
                startLatch.await()
                try {
                    repeat(iterations) { i ->
                        val target = options[(t + i) % options.size]
                        val res = AppIconManager.applyActiveIcon(target) { opt, enabled ->
                            enabledMap[opt] = enabled
                            if (enabledMap.values.none { it }) {
                                zeroAliasesSeen.set(true)
                            }
                        }
                        assertTrue(res.isSuccess)
                    }
                } finally {
                    doneLatch.countDown()
                }
            }.start()
        }

        startLatch.countDown()
        doneLatch.await()

        assertTrue("Concurrent icon switches must never leave zero enabled aliases", !zeroAliasesSeen.get())
        assertEquals(1, enabledMap.values.count { it })
    }
}
