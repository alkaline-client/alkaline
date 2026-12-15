package alkaline.client.hardware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HardwareProfileTest {
    private static final long GIB = 1024L * 1024L * 1024L;
    private static final long SEC = 1_000_000_000L;

    private static HardwareSpec strongCpuIgpu() {
        return new HardwareSpec(16, 4 * GIB, "Intel Iris Xe Graphics",
                HardwareSpec.GpuClass.INTEGRATED, 4 * GIB, true, true, true, false);
    }

    private static HardwareSpec strongGpuLowCpu() {
        return new HardwareSpec(4, 4 * GIB, "NVIDIA GeForce RTX 4070",
                HardwareSpec.GpuClass.DISCRETE, 12 * GIB, false, true, true, true);
    }

    private static HardwareSpec balancedDesktop() {
        return new HardwareSpec(12, 8 * GIB, "AMD Radeon RX 7700 XT",
                HardwareSpec.GpuClass.DISCRETE, 12 * GIB, false, true, true, true);
    }

    private static HardwareSpec weakLaptop() {
        return new HardwareSpec(4, 1536L * 1024L * 1024L, "Intel UHD Graphics",
                HardwareSpec.GpuClass.INTEGRATED, 1 * GIB, true, false, false, false);
    }

    private static HardwareSpec virtualGpu() {
        return new HardwareSpec(8, 4 * GIB, "llvmpipe (LLVM 19.1, 256 bits)",
                HardwareSpec.GpuClass.SOFTWARE, 2 * GIB, true, false, false, false);
    }

    @Test
    void classifiesAllHardwarePairings() {
        assertEquals(HardwareProfile.STRONG_CPU, HardwareClassifier.classify(strongCpuIgpu()));
        assertEquals(HardwareProfile.STRONG_GPU, HardwareClassifier.classify(strongGpuLowCpu()));
        assertEquals(HardwareProfile.BALANCED, HardwareClassifier.classify(balancedDesktop()));
        assertEquals(HardwareProfile.LOW_END, HardwareClassifier.classify(weakLaptop()));
        assertEquals(HardwareProfile.LOW_END, HardwareClassifier.classify(virtualGpu()));
    }

    @Test
    void tuningScalesCleanlyAcrossProfilesAndRespectsCapabilities() {
        HardwareSpec balancedSpec = balancedDesktop();
        HardwareTuning balanced = HardwareClassifier.tuningFor(HardwareProfile.BALANCED, balancedSpec);
        HardwareTuning gpuLimited = HardwareClassifier.tuningFor(HardwareProfile.STRONG_CPU, balancedSpec);
        HardwareTuning cpuLimited = HardwareClassifier.tuningFor(HardwareProfile.STRONG_GPU, balancedSpec);
        HardwareTuning lowEnd = HardwareClassifier.tuningFor(HardwareProfile.LOW_END, balancedSpec);

        assertTrue(lowEnd.uploadBudgetBytes() < balanced.uploadBudgetBytes());
        assertEquals(4000, balanced.particleLimit());
        assertEquals(4000, gpuLimited.particleLimit());
        assertEquals(4000, cpuLimited.particleLimit());
        assertEquals(60, balanced.blurCadenceCapHz());
        assertEquals(60, gpuLimited.blurCadenceCapHz());
        assertEquals(60, cpuLimited.blurCadenceCapHz());
        assertTrue(lowEnd.particleLimit() < balanced.particleLimit());
        assertTrue(lowEnd.blurCadenceCapHz() < balanced.blurCadenceCapHz());
        assertTrue(cpuLimited.meshWorkers() <= balanced.meshWorkers());
        assertTrue(cpuLimited.uploadBudgetBytes() >= balanced.uploadBudgetBytes());
        assertTrue(balanced.occlusionCulling());
        assertFalse(cpuLimited.occlusionCulling());
        assertFalse(lowEnd.occlusionCulling());

        HardwareSpec noOcclusion = new HardwareSpec(12, 8 * GIB, "Test GPU",
                HardwareSpec.GpuClass.DISCRETE, 8 * GIB, false, true, false, false);
        assertFalse(HardwareClassifier.tuningFor(HardwareProfile.BALANCED, noOcclusion).occlusionCulling());
        assertEquals(balanced, HardwareClassifier.tuningFor(HardwareProfile.AUTO, balancedSpec));
    }

    @Test
    void adaptiveTunerRespectsWarmupHysteresisAndManualLock() {
        HardwareSpec spec = balancedDesktop();
        long target = 16_666_667L; // 60 Hz
        AdaptiveTuner tuner = new AdaptiveTuner(spec, HardwareProfile.AUTO, 0L);
        assertEquals(HardwareProfile.BALANCED, tuner.activeProfile());
        assertTrue(tuner.statusLabel().startsWith("Auto · Balanced"));

        // Heavy GPU bottleneck during the first 60 warmup frames must not switch yet.
        long now = 0L;
        for (int i = 0; i < 60; i++) {
            now += target;
            assertFalse(tuner.recordFrame(now, 4_000_000L, 18_000_000L, 0L, target, 0, 0));
        }

        // Sustained GPU pressure for < 4 s holds; >= 8 s total cooldown + >= 4 s persistence switches to STRONG_CPU.
        boolean switched = false;
        for (int i = 0; i < 600; i++) {
            now += target;
            if (tuner.recordFrame(now, 4_000_000L, 18_000_000L, 0L, target, 0, 0)) {
                switched = true;
                break;
            }
        }
        assertTrue(switched);
        assertEquals(HardwareProfile.STRONG_CPU, tuner.activeProfile());
        assertTrue(now >= 8 * SEC);

        // Cooldown prevents immediate re-switching even when CPU pressure takes over right away.
        long switchAt = now;
        for (int i = 0; i < 200; i++) {
            now += target;
            boolean changed = tuner.recordFrame(now, 18_000_000L, 4_000_000L, 0L, target, 0, 0);
            if (now - switchAt < 8 * SEC) {
                assertFalse(changed);
            }
        }

        // Eventually sustained CPU bottleneck moves to STRONG_GPU.
        boolean movedToCpuLimited = false;
        for (int i = 0; i < 600; i++) {
            now += target;
            if (tuner.recordFrame(now, 18_000_000L, 4_000_000L, 0L, target, 0, 0)) {
                movedToCpuLimited = true;
                break;
            }
        }
        assertTrue(movedToCpuLimited);
        assertEquals(HardwareProfile.STRONG_GPU, tuner.activeProfile());

        // Dual CPU+GPU overload converges to LOW_END.
        boolean movedToLowEnd = false;
        for (int i = 0; i < 900; i++) {
            now += target;
            if (tuner.recordFrame(now, 16_000_000L, 16_000_000L, 0L, target, 0, 0)) {
                movedToLowEnd = true;
                break;
            }
        }
        assertTrue(movedToLowEnd);
        assertEquals(HardwareProfile.LOW_END, tuner.activeProfile());

        // Manual profile locks immediately and stops live switching.
        assertTrue(tuner.setSelectedProfile(HardwareProfile.BALANCED, now));
        assertEquals(HardwareProfile.BALANCED, tuner.activeProfile());
        assertTrue(tuner.statusLabel().startsWith("Balanced ("));
        for (int i = 0; i < 700; i++) {
            now += target;
            assertFalse(tuner.recordFrame(now, 25_000_000L, 25_000_000L, 0L, target, 0, 0));
        }
        assertEquals(HardwareProfile.BALANCED, tuner.activeProfile());
    }
}
