package alkaline.client.hardware;

/**
 * Hardware performance profile selecting thread budgets, upload limits, and non-destructive effect quality.
 */
public enum HardwareProfile {
    AUTO,
    BALANCED,
    STRONG_CPU,
    STRONG_GPU,
    LOW_END
}
