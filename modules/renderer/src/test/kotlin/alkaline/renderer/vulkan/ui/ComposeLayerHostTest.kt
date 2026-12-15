package alkaline.renderer.vulkan.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ComposeLayerHostTest {
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun pointerMovesAreCoalescedAndDeliveredWithoutHundredMsStall() {
        val moves = AtomicInteger(0)
        var lastX by mutableStateOf(-1f)
        val settled = CountDownLatch(1)
        ComposeLayerHost(320, 180, 1f, maxFramesPerSecond = 60) {
            Box(
                Modifier.fillMaxSize().onPointerEvent(PointerEventType.Move) { event ->
                    val x = event.changes.first().position.x
                    moves.incrementAndGet()
                    lastX = x
                    if (x >= 299f) settled.countDown()
                },
            ) {
                Text("x=${lastX.toInt()}")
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

            val startNanos = System.nanoTime()
            for (i in 0..299) {
                host.pointerMoved(i.toFloat(), 50f)
            }
            assertTrue(settled.await(80, TimeUnit.MILLISECONDS), "Coalesced move was delayed > 80ms.")
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue(elapsedMs < 80, "Expected fast coalesced delivery, took ${elapsedMs}ms")
            assertEquals(300f - 1f, lastX, 0.5f)
            assertTrue(moves.get() < 50, "Expected rapid moves to coalesce (saw ${moves.get()}).")
        }
    }

    @OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
    @Test
    fun scrollDeltasAccumulateWhenQueuedTogether() {
        var totalY = 0f
        val scrollEvents = AtomicInteger(0)
        val received = CountDownLatch(1)
        ComposeLayerHost(320, 180, 1f, maxFramesPerSecond = 60) {
            Box(
                Modifier.fillMaxSize().onPointerEvent(PointerEventType.Scroll) { event ->
                    totalY += event.changes.first().scrollDelta.y
                    scrollEvents.incrementAndGet()
                    if (totalY >= 5.5f) received.countDown()
                },
            )
        }.use { host ->
            var initial: ComposeLayerHost.Frame? = null
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (initial == null && System.nanoTime() < deadline) {
                initial = host.poll()
                if (initial == null) Thread.sleep(5)
            }
            requireNotNull(initial)
            host.release(initial)

            for (i in 0 until 6) {
                host.scroll(100f, 80f, 0f, 1f)
            }
            assertTrue(received.await(500, TimeUnit.MILLISECONDS), "Accumulated scroll never reached totalY=6.")
            assertEquals(6f, totalY, 0.01f)
            assertTrue(scrollEvents.get() <= 6)
        }
    }
}
