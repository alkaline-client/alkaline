package alkaline.renderer.vulkan.world;

import alkaline.renderer.vulkan.resource.VulkanRenderer;
import alkaline.renderer.vulkan.resource.VulkanStaticBuffer;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Device-local storage in fixed-size pages, sub-allocated in whole units (a terrain quad's vertices, or a
 * translucent quad's six indices) with first-fit and coalescing frees. Freed ranges are reused only after the GPU
 * has finished every frame submission that might still read them (the renderer's fences, not a frame count:
 * frames that are prepared but never submitted do not count), so replacing a section never stalls the GPU. Pages
 * are added on demand (outside frames) and never moved.
 */
final class GeometryPool implements AutoCloseable {
    record Allocation(int page, int firstQuad, int quads) {
    }

    /** The range is reusable once frame submission {@code submission} (the last that may read it) has finished. */
    private record PendingFree(long submission, Allocation allocation) {
    }

    private final VulkanRenderer renderer;
    private final int unitBytes;
    private final int pageUnits;
    private final List<VulkanStaticBuffer> pages = new ArrayList<>();
    private final List<TreeMap<Integer, Integer>> free = new ArrayList<>();
    /** Exact largest contiguous free block per page, for O(1) page skipping during allocation and fits checks. */
    private final IntArrayList maxFree = new IntArrayList();
    private final ArrayDeque<PendingFree> pending = new ArrayDeque<>();
    private long usedQuads;

    GeometryPool(VulkanRenderer renderer, int unitBytes, long pageBytes) {
        this.renderer = renderer;
        this.unitBytes = unitBytes;
        pageUnits = (int) (pageBytes / unitBytes);
    }

    int unitBytes() {
        return unitBytes;
    }

    VulkanStaticBuffer page(int index) {
        return pages.get(index);
    }

    int pageCount() {
        return pages.size();
    }

    long usedBytes() {
        return usedQuads * unitBytes;
    }

    long capacityBytes() {
        return (long) pages.size() * pageUnits * unitBytes;
    }

    /** Recycles ranges no submitted frame can still read and drops trailing empty pages; call outside frames. */
    void beginFrame() {
        long completed = renderer.completedFrames();
        while (!pending.isEmpty() && pending.peek().submission() <= completed) {
            release(pending.poll().allocation());
        }
        while (!pages.isEmpty()) {
            int last = pages.size() - 1;
            if (maxFree.getInt(last) != pageUnits || hasPendingOnPage(last)) {
                break;
            }
            pages.remove(last).close();
            free.remove(last);
            maxFree.removeInt(last);
        }
    }

    private boolean hasPendingOnPage(int page) {
        if (pending.isEmpty()) {
            return false;
        }
        for (PendingFree entry : pending) {
            if (entry.allocation().page() == page) {
                return true;
            }
        }
        return false;
    }

    /** Reserves quads; may create a page, so call outside a frame. Returns null for oversized requests. */
    Allocation allocate(int quads) {
        if (quads <= 0 || quads > pageUnits) {
            return null;
        }
        for (int page = 0; page < pages.size(); page++) {
            Allocation allocation = takeFrom(page, quads);
            if (allocation != null) {
                return allocation;
            }
        }
        grow();
        return takeFrom(pages.size() - 1, quads);
    }

    /** Reserves units from existing pages only; safe inside a frame. Returns null when nothing fits. */
    Allocation allocateWithoutGrowth(int quads) {
        if (quads <= 0 || quads > pageUnits) {
            return null;
        }
        for (int page = 0; page < pages.size(); page++) {
            Allocation allocation = takeFrom(page, quads);
            if (allocation != null) {
                return allocation;
            }
        }
        return null;
    }

    /** Adds a page; call outside a frame. */
    void grow() {
        pages.add(renderer.createDeviceBuffer((long) pageUnits * unitBytes));
        TreeMap<Integer, Integer> ranges = new TreeMap<>();
        ranges.put(0, pageUnits);
        free.add(ranges);
        maxFree.add(pageUnits);
    }

    /** Whether a request this size fits without creating a page. */
    boolean fitsWithoutGrowth(int quads) {
        for (int i = 0; i < maxFree.size(); i++) {
            if (maxFree.getInt(i) >= quads) {
                return true;
            }
        }
        return false;
    }

    /** Frees a range once every frame up to the next submission (which may still use it) has finished. */
    void free(Allocation allocation) {
        pending.add(new PendingFree(renderer.nextFrameSubmission(), allocation));
    }

    private Allocation takeFrom(int page, int quads) {
        int currentMax = maxFree.getInt(page);
        if (currentMax < quads) {
            return null;
        }
        TreeMap<Integer, Integer> ranges = free.get(page);
        for (Map.Entry<Integer, Integer> range : ranges.entrySet()) {
            int length = range.getValue();
            if (length >= quads) {
                int start = range.getKey();
                int remaining = length - quads;
                ranges.remove(start);
                if (remaining > 0) {
                    ranges.put(start + quads, remaining);
                }
                if (length == currentMax) {
                    int recomputed = 0;
                    for (int len : ranges.values()) {
                        if (len > recomputed) {
                            recomputed = len;
                        }
                    }
                    maxFree.set(page, recomputed);
                }
                usedQuads += quads;
                return new Allocation(page, start, quads);
            }
        }
        return null;
    }

    private void release(Allocation allocation) {
        int page = allocation.page();
        TreeMap<Integer, Integer> ranges = free.get(page);
        int start = allocation.firstQuad();
        int length = allocation.quads();
        Map.Entry<Integer, Integer> before = ranges.floorEntry(start);
        if (before != null && before.getKey() + before.getValue() == start) {
            start = before.getKey();
            length += before.getValue();
            ranges.remove(before.getKey());
        }
        Integer after = ranges.get(allocation.firstQuad() + allocation.quads());
        if (after != null) {
            ranges.remove(allocation.firstQuad() + allocation.quads());
            length += after;
        }
        ranges.put(start, length);
        if (length > maxFree.getInt(page)) {
            maxFree.set(page, length);
        }
        usedQuads -= allocation.quads();
    }

    @Override
    public void close() {
        pages.forEach(VulkanStaticBuffer::close);
        pages.clear();
        free.clear();
        maxFree.clear();
        pending.clear();
    }
}
