@file:OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)

package alkaline.renderer.vulkan.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.scene.hasInvalidations
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.toSize
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Surface
import org.lwjgl.system.MemoryUtil
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * Runs a Compose UI in-game. A dedicated thread owns an offscreen [ImageComposeScene] (Skia CPU raster),
 * renders only when the composition is invalidated or input arrives, and publishes premultiplied BGRA
 * frames that the render thread uploads with [alkaline.renderer.vulkan.resource.VulkanFrame.upload].
 *
 * Nothing here touches Vulkan, and the render thread never waits on Compose: it takes the newest finished
 * frame if there is one and keeps showing the previous texture otherwise.
 */
class ComposeLayerHost(
    width: Int,
    height: Int,
    density: Float,
    maxFramesPerSecond: Int = 144,
    private val content: @Composable () -> Unit,
) : AutoCloseable {
    /** A finished UI frame. Return it with [release] after uploading. */
    class Frame internal constructor(
        val width: Int,
        val height: Int,
        val pixels: ByteBuffer,
        internal val generation: Int,
    ) {
        /** Glass regions laid out in this frame, in pixels. */
        var glass: List<GlassRegion> = emptyList()
            internal set

        /** Named anchors laid out in this frame, in pixels. */
        var anchors: Map<String, SceneAnchor> = emptyMap()
            internal set

        /**
         * Rows that differ from the last frame the render thread took, as {@code start, end} pairs (end
         * exclusive), or null when the whole frame must be uploaded.
         */
        var rowBands: IntArray? = null
            internal set

        /**
         * Bounding dirty rectangles ({@code x0, y0, x1, y1} 4-tuples, end exclusive) for clipped upload, or null
         * when the whole frame must be uploaded.
         */
        var dirtyRects: IntArray? = null
            internal set

        /**
         * Rows holding any non-transparent pixel, as {@code start, end} pairs (end exclusive), small gaps merged;
         * the rest of the frame is clear, so the compositor need not blend it. Null when unknown.
         */
        var contentBands: IntArray? = null
            internal set

        internal var sequence = 0L

        /**
         * Overlays {@code newer}'s changed pixels and metadata onto this frame in place, so the compositor can
         * coalesce two frames without requiring partial frames to duplicate untouched pixels.
         */
        fun overlayFrom(newer: Frame, bands: IntArray, rects: IntArray? = null) {
            val rowBytes = width * 4L
            val src = MemoryUtil.memAddress(newer.pixels)
            val dst = MemoryUtil.memAddress(pixels)
            if (rects != null) {
                var i = 0
                while (i + 3 < rects.size) {
                    val x0 = rects[i].coerceIn(0, width)
                    val y0 = rects[i + 1].coerceIn(0, height)
                    val x1 = rects[i + 2].coerceIn(0, width)
                    val y1 = rects[i + 3].coerceIn(0, height)
                    val spanBytes = (x1 - x0) * 4L
                    if (spanBytes > 0L) {
                        val xBytes = x0 * 4L
                        for (row in y0 until y1) {
                            val offset = row * rowBytes + xBytes
                            MemoryUtil.memCopy(src + offset, dst + offset, spanBytes)
                        }
                    }
                    i += 4
                }
            } else {
                var i = 0
                while (i + 1 < bands.size) {
                    val start = bands[i]
                    val end = bands[i + 1]
                    if (end > start) {
                        val offset = start * rowBytes
                        MemoryUtil.memCopy(src + offset, dst + offset, (end - start) * rowBytes)
                    }
                    i += 2
                }
            }
            glass = newer.glass
            anchors = newer.anchors
            contentBands = newer.contentBands
            sequence = newer.sequence
        }
    }

    private companion object {
        /** Clear gaps shorter than this many rows stay inside one content band. */
        const val CONTENT_GAP = 32
        const val DIRTY_BAND_GAP = 8
        const val MIN_RATE = 10
        const val MAX_RATE = 1000
        const val MAX_RECOVERIES = 5
        const val RECOVERY_WINDOW = 60_000_000_000L
    }

    private sealed interface Command {
        data class Resize(val width: Int, val height: Int, val density: Float) : Command
        data class Pointer(
            val type: PointerEventType,
            val x: Float,
            val y: Float,
            val primary: Boolean,
            val secondary: Boolean,
            val button: PointerButton?,
            val scrollX: Float,
            val scrollY: Float,
            val timeMillis: Long = System.currentTimeMillis(),
        ) : Command
        data object Leave : Command
        data class Run(val action: () -> Unit) : Command
        /** An AWT key event id (pressed, released or typed), key code, character and modifier mask. */
        data class Key(val id: Int, val code: Int, val character: Char, val modifiers: Int) : Command
        /** Wakes the loop to run [composeTasks]. */
        data object Wake : Command
    }

    private val commands = ArrayBlockingQueue<Command>(1024)
    private val latestMove = AtomicReference<Command.Pointer?>(null)
    private val latest = AtomicReference<Frame?>(null)
    private val free = ConcurrentLinkedQueue<Frame>()
    private val glassRegistry = GlassRegistry()

    /**
     * The scene's coroutine work (effects, and the snapshot notifications that recompute semantics) runs only on
     * the UI thread. The default, Unconfined, ran it on whichever thread committed a state change, racing this
     * thread's layout and draw ("multithreaded access to SnapshotStateObserver").
     */
    private val composeTasks = ConcurrentLinkedQueue<Runnable>()
    private val uiDispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            composeTasks.add(block)
            commands.offer(Command.Wake)
        }
    }
    private val wakePending = AtomicBoolean(false)
    private val thread = Thread(::runLoop, "alkaline-ui").apply { isDaemon = true }

    /**
     * The most frames per second the UI renders, however often it is invalidated: the HUD cache rate. The render
     * thread keeps compositing the last frame in between, so a HUD that changes every frame still costs one Skia
     * raster and one upload per period, not per game frame.
     */
    @Volatile var maxFramesPerSecond: Int = maxFramesPerSecond.coerceIn(MIN_RATE, MAX_RATE)
        set(value) {
            val clamped = value.coerceIn(MIN_RATE, MAX_RATE)
            if (clamped != field) {
                field = clamped
                // Wake the loop so a raised rate applies to the frame it is waiting on.
                commands.offer(Command.Run {})
            }
        }

    /** Frame rate used while Compose animations are actively invalidating (defaults to display refresh rate). */
    @Volatile var animationFramesPerSecond: Int = maxFramesPerSecond.coerceIn(MIN_RATE, MAX_RATE)
        set(value) {
            field = value.coerceIn(MIN_RATE, MAX_RATE)
        }

    @Volatile private var running = true
    @Volatile private var failure: Throwable? = null

    /**
     * Called on the UI thread with an exception from composition, layout, drawing, input or an effect. True means
     * the cause was dealt with (a plugin stopped) and the scene is rebuilt from the content; false fails the UI as
     * before. State kept outside the composition survives a rebuild; `remember`ed state does not.
     */
    @Volatile var recover: (Throwable) -> Boolean = { false }

    /** An effect's exception, caught by the scene's coroutine context; handled by the loop like a thrown one. */
    private var effectFailure: Throwable? = null
    private val recoveries = ArrayDeque<Long>()

    /** Called on the UI thread when a primary press lands on an enabled control (vanilla's button click sound). */
    @Volatile var onControlPressed: () -> Unit = {}

    private class HostWindowInfo(initialSize: IntSize, initialDpSize: DpSize) : WindowInfo {
        override val isWindowFocused: Boolean = true
        var mutableSize by mutableStateOf(initialSize)
        var mutableDpSize by mutableStateOf(initialDpSize)
        override val containerSize: IntSize get() = mutableSize
        override val containerDpSize: DpSize get() = mutableDpSize
    }

    // UI-thread state.
    private var scene: ComposeScene? = null
    private var recomposer: FrameRecomposer? = null
    private var surface: Surface? = null
    private var windowInfo: HostWindowInfo? = null
    private val semanticsOwners = mutableStateSetOf<SemanticsOwner>()
    private var runtimeInitialized = false
    private var sceneWidth = width
    private var sceneHeight = height
    private var sceneDensity = density
    private var generation = 0
    private var primaryDown = false
    private var secondaryDown = false
    private var dirty = true

    init {
        require(width > 0 && height > 0) { "UI size must be positive." }
        thread.start()
    }

    /** Throws the UI thread's failure, if any, on the caller (render) thread. */
    fun checkHealthy() {
        failure?.let { throw IllegalStateException("Compose UI thread failed.", it) }
    }

    fun resize(width: Int, height: Int, density: Float) {
        if (width > 0 && height > 0) commands.offer(Command.Resize(width, height, density))
    }

    fun pointerMoved(x: Float, y: Float) {
        // Coalesce high-rate mouse motion into one latest-position slot until the UI thread is due for a frame.
        val move = Command.Pointer(PointerEventType.Move, x, y, primaryDownExternal, secondaryDownExternal, null, 0f, 0f)
        if (latestMove.getAndSet(move) == null) {
            commands.offer(Command.Wake)
        }
    }

    @Volatile private var primaryDownExternal = false
    @Volatile private var secondaryDownExternal = false

    /** [button] 0 = primary, 1 = secondary, 2 = tertiary. */
    fun pointerButton(x: Float, y: Float, button: Int, pressed: Boolean) {
        if (button == 0) primaryDownExternal = pressed
        if (button == 1) secondaryDownExternal = pressed
        val pointerButton = when (button) {
            0 -> PointerButton.Primary
            1 -> PointerButton.Secondary
            else -> PointerButton.Tertiary
        }
        val type = if (pressed) PointerEventType.Press else PointerEventType.Release
        latestMove.getAndSet(null)?.let { commands.offer(it) }
        commands.put(Command.Pointer(type, x, y, primaryDownExternal, secondaryDownExternal, pointerButton, 0f, 0f))
    }

    fun scroll(x: Float, y: Float, deltaX: Float, deltaY: Float) {
        latestMove.getAndSet(null)?.let { commands.offer(it) }
        commands.offer(Command.Pointer(PointerEventType.Scroll, x, y, primaryDownExternal, secondaryDownExternal, null, deltaX, deltaY))
    }

    fun pointerLeft() {
        latestMove.getAndSet(null)?.let { commands.offer(it) }
        commands.offer(Command.Leave)
    }

    /**
     * Text typed on the keyboard (from the window system's text input, so layouts and dead keys are resolved),
     * delivered to the focused text field.
     */
    fun typed(text: String) {
        text.forEach { commands.offer(Command.Key(java.awt.event.KeyEvent.KEY_TYPED, java.awt.event.KeyEvent.VK_UNDEFINED, it, 0)) }
    }

    /**
     * An editing key pressed or released, as an AWT key code (Backspace, Delete, Enter, the arrows, Home, End),
     * with AWT modifier masks; letters arrive through [typed].
     */
    fun key(awtKeyCode: Int, pressed: Boolean, modifiers: Int) {
        val id = if (pressed) java.awt.event.KeyEvent.KEY_PRESSED else java.awt.event.KeyEvent.KEY_RELEASED
        latestMove.getAndSet(null)?.let { commands.offer(it) }
        commands.offer(Command.Key(id, awtKeyCode, java.awt.event.KeyEvent.CHAR_UNDEFINED, modifiers))
    }

    /** The source AWT key events need; never shown (no peer is created). */
    private val keySource by lazy { java.awt.Canvas() }

    /** Runs [action] on the UI thread, for state changes that must happen there. */
    fun post(action: () -> Unit) {
        commands.put(Command.Run(action))
    }

    /** Newest unconsumed frame, or null. The caller must [release] it. */
    fun poll(): Frame? = latest.getAndSet(null)?.also { consumedSequence = it.sequence }

    /** The sequence of the last frame the render thread took; rows changed since then are re-sent. */
    @Volatile private var consumedSequence = 0L
    private var publishedSequence = 0L
    /** Rows changed since the last consumed frame (a superset is safe), and the previous frame's pixels. */
    private var pendingRows: BooleanArray? = null
    private var pendingRowMinX: IntArray? = null
    private var pendingRowMaxX: IntArray? = null
    private var lastDirtyRects: IntArray? = null
    private var lastPixels: ByteBuffer? = null
    /** Per row of [lastPixels]: whether it has any non-clear pixel (see [Frame.contentBands]). */
    private var filledRows: BooleanArray? = null
    private var lastGlass: List<GlassRegion>? = null
    private var lastAnchors: Map<String, SceneAnchor>? = null
    private var lastRegionVersion = -1L
    private var lastAnchorVersion = -1L

    fun release(frame: Frame) {
        if (frame.generation == generationSnapshot) free.offer(frame) else MemoryUtil.memFree(frame.pixels)
    }

    @Volatile private var generationSnapshot = 0

    override fun close() {
        running = false
        thread.interrupt()
        thread.join(2_000)
        latest.getAndSet(null)?.let { MemoryUtil.memFree(it.pixels) }
        lastPixels?.let(MemoryUtil::memFree)
        lastPixels = null
        while (true) {
            val frame = free.poll() ?: break
            MemoryUtil.memFree(frame.pixels)
        }
    }

    private fun runLoop() {
        val writeObserver = Snapshot.registerGlobalWriteObserver {
            if (Thread.currentThread() !== thread && wakePending.compareAndSet(false, true)) {
                commands.offer(Command.Wake)
            }
        }
        try {
            createScene()
            while (running) {
                try {
                    iterate()
                } catch (interrupted: InterruptedException) {
                    throw interrupted
                } catch (throwable: Throwable) {
                    if (!survive(throwable)) throw throwable
                }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (throwable: Throwable) {
            failure = throwable
        } finally {
            writeObserver.dispose()
            closeScene()
        }
    }

    private fun closeScene() {
        try {
            scene?.close()
        } catch (ignored: RuntimeException) {
            // A broken scene may fail to close; it is dropped either way.
        }
        try {
            recomposer?.close()
        } catch (ignored: RuntimeException) {
        }
        try {
            surface?.close()
        } catch (ignored: RuntimeException) {
        }
        scene = null
        recomposer = null
        surface = null
        windowInfo = null
        semanticsOwners.clear()
    }

    private var lastRender = 0L

    /** Rebuilds the scene after [throwable] when [recover] dealt with it, at most a few times a minute. */
    private fun survive(throwable: Throwable): Boolean {
        if (throwable is VirtualMachineError && throwable !is StackOverflowError) return false
        val now = System.nanoTime()
        while (recoveries.isNotEmpty() && now - recoveries.first() > RECOVERY_WINDOW) recoveries.removeFirst()
        if (recoveries.size >= MAX_RECOVERIES) return false
        val dealt = try {
            recover(throwable)
        } catch (failure: Throwable) {
            throwable.addSuppressed(failure)
            false
        }
        if (!dealt) return false
        System.err.println("Rebuilding the interface after: $throwable")
        recoveries.addLast(now)
        effectFailure = null
        createScene()
        return true
    }

    /** One pass of the loop: input and tasks, then a frame when one is due. */
    @OptIn(InternalComposeUiApi::class)
    private fun iterate() {
        wakePending.set(false)
        val activeAnimations = hasSceneInvalidations()
        val effectiveFps = if (activeAnimations) maxOf(maxFramesPerSecond, animationFramesPerSecond) else maxFramesPerSecond
        val minFrameNanos = 1_000_000_000L / effectiveFps
        val hasPendingMove = latestMove.get() != null
        val idle = !activeAnimations && !dirty && !hasPendingMove && composeTasks.isEmpty()
        var command = when {
            !idle -> {
                val waitNanos = (lastRender + minFrameNanos - System.nanoTime()).coerceAtLeast(0L)
                if (waitNanos > 0L) commands.poll(waitNanos, TimeUnit.NANOSECONDS) else commands.poll()
            }
            wakePending.get() -> commands.poll()
            else -> commands.take()
        }
        var pendingScroll: Command.Pointer? = null
        while (command != null) {
            if (command is Command.Wake) {
                command = commands.poll()
                continue
            }
            if (command is Command.Pointer && command.type == PointerEventType.Scroll) {
                pendingScroll = if (pendingScroll == null) {
                    command
                } else {
                    command.copy(
                        scrollX = pendingScroll.scrollX + command.scrollX,
                        scrollY = pendingScroll.scrollY + command.scrollY,
                    )
                }
                command = commands.poll()
                continue
            }
            pendingScroll?.let { scroll ->
                apply(scroll)
                pendingScroll = null
            }
            apply(command)
            command = commands.poll()
        }
        pendingScroll?.let { scroll ->
            apply(scroll)
        }
        while (true) {
            val task = composeTasks.poll() ?: break
            task.run()
        }
        var now = System.nanoTime()
        if (now - lastRender >= minFrameNanos) {
            latestMove.getAndSet(null)?.let {
                apply(it)
                while (true) {
                    val task = composeTasks.poll() ?: break
                    task.run()
                }
            }
        }
        Snapshot.sendApplyNotifications()
        while (true) {
            val task = composeTasks.poll() ?: break
            task.run()
        }
        now = System.nanoTime()
        if ((dirty || hasSceneInvalidations()) && now - lastRender >= minFrameNanos) {
            render(now)
            lastRender = if (lastRender == 0L) now else maxOf(lastRender + minFrameNanos, now - minFrameNanos)
        }
        effectFailure?.let { throw it }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun hasSceneInvalidations(): Boolean {
        val rec = recomposer ?: return false
        val current = scene ?: return false
        return rec.hasPendingWork() || current.hasInvalidations()
    }

    private var lastRenderChanged = false

    /** Test hook exposing [diffPixmap] and the resulting [lastDirtyRects] without altering behavior. */
    internal fun diffForTest(srcAddr: Long, srcRowBytes: Int, targetAddr: Long): Pair<IntArray?, IntArray?> =
        diffPixmap(srcAddr, srcRowBytes, targetAddr) to lastDirtyRects

    /**
     * Compares Skia's CPU pixmap directly against [lastPixels], updates [lastPixels] and [filledRows] only for
     * rows that changed, copies pending rows directly into [targetAddr] in one pass when caught up, and returns
     * those rows as bands; null (upload everything) after a resize or when nearly all rows changed. Sets
     * [lastRenderChanged] to whether any row is pending delivery.
     */
    private fun diffPixmap(srcAddr: Long, srcRowBytes: Int, targetAddr: Long): IntArray? {
        val dstRowBytes = sceneWidth * 4
        val bytes = dstRowBytes * sceneHeight
        val previous = lastPixels
        if (previous == null || previous.capacity() != bytes) {
            lastPixels?.let(MemoryUtil::memFree)
            val allocated = MemoryUtil.memAlloc(bytes)
            val copy = MemoryUtil.memAddress(allocated)
            if (srcRowBytes == dstRowBytes) {
                MemoryUtil.memCopy(srcAddr, copy, bytes.toLong())
                MemoryUtil.memCopy(srcAddr, targetAddr, bytes.toLong())
            } else {
                for (row in 0 until sceneHeight) {
                    val srcBase = srcAddr + row.toLong() * srcRowBytes
                    val offset = row.toLong() * dstRowBytes
                    MemoryUtil.memCopy(srcBase, copy + offset, dstRowBytes.toLong())
                    MemoryUtil.memCopy(srcBase, targetAddr + offset, dstRowBytes.toLong())
                }
            }
            lastPixels = allocated
            pendingRows = BooleanArray(sceneHeight) { true }
            pendingRowMinX = IntArray(sceneHeight) { 0 }
            pendingRowMaxX = IntArray(sceneHeight) { sceneWidth }
            filledRows = BooleanArray(sceneHeight) { row -> filled(copy + row.toLong() * dstRowBytes, dstRowBytes) }
            lastDirtyRects = null
            lastRenderChanged = true
            return null
        }
        val filled = filledRows ?: BooleanArray(sceneHeight) { true }.also { filledRows = it }
        val pending = pendingRows ?: BooleanArray(sceneHeight).also { pendingRows = it }
        val minXs = pendingRowMinX?.takeIf { it.size == sceneHeight }
            ?: IntArray(sceneHeight) { sceneWidth }.also { pendingRowMinX = it }
        val maxXs = pendingRowMaxX?.takeIf { it.size == sceneHeight }
            ?: IntArray(sceneHeight) { 0 }.also { pendingRowMaxX = it }
        val hadCarry = consumedSequence != publishedSequence
        if (!hadCarry) {
            pending.fill(false)
            minXs.fill(sceneWidth)
            maxXs.fill(0)
        }
        val copy = MemoryUtil.memAddress(previous)
        if (srcRowBytes == dstRowBytes) {
            // Contiguous layout (the common case): use ByteBuffer.mismatch (JVM SIMD vectorized intrinsic)
            // to skip unchanged spans across the whole frame at once.
            val srcBuf = MemoryUtil.memByteBuffer(srcAddr, bytes)
            val dstBuf = previous.duplicate()
            var pos = 0
            while (pos < bytes) {
                srcBuf.limit(bytes).position(pos)
                dstBuf.limit(bytes).position(pos)
                val diff = srcBuf.mismatch(dstBuf)
                if (diff < 0) break
                val absDiff = pos + diff
                val row = absDiff / dstRowBytes
                val diffInRow = absDiff - row * dstRowBytes
                val base = row.toLong() * dstRowBytes
                val x0 = (diffInRow / 4).coerceIn(0, sceneWidth - 1)
                val x1 = rowDirtyEndX(srcAddr + base, copy + base, x0, sceneWidth)
                pending[row] = true
                if (x0 < minXs[row]) minXs[row] = x0
                if (x1 > maxXs[row]) maxXs[row] = x1
                val spanOffset = x0 * 4L
                val spanBytes = (x1 - x0) * 4L
                MemoryUtil.memCopy(srcAddr + base + spanOffset, copy + base + spanOffset, spanBytes)
                filled[row] = filled(copy + base, dstRowBytes)
                pos = (row + 1) * dstRowBytes
            }
        } else {
            val srcBuf = MemoryUtil.memByteBuffer(srcAddr, srcRowBytes * sceneHeight)
            val dstBuf = previous.duplicate()
            for (row in 0 until sceneHeight) {
                val srcPos = row * srcRowBytes
                val dstPos = row * dstRowBytes
                srcBuf.limit(srcPos + dstRowBytes).position(srcPos)
                dstBuf.limit(dstPos + dstRowBytes).position(dstPos)
                val diff = srcBuf.mismatch(dstBuf)
                if (diff >= 0) {
                    val srcBase = srcAddr + srcPos.toLong()
                    val dstOffset = dstPos.toLong()
                    val x0 = (diff / 4).coerceIn(0, sceneWidth - 1)
                    val x1 = rowDirtyEndX(srcBase, copy + dstOffset, x0, sceneWidth)
                    pending[row] = true
                    if (x0 < minXs[row]) minXs[row] = x0
                    if (x1 > maxXs[row]) maxXs[row] = x1
                    val spanOffset = x0 * 4L
                    val spanBytes = (x1 - x0) * 4L
                    MemoryUtil.memCopy(srcBase + spanOffset, copy + dstOffset + spanOffset, spanBytes)
                    filled[row] = filled(copy + dstOffset, dstRowBytes)
                }
            }
        }
        var bands = IntArray(8)
        var count = 0
        var changed = 0
        var row = 0
        while (row < sceneHeight) {
            if (!pending[row]) {
                row++
                continue
            }
            val start = row
            while (row < sceneHeight && pending[row]) row++
            changed += row - start
            if (count + 2 > bands.size) bands = bands.copyOf(bands.size * 2)
            bands[count++] = start
            bands[count++] = row
        }
        lastRenderChanged = changed > 0
        if (!lastRenderChanged) {
            lastDirtyRects = IntArray(0)
            return IntArray(0)
        }
        if (changed * 20 > sceneHeight * 19) {
            MemoryUtil.memCopy(copy, targetAddr, bytes.toLong())
            lastDirtyRects = null
            return null
        }
        val result = bands.copyOf(count)
        val rects = buildDirtyRects(result, minXs, maxXs)
        lastDirtyRects = rects
        var i = 0
        while (i + 3 < rects.size) {
            val x0 = rects[i]
            val y0 = rects[i + 1]
            val x1 = rects[i + 2]
            val y1 = rects[i + 3]
            val spanOffset = x0 * 4L
            val spanBytes = (x1 - x0) * 4L
            for (r in y0 until y1) {
                val offset = r.toLong() * dstRowBytes + spanOffset
                MemoryUtil.memCopy(copy + offset, targetAddr + offset, spanBytes)
            }
            i += 4
        }
        return result
    }

    private fun rowDirtyEndX(srcRow: Long, dstRow: Long, minX: Int, width: Int): Int {
        var x = width
        while (x - 2 >= minX) {
            val off = (x - 2) * 4L
            if (MemoryUtil.memGetLong(srcRow + off) != MemoryUtil.memGetLong(dstRow + off)) {
                return if (MemoryUtil.memGetInt(srcRow + (x - 1) * 4L) != MemoryUtil.memGetInt(dstRow + (x - 1) * 4L)) {
                    x
                } else {
                    x - 1
                }
            }
            x -= 2
        }
        if (x - 1 >= minX) {
            val off = (x - 1) * 4L
            if (MemoryUtil.memGetInt(srcRow + off) != MemoryUtil.memGetInt(dstRow + off)) {
                return x
            }
        }
        return (minX + 1).coerceAtMost(width)
    }

    private fun buildDirtyRects(bands: IntArray, minXs: IntArray, maxXs: IntArray): IntArray {
        var rects = IntArray(16)
        var out = 0
        var i = 0
        while (i + 1 < bands.size) {
            val y0 = bands[i]
            var y1 = bands[i + 1]
            var x0 = sceneWidth
            var x1 = 0
            for (r in y0 until y1) {
                if (minXs[r] < x0) x0 = minXs[r]
                if (maxXs[r] > x1) x1 = maxXs[r]
            }
            // Merge adjacent bands separated by short unchanged gaps to keep VkBufferImageCopy count bounded.
            while (i + 3 < bands.size && bands[i + 2] - y1 <= DIRTY_BAND_GAP) {
                val nextStart = bands[i + 2]
                val nextEnd = bands[i + 3]
                for (r in nextStart until nextEnd) {
                    if (minXs[r] < x0) x0 = minXs[r]
                    if (maxXs[r] > x1) x1 = maxXs[r]
                }
                y1 = nextEnd
                i += 2
            }
            if (x1 > x0 && y1 > y0) {
                if (out + 4 > rects.size) rects = rects.copyOf(rects.size * 2)
                rects[out++] = x0
                rects[out++] = y0
                rects[out++] = x1
                rects[out++] = y1
            }
            i += 2
        }
        return rects.copyOf(out)
    }

    /** Whether a row of {@code bytes} at {@code address} has any non-zero (not fully clear) pixel. */
    private fun filled(address: Long, bytes: Int): Boolean {
        var offset = 0
        while (offset + 32 <= bytes) {
            if ((MemoryUtil.memGetLong(address + offset)
                    or MemoryUtil.memGetLong(address + offset + 8)
                    or MemoryUtil.memGetLong(address + offset + 16)
                    or MemoryUtil.memGetLong(address + offset + 24)) != 0L
            ) {
                return true
            }
            offset += 32
        }
        while (offset + 8 <= bytes) {
            if (MemoryUtil.memGetLong(address + offset) != 0L) return true
            offset += 8
        }
        return offset < bytes && MemoryUtil.memGetInt(address + offset) != 0
    }

    /** {@link #filledRows} as bands, merging gaps shorter than [CONTENT_GAP] rows so the bands stay few. */
    private fun contentBands(): IntArray? {
        val filled = filledRows ?: return null
        var bands = IntArray(8)
        var count = 0
        var row = 0
        while (row < filled.size) {
            if (!filled[row]) {
                row++
                continue
            }
            val start = row
            var end = row + 1
            row++
            while (row < filled.size) {
                if (filled[row]) {
                    end = ++row
                } else if (row - end < CONTENT_GAP) {
                    row++
                } else {
                    break
                }
            }
            if (count + 2 > bands.size) bands = bands.copyOf(bands.size * 2)
            bands[count++] = start
            bands[count++] = end
        }
        return bands.copyOf(count)
    }

    @OptIn(InternalComposeUiApi::class)
    private fun createScene() {
        lastPixels?.let(MemoryUtil::memFree)
        lastPixels = null
        filledRows = null
        lastGlass = null
        lastAnchors = null
        closeScene()
        generation++
        generationSnapshot = generation
        while (true) {
            val stale = free.poll() ?: break
            MemoryUtil.memFree(stale.pixels)
        }
        val densityObj = Density(sceneDensity)
        if (!runtimeInitialized) {
            // Ensure Skiko Compose runtime hooks are registered once via public ImageComposeScene.
            ImageComposeScene(1, 1, densityObj, uiDispatcher).close()
            runtimeInitialized = true
        }
        val size = IntSize(sceneWidth, sceneHeight)
        val info = HostWindowInfo(size, with(densityObj) { size.toSize().toDpSize() })
        val effects = CoroutineExceptionHandler { _, thrown -> if (effectFailure == null) effectFailure = thrown }
        val rec = FrameRecomposer(uiDispatcher + effects)
        val delegate = PlatformContext.Empty()
        val hostViewConfig = object : ViewConfiguration by delegate.viewConfiguration {
            override val longPressTimeoutMillis: Long = 750L
        }
        val platformContext = object : PlatformContext by delegate, PlatformContext.SemanticsOwnerListener {
            override val windowInfo get() = info
            override val viewConfiguration get() = hostViewConfig
            override val semanticsOwnerListener get() = this
            override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) {
                semanticsOwners.add(semanticsOwner)
            }
            override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) {
                semanticsOwners.remove(semanticsOwner)
            }
            override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}
            override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
        }
        val created = CanvasLayersComposeScene(
            frameRecomposer = rec,
            density = densityObj,
            layoutDirection = LayoutDirection.Ltr,
            size = size,
            platformContext = platformContext,
        )
        created.setContent {
            CompositionLocalProvider(
                LocalGlassRegistry provides glassRegistry,
                LocalUiPost provides { action -> post(action) },
            ) {
                content()
            }
        }
        surface = Surface.makeRasterN32Premul(sceneWidth, sceneHeight)
        windowInfo = info
        recomposer = rec
        scene = created
        dirty = true
    }

    @OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
    private fun apply(command: Command) {
        when (command) {
            is Command.Resize -> {
                if (command.width != sceneWidth || command.height != sceneHeight || command.density != sceneDensity) {
                    val sizeChanged = command.width != sceneWidth || command.height != sceneHeight
                    sceneWidth = command.width
                    sceneHeight = command.height
                    sceneDensity = command.density
                    val densityObj = Density(sceneDensity)
                    val newSize = IntSize(sceneWidth, sceneHeight)
                    windowInfo?.let { info ->
                        info.mutableSize = newSize
                        with(densityObj) { info.mutableDpSize = newSize.toSize().toDpSize() }
                    }
                    scene?.let { current ->
                        current.density = densityObj
                        current.size = newSize
                    }
                    if (sizeChanged) {
                        surface?.close()
                        surface = Surface.makeRasterN32Premul(sceneWidth, sceneHeight)
                        lastPixels?.let(MemoryUtil::memFree)
                        lastPixels = null
                        filledRows = null
                        pendingRows = null
                        pendingRowMinX = null
                        pendingRowMaxX = null
                        lastDirtyRects = null
                        lastGlass = null
                        lastAnchors = null
                        lastRegionVersion = -1L
                        lastAnchorVersion = -1L
                    }
                    dirty = true
                }
            }
            is Command.Pointer -> {
                if (command.type == PointerEventType.Press && command.button == PointerButton.Primary
                    && ClickTargets.pressable(semanticsOwners, command.x, command.y)
                ) {
                    onControlPressed()
                }
                primaryDown = command.primary
                secondaryDown = command.secondary
                scene!!.sendPointerEvent(
                    eventType = command.type,
                    position = Offset(command.x, command.y),
                    scrollDelta = Offset(command.scrollX, command.scrollY),
                    timeMillis = command.timeMillis,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isPrimaryPressed = primaryDown, isSecondaryPressed = secondaryDown),
                    button = command.button,
                )
                if (command.type != PointerEventType.Move) {
                    dirty = true
                }
            }
            Command.Wake -> {}
            Command.Leave -> {
                scene!!.sendPointerEvent(eventType = PointerEventType.Exit, position = Offset(-1f, -1f))
                dirty = true
            }
            is Command.Run -> {
                command.action()
            }
            is Command.Key -> {
                val event = java.awt.event.KeyEvent(keySource, command.id, System.currentTimeMillis(), command.modifiers,
                    command.code, command.character)
                // Compose 1.12 reads its own key event fields (the AWT event rides along as the native one).
                scene!!.sendKeyEvent(androidx.compose.ui.input.key.KeyEvent(
                    key = androidx.compose.ui.input.key.Key(command.code),
                    type = when (command.id) {
                        java.awt.event.KeyEvent.KEY_PRESSED -> androidx.compose.ui.input.key.KeyEventType.KeyDown
                        java.awt.event.KeyEvent.KEY_TYPED -> androidx.compose.ui.input.key.KeyEventType.Unknown
                        else -> androidx.compose.ui.input.key.KeyEventType.KeyUp
                    },
                    codePoint = if (command.id == java.awt.event.KeyEvent.KEY_TYPED) command.character.code else 0,
                    isCtrlPressed = command.modifiers and java.awt.event.InputEvent.CTRL_DOWN_MASK != 0,
                    isMetaPressed = command.modifiers and java.awt.event.InputEvent.META_DOWN_MASK != 0,
                    isAltPressed = command.modifiers and java.awt.event.InputEvent.ALT_DOWN_MASK != 0,
                    isShiftPressed = command.modifiers and java.awt.event.InputEvent.SHIFT_DOWN_MASK != 0,
                    nativeEvent = event,
                ))
                dirty = true
            }
        }
    }

    @OptIn(InternalComposeUiApi::class)
    private fun render(nanoTime: Long) {
        val current = scene!!
        val rec = recomposer!!
        val surf = surface!!
        surf.canvas.clear(0)
        rec.performFrame(nanoTime)
        current.measureAndLayout()
        current.draw(surf.canvas.asComposeCanvas())
        val image = surf.makeImageSnapshot()
        dirty = false
        try {
            val pixmap = image.peekPixels() ?: error("Compose scene image is not CPU-backed.")
            check(pixmap.info.colorType == ColorType.BGRA_8888) {
                "Compose scene uses ${pixmap.info.colorType}; expected BGRA_8888."
            }
            val bytes = sceneWidth * sceneHeight * 4
            val frame = free.poll()?.takeIf { it.width == sceneWidth && it.height == sceneHeight }
                ?: Frame(sceneWidth, sceneHeight, MemoryUtil.memAlloc(bytes), generation)
            val rowBands = diffPixmap(pixmap.addr, pixmap.rowBytes, MemoryUtil.memAddress(frame.pixels))
            val dirtyRects = lastDirtyRects
            pixmap.close()
            val regionVer = glassRegistry.regionVersion
            val anchorVer = glassRegistry.anchorVersion
            val glass = if (regionVer != lastRegionVersion || lastGlass == null) glassRegistry.snapshot() else lastGlass!!
            val anchors = if (anchorVer != lastAnchorVersion || lastAnchors == null) glassRegistry.anchorSnapshot() else lastAnchors!!
            if (!lastRenderChanged && glass == lastGlass && anchors == lastAnchors) {
                release(frame)
                return
            }
            lastRegionVersion = regionVer
            lastAnchorVersion = anchorVer
            lastGlass = glass
            lastAnchors = anchors
            frame.rowBands = rowBands
            frame.dirtyRects = dirtyRects
            frame.contentBands = contentBands()
            frame.sequence = ++publishedSequence
            frame.glass = glass
            frame.anchors = anchors
            latest.getAndSet(frame)?.let { release(it) }
        } finally {
            image.close()
        }
    }
}
