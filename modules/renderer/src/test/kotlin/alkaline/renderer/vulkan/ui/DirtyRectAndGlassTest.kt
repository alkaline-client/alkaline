package alkaline.renderer.vulkan.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.lwjgl.system.MemoryUtil
import java.util.concurrent.TimeUnit

class DirtyRectAndGlassTest {
    @Test
    fun glassRegistryBumpsVersionOnlyOnMeaningfulChanges() {
        val registry = GlassRegistry()
        assertEquals(0L, registry.regionVersion)
        assertEquals(0L, registry.anchorVersion)

        val region = GlassRegion(10f, 20f, 110f, 60f, 8f, tint = 0x11223344)
        registry.update("card", region)
        assertEquals(1L, registry.regionVersion)

        registry.update("card", region.copy())
        assertEquals(1L, registry.regionVersion)

        registry.update("card", region.copy(tint = 0x55667788))
        assertEquals(2L, registry.regionVersion)
        assertEquals(1, registry.snapshot().size)

        registry.update("card", null)
        assertEquals(3L, registry.regionVersion)
        assertEquals(0, registry.snapshot().size)

        val anchor = SceneAnchor(0f, 0f, 32f, 32f)
        registry.anchor("slot0", anchor)
        assertEquals(1L, registry.anchorVersion)
        registry.anchor("slot0", anchor.copy())
        assertEquals(1L, registry.anchorVersion)
        registry.anchor("slot0", null)
        assertEquals(2L, registry.anchorVersion)
    }

    @Test
    fun frameOverlayFromCopiesOnlyDirtyRectangles() {
        val w = 8
        val h = 6
        val dstBuf = MemoryUtil.memCalloc(w * h * 4)
        val srcBuf = MemoryUtil.memCalloc(w * h * 4)
        try {
            val base = ComposeLayerHost.Frame(w, h, dstBuf, 0)
            val newer = ComposeLayerHost.Frame(w, h, srcBuf, 0)
            for (i in 0 until w * h) {
                dstBuf.putInt(i * 4, 0x11111111)
                srcBuf.putInt(i * 4, 0x22222222)
            }
            base.overlayFrom(newer, intArrayOf(1, 3), intArrayOf(2, 1, 5, 3))
            // Inside (2..4, 1..2) updated, outside stays untouched.
            assertEquals(0x22222222, dstBuf.getInt((1 * w + 2) * 4))
            assertEquals(0x22222222, dstBuf.getInt((2 * w + 4) * 4))
            assertEquals(0x11111111, dstBuf.getInt((0 * w + 2) * 4))
            assertEquals(0x11111111, dstBuf.getInt((1 * w + 1) * 4))
            assertEquals(0x11111111, dstBuf.getInt((1 * w + 5) * 4))
            assertEquals(0x11111111, dstBuf.getInt((3 * w + 3) * 4))
        } finally {
            MemoryUtil.memFree(dstBuf)
            MemoryUtil.memFree(srcBuf)
        }
    }

    @Test
    fun composeLayerEmitsBoundedDirtyRectsOnPartialTextUpdate() {
        var label by mutableStateOf("Frame 0")
        ComposeLayerHost(320, 180, 1f, maxFramesPerSecond = 120) {
            Box(Modifier.fillMaxSize().padding(8.dp), contentAlignment = Alignment.TopStart) {
                Text(label)
            }
        }.use { host ->
            var initial: ComposeLayerHost.Frame? = null
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (initial == null && System.nanoTime() < deadline) {
                initial = host.poll()
                if (initial == null) Thread.sleep(5)
            }
            requireNotNull(initial) { "Initial Compose frame did not arrive." }
            host.release(initial)

            label = "Frame 1"
            var update: ComposeLayerHost.Frame? = null
            val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (update == null && System.nanoTime() < deadline2) {
                update = host.poll()
                if (update == null) Thread.sleep(5)
            }
            assertNotNull(update)
            val rects = update!!.dirtyRects
            if (rects != null && rects.isNotEmpty()) {
                var dirtyArea = 0L
                var i = 0
                while (i + 3 < rects.size) {
                    dirtyArea += (rects[i + 2] - rects[i]).toLong() * (rects[i + 3] - rects[i + 1]).toLong()
                    i += 4
                }
                assertTrue(dirtyArea < 320L * 180L, "Expected bounded dirty rects, got area $dirtyArea")
            }
            host.release(update)
        }
    }

    @Test
    fun mergedDirtyRectsCopyGapRowsAndHorizontalMarginsCleanly() {
        val w = 64
        val h = 48
        ComposeLayerHost(w, h, 1f, maxFramesPerSecond = 120) {
            Box(Modifier.fillMaxSize())
        }.use { host ->
            var initial: ComposeLayerHost.Frame? = null
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (initial == null && System.nanoTime() < deadline) {
                initial = host.poll()
                if (initial == null) Thread.sleep(5)
            }
            requireNotNull(initial)
            host.release(initial)

            val bytes = w * h * 4
            val src = MemoryUtil.memCalloc(bytes)
            val target = MemoryUtil.memCalloc(bytes)
            try {
                // Prime baseline (initial diff allocates/fills lastPixels cleanly).
                val srcAddr = MemoryUtil.memAddress(src)
                val targetAddr = MemoryUtil.memAddress(target)
                for (i in 0 until w * h) {
                    src.putInt(i * 4, 0x10203040)
                }
                host.diffForTest(srcAddr, w * 4, targetAddr)

                // Poison target with a stale frame value outside what changed; simulate a pooled target frame.
                for (i in 0 until w * h) {
                    target.putInt(i * 4, 0x7EADBEEF)
                }
                // Mutate two disjoint X spans separated by 2 unchanged rows (merged via DIRTY_BAND_GAP).
                for (x in 2 until 6) src.putInt((10 * w + x) * 4, 0x11111111)
                for (x in 20 until 24) src.putInt((13 * w + x) * 4, 0x22222222)

                val (_, rects) = host.diffForTest(srcAddr, w * 4, targetAddr)
                assertNotNull(rects)
                assertEquals(listOf(2, 10, 24, 14), rects!!.toList())
                for (y in 10 until 14) {
                    for (x in 2 until 24) {
                        val expected = when {
                            y == 10 && x in 2 until 6 -> 0x11111111
                            y == 13 && x in 20 until 24 -> 0x22222222
                            else -> 0x10203040
                        }
                        assertEquals(expected, target.getInt((y * w + x) * 4), "Stale pixel at ($x, $y)")
                    }
                }
            } finally {
                MemoryUtil.memFree(src)
                MemoryUtil.memFree(target)
            }
        }
    }
}
