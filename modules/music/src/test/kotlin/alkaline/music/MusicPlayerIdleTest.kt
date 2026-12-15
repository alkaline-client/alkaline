package alkaline.music

import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class MusicPlayerIdleTest {
    private lateinit var folder: Path
    private val output = FakeOutput()
    private lateinit var player: MusicPlayer

    @BeforeEach
    fun setUp() {
        folder = Files.createTempDirectory("alkaline-player-idle")
        player = MusicPlayer(output, Sources(YtDlp(folder.resolve("tools"))), Library(folder.resolve("music")))
    }

    @AfterEach
    fun tearDown() {
        player.close()
        folder.toFile().deleteRecursively()
    }

    @Test
    fun stoppedMusicThreadParksWithoutBusySpinning() {
        val thread = Thread.getAllStackTraces().keys.firstOrNull { it.name == "alkaline-music" }
        requireNotNull(thread) { "alkaline-music thread did not start." }
        Thread.sleep(50)
        assertTrue(
            thread.state == Thread.State.WAITING || thread.state == Thread.State.TIMED_WAITING,
            "Expected parked idle thread state, got ${thread.state}",
        )
        val threads = ManagementFactory.getThreadMXBean()
        if (threads.isThreadCpuTimeSupported) {
            val startCpuNanos = threads.getThreadCpuTime(thread.threadId())
            Thread.sleep(250)
            val cpuMillis = (threads.getThreadCpuTime(thread.threadId()) - startCpuNanos) / 1_000_000.0
            assertTrue(cpuMillis < 15.0, "Idle thread burned ${cpuMillis}ms CPU over 250ms")
        }
    }
}
