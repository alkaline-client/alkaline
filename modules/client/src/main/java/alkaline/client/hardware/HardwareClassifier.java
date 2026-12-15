package alkaline.client.hardware;

import java.util.Objects;

/**
 * Classifies host hardware into a baseline {@link HardwareProfile} and computes non-destructive {@link HardwareTuning}.
 */
public final class HardwareClassifier {
    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * MIB;

    private HardwareClassifier() {
    }

    /** Picks the initial concrete profile for the given hardware spec (never returns {@link HardwareProfile#AUTO}). */
    public static HardwareProfile classify(HardwareSpec spec) {
        Objects.requireNonNull(spec, "spec");
        HardwareSpec.GpuClass gpu = spec.gpuClass();
        if (gpu == HardwareSpec.GpuClass.SOFTWARE || gpu == HardwareSpec.GpuClass.VIRTUAL) {
            return HardwareProfile.LOW_END;
        }
        if (spec.logicalCores() <= 4
                && (gpu == HardwareSpec.GpuClass.INTEGRATED || spec.vramBytes() < 2 * GIB || spec.maxHeapBytes() < 2 * GIB)) {
            return HardwareProfile.LOW_END;
        }
        if (gpu == HardwareSpec.GpuClass.INTEGRATED) {
            if (spec.logicalCores() <= 6 && spec.vramBytes() < 2 * GIB) {
                return HardwareProfile.LOW_END;
            }
            return HardwareProfile.STRONG_CPU;
        }
        if (gpu == HardwareSpec.GpuClass.DISCRETE && spec.vramBytes() >= 4 * GIB && spec.logicalCores() <= 6) {
            return HardwareProfile.STRONG_GPU;
        }
        return HardwareProfile.BALANCED;
    }

    /** Computes tuning values for {@code profile}, resolving {@link HardwareProfile#AUTO} via {@link #classify}. */
    public static HardwareTuning tuningFor(HardwareProfile profile, HardwareSpec spec) {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(spec, "spec");
        HardwareProfile resolved = profile == HardwareProfile.AUTO ? classify(spec) : profile;
        int cores = Math.max(1, spec.logicalCores());
        return switch (resolved) {
            case BALANCED -> new HardwareTuning(
                    clamp(cores - 2, 2, 6), 3 * MIB, 48_000, spec.occlusionSupported(), 4000, 10, 8, 60, 18, 384);
            case STRONG_CPU -> new HardwareTuning(
                    clamp(cores - 2, 2, 8), 2 * MIB, 32_000, spec.occlusionSupported(), 4000, 10, 6, 60, 18, 384);
            case STRONG_GPU -> new HardwareTuning(
                    clamp(cores / 2, 1, 3), 6 * MIB, 24_000, false, 4000, 10, 4, 60, 18, 384);
            case LOW_END -> new HardwareTuning(
                    clamp(cores / 2, 1, 2), 1 * MIB, 12_000, false, 2000, 7, 3, 30, 12, 256);
            case AUTO -> throw new AssertionError("unreachable");
        };
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
