package alkaline.client.hardware;

/**
 * Runtime tuning parameters applied for an active {@link HardwareProfile}. All fields adjust dynamically
 * without mutating user settings or forcing destructive world remeshes.
 */
public record HardwareTuning(
        int meshWorkers,
        long uploadBudgetBytes,
        int sortBudgetQuads,
        boolean occlusionCulling,
        int particleLimit,
        int weatherRange,
        int entityUploadCap,
        int blurCadenceCapHz,
        int fluidPressureIterations,
        int fluidMaxRows) {
}
