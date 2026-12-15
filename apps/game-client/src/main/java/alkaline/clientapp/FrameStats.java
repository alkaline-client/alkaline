package alkaline.clientapp;

import alkaline.renderer.vulkan.resource.VulkanRenderer;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Records presented-frame intervals, per-frame CPU recording time, the pre-input GPU wait, GPU frame time and
 * render-thread heap allocation, without allocating itself. Sample arrays are only allocated when enabled ({@code --stats}).
 */
final class FrameStats {
    private static final int CAPACITY = 1 << 16;
    /** Two seconds, or {@code -Dalkaline.stats.warmupMs} to measure a scripted scene without loading and joining. */
    private static final long WARMUP_NANOS = Long.getLong("alkaline.stats.warmupMs", 2000L) * 1_000_000L;

    private final boolean enabled;
    private final long[] intervals;
    private final long[] cpu;
    private final long[] gpu;
    private final long[] waits;
    private final long[] latencies;
    private int latencyCount;
    private final com.sun.management.ThreadMXBean threads =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private final com.sun.management.OperatingSystemMXBean os =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private final long startNanos = System.nanoTime();
    private final long startProcessCpuNanos = os.getProcessCpuTime();
    private long previousFrame;
    private int count;
    private int cpuCount;
    private int gpuCount;
    private int waitCount;
    private long firstMeasuredAllocation = -1;
    private int allocationFrames;

    FrameStats(boolean enabled) {
        this.enabled = enabled;
        if (enabled) {
            intervals = new long[CAPACITY];
            cpu = new long[CAPACITY];
            gpu = new long[CAPACITY];
            waits = new long[CAPACITY];
            latencies = new long[CAPACITY];
        } else {
            intervals = null;
            cpu = null;
            gpu = null;
            waits = null;
            latencies = null;
        }
    }

    private boolean warm() {
        return enabled && System.nanoTime() - startNanos >= WARMUP_NANOS;
    }

    /** Time spent waiting for a frame slot before input was sampled. */
    void waited(long nanos) {
        if (warm() && waitCount < CAPACITY) {
            waits[waitCount++] = nanos;
        }
    }

    /** CPU time from input to submission, and the latest completed GPU frame time (-1 when unavailable). */
    void recorded(long cpuNanos, long gpuNanos) {
        if (!warm()) {
            return;
        }
        if (cpuCount < CAPACITY) {
            cpu[cpuCount++] = cpuNanos;
        }
        if (gpuNanos >= 0 && gpuCount < CAPACITY) {
            gpu[gpuCount++] = gpuNanos;
        }
    }

    /** Time from sampling a frame's input to that frame reaching the screen (present wait only). */
    void shown(long nanos) {
        if (warm() && latencyCount < CAPACITY && nanos > 0) {
            latencies[latencyCount++] = nanos;
        }
    }

    /** Diagnostics: {@code -Dalkaline.stats.hitchMillis=20} logs every frame interval longer than that, with its time. */
    private static final long HITCH_NANOS = Long.getLong("alkaline.stats.hitchMillis", 0L) * 1_000_000L;

    void framePresented() {
        if (!enabled) {
            return;
        }
        long now = System.nanoTime();
        if (HITCH_NANOS > 0 && previousFrame != 0 && now - previousFrame > HITCH_NANOS) {
            System.out.printf("Hitch: %.1f ms frame at %d ms%n", (now - previousFrame) / 1e6, (now - startNanos) / 1_000_000L);
        }
        if (now - startNanos < WARMUP_NANOS) {
            previousFrame = now;
            return;
        }
        if (firstMeasuredAllocation < 0) {
            firstMeasuredAllocation = threads.getCurrentThreadAllocatedBytes();
        } else {
            allocationFrames++;
        }
        if (previousFrame != 0 && count < CAPACITY) {
            intervals[count++] = now - previousFrame;
        }
        previousFrame = now;
    }

    String report() {
        if (!enabled || count == 0) {
            return "Frame stats: no frames after warm-up.\n" + resourceReport();
        }
        long allocated = threads.getCurrentThreadAllocatedBytes() - firstMeasuredAllocation;
        long[] sorted = Arrays.copyOf(intervals, count);
        Arrays.sort(sorted);
        double sum = 0;
        for (long interval : sorted) {
            sum += interval;
        }
        return String.format(
                "Frame stats (%d frames after %.1f s warm-up): mean %.3f ms (%.0f fps), p50 %.3f ms, p95 %.3f ms, "
                        + "p99 %.3f ms, max %.3f ms; render thread allocated %.1f bytes/frame%n"
                        + "  %s%n  %s%n  %s%s%n%s",
                count, WARMUP_NANOS / 1e9, sum / count / 1e6, 1e9 / (sum / count), percentile(sorted, 0.50), percentile(sorted, 0.95),
                percentile(sorted, 0.99), sorted[count - 1] / 1e6,
                allocationFrames == 0 ? 0.0 : allocated / (double) allocationFrames,
                line("CPU record", cpu, cpuCount), line("GPU frame ", gpu, gpuCount),
                line("slot wait ", waits, waitCount),
                latencyCount == 0 ? "" : "\n  " + line("input->screen", latencies, latencyCount),
                resourceReport());
    }

    String resourceReport() {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long directBytes = 0;
        long directCount = 0;
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if ("direct".equals(pool.getName())) {
                directBytes = pool.getMemoryUsed();
                directCount = pool.getCount();
            }
        }
        double elapsedNanos = Math.max(1.0, System.nanoTime() - startNanos);
        double cpuCores = (os.getProcessCpuTime() - startProcessCpuNanos) / elapsedNanos;
        String rss = linuxProcStatus();
        return String.format(
                "Resources: Heap %.1f / %.1f MiB, Direct %.1f MiB (%d bufs), Vulkan allocs %d (%.1f MiB), "
                        + "Threads %d, Process CPU %.2f cores%s",
                heap.getUsed() / (1024.0 * 1024.0), heap.getCommitted() / (1024.0 * 1024.0),
                directBytes / (1024.0 * 1024.0), directCount,
                VulkanRenderer.vkMemoryAllocationCount(), VulkanRenderer.vkMemoryAllocatedBytes() / (1024.0 * 1024.0),
                threads.getThreadCount(), cpuCores,
                rss.isEmpty() ? "" : ", " + rss);
    }

    private static String linuxProcStatus() {
        Path status = Path.of("/proc/self/status");
        if (!Files.isReadable(status)) {
            return "";
        }
        try {
            String vmRss = null;
            String vmHwm = null;
            for (String line : Files.readAllLines(status)) {
                if (line.startsWith("VmRSS:")) {
                    vmRss = formatKb(line.substring(6).trim());
                } else if (line.startsWith("VmHWM:")) {
                    vmHwm = formatKb(line.substring(6).trim());
                }
            }
            if (vmRss != null) {
                return vmHwm != null ? "RSS " + vmRss + " (peak " + vmHwm + ")" : "RSS " + vmRss;
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static String formatKb(String value) {
        String digits = value.endsWith("kB") ? value.substring(0, value.length() - 2).trim() : value;
        try {
            return String.format("%.1f MiB", Long.parseLong(digits) / 1024.0);
        } catch (NumberFormatException ignored) {
            return value;
        }
    }

    private static String line(String label, long[] values, int size) {
        if (size == 0) {
            return label + ": n/a";
        }
        long[] sorted = Arrays.copyOf(values, size);
        Arrays.sort(sorted);
        double sum = 0;
        for (long value : sorted) {
            sum += value;
        }
        return String.format("%s: mean %.3f ms, p50 %.3f, p95 %.3f, p99 %.3f, max %.3f", label, sum / size / 1e6,
                percentile(sorted, 0.50), percentile(sorted, 0.95), percentile(sorted, 0.99), sorted[size - 1] / 1e6);
    }

    private static double percentile(long[] sorted, double fraction) {
        int index = (int) Math.min(sorted.length - 1, Math.round(fraction * (sorted.length - 1)));
        return sorted[index] / 1e6;
    }
}
