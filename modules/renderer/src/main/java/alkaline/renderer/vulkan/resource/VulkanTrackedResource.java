package alkaline.renderer.vulkan.resource;

/** Defers native destruction until the last submission that referenced this resource has completed on the GPU. */
abstract class VulkanTrackedResource {
    private long lastSubmission;
    private boolean releaseRequested;
    private boolean released;

    final void markFrameSubmission(long submission) {
        if (released || releaseRequested) {
            throw new IllegalStateException("Vulkan resource is being released.");
        }
        if (submission > lastSubmission) {
            lastSubmission = submission;
        }
    }

    final void frameCompleted(long completedSubmission) {
        releaseIfReady(completedSubmission);
    }

    final void requestRelease(long completedSubmission) {
        releaseRequested = true;
        releaseIfReady(completedSubmission);
    }

    final void releaseAfterDeviceIdle() {
        lastSubmission = 0L;
        releaseRequested = true;
        releaseIfReady(Long.MAX_VALUE);
    }

    final void ensureResourceOpen() {
        if (releaseRequested || released) {
            throw new IllegalStateException("Vulkan resource is closed.");
        }
    }

    final boolean isResourceReleased() {
        return released;
    }

    private void releaseIfReady(long completedSubmission) {
        if (releaseRequested && !released && lastSubmission <= completedSubmission) {
            released = true;
            releaseNative();
        }
    }

    abstract void releaseNative();
}
