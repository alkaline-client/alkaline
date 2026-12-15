package alkaline.client.hardware;

import java.util.Objects;

/**
 * Monitors CPU, GPU, and frame-slot wait timings to adapt the active {@link HardwareProfile} live when in
 * {@link HardwareProfile#AUTO} mode, with warmup and hysteresis so profiles never flap or touch persisted config.
 */
public final class AdaptiveTuner {
    private static final int WARMUP_FRAMES = 60;
    private static final double EMA_ALPHA = 0.08;
    private static final long CANDIDATE_PERSIST_NANOS = 4_000_000_000L;
    private static final long SWITCH_COOLDOWN_NANOS = 8_000_000_000L;
    private static final int GPU_NAME_MAX = 28;

    private final HardwareSpec spec;
    private HardwareProfile selected;
    private HardwareProfile active;
    private HardwareTuning tuning;

    private int warmupSamples;
    private double emaCpuNanos;
    private double emaGpuNanos;
    private double emaSlotWaitNanos;
    private HardwareProfile pendingCandidate;
    private long candidateSinceNanos;
    private long lastSwitchNanos;

    public AdaptiveTuner(HardwareSpec spec, HardwareProfile initialSelection, long nowNanos) {
        this.spec = Objects.requireNonNull(spec, "spec");
        this.selected = Objects.requireNonNull(initialSelection, "initialSelection");
        this.active = initialSelection == HardwareProfile.AUTO
                ? HardwareClassifier.classify(spec)
                : initialSelection;
        this.tuning = HardwareClassifier.tuningFor(this.active, spec);
        this.lastSwitchNanos = nowNanos;
    }

    public HardwareSpec spec() {
        return spec;
    }

    public HardwareProfile selectedProfile() {
        return selected;
    }

    public HardwareProfile activeProfile() {
        return active;
    }

    public HardwareTuning tuning() {
        return tuning;
    }

    /** Updates the user-selected profile; manual profiles lock immediately while AUTO restarts adaptation. */
    public boolean setSelectedProfile(HardwareProfile profile, long nowNanos) {
        Objects.requireNonNull(profile, "profile");
        if (profile == selected) {
            return false;
        }
        HardwareProfile previousActive = active;
        HardwareTuning previousTuning = tuning;
        selected = profile;
        pendingCandidate = null;
        candidateSinceNanos = 0L;
        if (profile == HardwareProfile.AUTO) {
            active = HardwareClassifier.classify(spec);
            warmupSamples = 0;
            emaCpuNanos = 0.0;
            emaGpuNanos = 0.0;
            emaSlotWaitNanos = 0.0;
            lastSwitchNanos = nowNanos;
        } else {
            active = profile;
        }
        tuning = HardwareClassifier.tuningFor(active, spec);
        return active != previousActive || !tuning.equals(previousTuning);
    }

    /**
     * Records one rendered frame's timings. Returns {@code true} only if {@link #activeProfile()} changed and
     * callers should re-apply {@link #tuning()}.
     */
    public boolean recordFrame(long nowNanos, long cpuNanos, long gpuNanos, long slotWaitNanos,
                               long targetFrameNanos, int meshPending, int pendingUploads) {
        if (selected != HardwareProfile.AUTO || cpuNanos <= 0L || targetFrameNanos <= 0L) {
            return false;
        }
        long clampedWait = Math.max(0L, slotWaitNanos);
        if (warmupSamples == 0) {
            emaCpuNanos = cpuNanos;
            emaSlotWaitNanos = clampedWait;
        } else {
            emaCpuNanos += EMA_ALPHA * (cpuNanos - emaCpuNanos);
            emaSlotWaitNanos += EMA_ALPHA * (clampedWait - emaSlotWaitNanos);
        }
        if (gpuNanos > 0L) {
            emaGpuNanos = emaGpuNanos <= 0.0 ? gpuNanos : emaGpuNanos + EMA_ALPHA * (gpuNanos - emaGpuNanos);
        }
        warmupSamples++;
        if (warmupSamples <= WARMUP_FRAMES) {
            return false;
        }

        double target = targetFrameNanos;
        double effectiveCpu = meshPending > 24 ? Math.max(emaCpuNanos, emaCpuNanos * 1.05) : emaCpuNanos;
        double effectiveGpu = pendingUploads > 16 && emaGpuNanos > 0.0
                ? Math.max(emaGpuNanos, emaGpuNanos * 1.05) : emaGpuNanos;

        HardwareProfile candidate;
        if (effectiveCpu > target * 0.85 && effectiveGpu > target * 0.85) {
            candidate = HardwareProfile.LOW_END;
        } else if ((effectiveGpu > 0.0 && effectiveGpu > effectiveCpu * 1.45 && effectiveGpu > target * 0.70)
                || (emaSlotWaitNanos > target * 0.35 && effectiveCpu < target * 0.50)) {
            candidate = HardwareProfile.STRONG_CPU;
        } else if (effectiveCpu > target * 0.70 && (effectiveGpu <= 0.0 || effectiveCpu > effectiveGpu * 1.45)) {
            candidate = HardwareProfile.STRONG_GPU;
        } else if (effectiveCpu < target * 0.60 && (effectiveGpu <= 0.0 || effectiveGpu < target * 0.60)) {
            candidate = HardwareClassifier.classify(spec);
        } else {
            candidate = active;
        }

        if (candidate == active) {
            pendingCandidate = null;
            candidateSinceNanos = 0L;
            return false;
        }
        if (candidate != pendingCandidate) {
            pendingCandidate = candidate;
            candidateSinceNanos = nowNanos;
            return false;
        }
        if (nowNanos - candidateSinceNanos >= CANDIDATE_PERSIST_NANOS
                && nowNanos - lastSwitchNanos >= SWITCH_COOLDOWN_NANOS) {
            active = candidate;
            tuning = HardwareClassifier.tuningFor(active, spec);
            pendingCandidate = null;
            candidateSinceNanos = 0L;
            lastSwitchNanos = nowNanos;
            return true;
        }
        return false;
    }

    /** Short status label shown inline under the Hardware Profile setting row. */
    public String statusLabel() {
        String activeName = switch (active) {
            case AUTO -> "Auto";
            case BALANCED -> "Balanced";
            case STRONG_CPU -> "GPU-limited";
            case STRONG_GPU -> "CPU-limited";
            case LOW_END -> "Low-end";
        };
        String prefix = selected == HardwareProfile.AUTO ? "Auto · " + activeName : activeName;
        String gpu = spec.gpuName() == null ? "" : spec.gpuName().trim();
        if (gpu.isEmpty()) {
            return prefix;
        }
        String shortGpu = gpu.length() <= GPU_NAME_MAX ? gpu : gpu.substring(0, GPU_NAME_MAX - 3) + "...";
        return prefix + " (" + shortGpu + ")";
    }
}
