package alkaline.renderer.vulkan.world;

import alkaline.renderer.world.BlockPalette;
import alkaline.renderer.world.BlockSource;
import alkaline.renderer.world.ChunkMesh;
import alkaline.renderer.world.ChunkMesher;
import alkaline.renderer.world.LeafCulling;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps the sections around a point loaded: worker threads fill block ids from a {@link BlockSource} and mesh
 * them, nearest first; the render thread hands finished meshes to the {@link WorldRenderer} and drops sections
 * that left the radius. Meshing never runs on the render thread, and a section is rebuilt only when it enters
 * the radius or a meshing option changes.
 */
public final class SectionStreamer implements AutoCloseable {
    /**
     * Per-worker section mesher callback, allowing the streamer to drive either the 1.8.9 {@link ChunkMesher}
     * or the 26.x {@link alkaline.renderer.world.ModernChunkMesher} through the same Vulkan {@link WorldRenderer}.
     */
    public interface Mesher {
        ChunkMesh mesh(int sectionX, int sectionY, int sectionZ, char[] ids, byte[] light, byte[] biomes,
                       boolean ambientOcclusion, LeafCulling leaves);
    }

    private record Result(long generation, long version, long key, ChunkMesh mesh) {
    }

    private final BlockSource source;
    private final boolean needsBiomes;
    private final WorldRenderer renderer;
    private final ThreadPoolExecutor workers;
    private final ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();
    private final ThreadLocal<Mesher> meshers;
    private final ThreadLocal<char[]> buffers = ThreadLocal.withInitial(() -> new char[BlockSource.VOLUME]);
    private final ThreadLocal<byte[]> lightBuffers = ThreadLocal.withInitial(() -> new byte[BlockSource.VOLUME]);
    private final ThreadLocal<byte[]> biomeBuffers = ThreadLocal.withInitial(() -> new byte[BlockSource.COLUMNS]);
    private final AtomicLong generation = new AtomicLong();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong meshNanos = new AtomicLong();
    private final AtomicLong meshed = new AtomicLong();
    private final LongOpenHashSet wanted = new LongOpenHashSet();
    private final LongOpenHashSet requested = new LongOpenHashSet();
    /** Latest re-mesh request per section; an older job finishing late must not replace a newer mesh. */
    private final java.util.concurrent.ConcurrentHashMap<Long, Long> versions = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicLong nextVersion = new AtomicLong();
    /**
     * Sections with a re-mesh queued and not yet started. A section changes many times while the server sends its
     * chunk and lighting; one queued job reads the latest blocks when it starts, so further changes before then
     * need no job of their own.
     */
    private final Set<Long> queuedRemesh = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Jobs per section of the current generation not yet drained (render thread), for {@link #settled}. */
    private final Long2IntOpenHashMap unfinished = new Long2IntOpenHashMap();
    /** Reusable scratch buffers for reschedule on the render thread (4 ints per added section: x, y, z, distance). */
    private final IntArrayList additionsScratch = new IntArrayList();
    private final LongArrayList staleScratch = new LongArrayList();
    /**
     * The current request ticket per requested section, read by workers: a job whose ticket is no longer current
     * belongs to a section that left (or left and came back) and returns before doing any work.
     */
    private final java.util.concurrent.ConcurrentHashMap<Long, Long> tickets = new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicLong nextTicket = new AtomicLong();
    private int[] cachedDisk;
    private int cachedDiskRadius = -1;
    private int[] lastDisk;
    private int lastCenterX;
    private int lastCenterZ;
    private int centerX = Integer.MIN_VALUE;
    private int centerZ = Integer.MIN_VALUE;
    private int radius = -1;
    private volatile boolean ambientOcclusion;
    private volatile LeafCulling leaves = LeafCulling.OFF;
    private volatile boolean closed;

    public SectionStreamer(BlockSource source, BlockPalette palette, WorldRenderer renderer) {
        this(source, Objects.requireNonNull(palette, "palette").needsBiomes(), () -> {
            ChunkMesher mesher = new ChunkMesher();
            return (x, y, z, ids, light, biomes, ao, leaf) ->
                    mesher.mesh(x, y, z, ids, light, biomes, palette, ao, leaf);
        }, renderer);
    }

    public SectionStreamer(BlockSource source, boolean needsBiomes, java.util.function.Supplier<Mesher> mesherFactory,
                           WorldRenderer renderer) {
        this.source = Objects.requireNonNull(source, "source");
        this.needsBiomes = needsBiomes;
        Objects.requireNonNull(mesherFactory, "mesherFactory");
        this.meshers = ThreadLocal.withInitial(mesherFactory);
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        int threads = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 2));
        AtomicInteger names = new AtomicInteger();
        workers = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new PriorityBlockingQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable, "alkaline-section-mesher-" + names.incrementAndGet());
                    thread.setDaemon(true);
                    thread.setPriority(Thread.NORM_PRIORITY - 1);
                    return thread;
                });
    }

    /** Dynamically resizes the section meshing worker pool outside or between frames. */
    public synchronized void setWorkerCount(int count) {
        int clamped = Math.max(1, count);
        int current = workers.getCorePoolSize();
        if (clamped == current) {
            return;
        }
        if (clamped > current) {
            workers.setMaximumPoolSize(clamped);
            workers.setCorePoolSize(clamped);
        } else {
            workers.setCorePoolSize(clamped);
            workers.setMaximumPoolSize(clamped);
        }
    }

    public int workerCount() {
        return workers.getCorePoolSize();
    }

    public int pendingCount() {
        return workers.getQueue().size() + inFlight.get();
    }

    /**
     * Re-centers the loaded area (section coordinates of the camera column) and applies options. Cheap when
     * nothing changed; call once per frame on the render thread.
     */
    public void update(int sectionX, int sectionZ, int radiusChunks, boolean ambientOcclusion) {
        update(sectionX, sectionZ, radiusChunks, ambientOcclusion, LeafCulling.OFF);
    }

    /** As {@link #update(int, int, int, boolean)}, with the faces between leaves to leave out. */
    public void update(int sectionX, int sectionZ, int radiusChunks, boolean ambientOcclusion, LeafCulling leaves) {
        boolean remesh = ambientOcclusion != this.ambientOcclusion || leaves != this.leaves;
        if (sectionX != centerX || sectionZ != centerZ || radiusChunks != radius || remesh) {
            renderer.configure(source.minSectionY(), source.maxSectionY(), radiusChunks + 1);
            centerX = sectionX;
            centerZ = sectionZ;
            radius = radiusChunks;
            this.ambientOcclusion = ambientOcclusion;
            this.leaves = leaves;
            reschedule(remesh);
        }
        drain();
    }

    private void reschedule(boolean remesh) {
        int[] disk = disk(radius);
        IntArrayList additions = additionsScratch;
        additions.clear();
        if (remesh || disk != lastDisk) {
            fullReschedule(remesh, disk, additions);
        } else {
            moveWindow(disk, additions);
        }
        lastDisk = disk;
        lastCenterX = centerX;
        lastCenterZ = centerZ;
        long current = generation.get();
        int count = additions.size();
        for (int i = 0; i < count; i += 4) {
            int sx = additions.getInt(i);
            int sy = additions.getInt(i + 1);
            int sz = additions.getInt(i + 2);
            int dist = additions.getInt(i + 3);
            long key = WorldRenderer.key(sx, sy, sz);
            requested.add(key);
            renderer.request(sx, sy, sz);
            unfinished.addTo(key, 1);
            inFlight.incrementAndGet();
            workers.execute(new Job(sx, sy, sz, dist, current, false, ticket(key)));
        }
    }

    /** Rebuilds the wanted set from scratch: radius or meshing options changed. */
    private void fullReschedule(boolean remesh, int[] disk, IntArrayList additions) {
        wanted.clear();
        for (int i = 0; i < disk.length; i += 2) {
            int dx = disk[i];
            int dz = disk[i + 1];
            int dist = dx * dx + dz * dz;
            for (int y = source.minSectionY(); y <= source.maxSectionY(); y++) {
                long key = WorldRenderer.key(centerX + dx, y, centerZ + dz);
                wanted.add(key);
                if (!requested.contains(key)) {
                    additions.add(centerX + dx);
                    additions.add(y);
                    additions.add(centerZ + dz);
                    additions.add(dist);
                }
            }
        }
        // Drop sections that left the radius.
        LongArrayList stale = staleScratch;
        stale.clear();
        for (LongIterator it = requested.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            if (!wanted.contains(key)) {
                stale.add(key);
            }
        }
        for (int i = 0; i < stale.size(); i++) {
            depart(stale.getLong(i));
        }
        if (remesh) {
            // Old meshes stay on screen until their replacements arrive; queued old-generation jobs are dropped.
            generation.incrementAndGet();
            workers.getQueue().clear();
            queuedRemesh.clear();
            unfinished.clear();
            inFlight.set(workers.getActiveCount());
            requested.clear();
            additions.clear();
            for (LongIterator it = wanted.iterator(); it.hasNext(); ) {
                long key = it.nextLong();
                int x = unpackX(key);
                int z = unpackZ(key);
                additions.add(x);
                additions.add(unpackY(key));
                additions.add(z);
                additions.add((x - centerX) * (x - centerX) + (z - centerZ) * (z - centerZ));
            }
        }
    }

    /**
     * Moves the window by its boundary difference (same radius and options): only columns of the new disk
     * outside the old one enter, only columns of the old disk outside the new one leave.
     */
    private void moveWindow(int[] disk, IntArrayList additions) {
        int minY = source.minSectionY();
        int maxY = source.maxSectionY();
        columnDiff(disk, radius, lastCenterX, lastCenterZ, centerX, centerZ, (x, z) -> {
            for (int y = minY; y <= maxY; y++) {
                long key = WorldRenderer.key(x, y, z);
                wanted.remove(key);
                if (requested.contains(key)) {
                    depart(key);
                }
            }
        }, (x, z) -> {
            int distance = (x - centerX) * (x - centerX) + (z - centerZ) * (z - centerZ);
            for (int y = minY; y <= maxY; y++) {
                long key = WorldRenderer.key(x, y, z);
                wanted.add(key);
                if (!requested.contains(key)) {
                    additions.add(x);
                    additions.add(y);
                    additions.add(z);
                    additions.add(distance);
                }
            }
        });
    }

    interface ColumnSink {
        void accept(int x, int z);
    }

    /**
     * The columns that leave and enter a disk of {@code radius} (offsets {@code disk}) when its center moves from
     * (oldX, oldZ) to (newX, newZ): leaving ones first, each column once.
     */
    static void columnDiff(int[] disk, int radius, int oldX, int oldZ, int newX, int newZ, ColumnSink leaving,
                           ColumnSink entering) {
        long limit = (long) radius * radius + radius;
        for (int i = 0; i < disk.length; i += 2) {
            int x = oldX + disk[i];
            int z = oldZ + disk[i + 1];
            long ox = (long) x - newX;
            long oz = (long) z - newZ;
            if (ox * ox + oz * oz > limit) {
                leaving.accept(x, z);
            }
        }
        for (int i = 0; i < disk.length; i += 2) {
            int x = newX + disk[i];
            int z = newZ + disk[i + 1];
            long ox = (long) x - oldX;
            long oz = (long) z - oldZ;
            if (ox * ox + oz * oz > limit) {
                entering.accept(x, z);
            }
        }
    }

    /** A section left the radius: forget it, and make its queued jobs return before filling or meshing. */
    private void depart(long key) {
        requested.remove(key);
        tickets.remove(key);
        versions.remove(key);
        renderer.remove(unpackX(key), unpackY(key), unpackZ(key));
    }

    /** A new ticket for a requested section; jobs holding an older one are obsolete. */
    private long ticket(long key) {
        long ticket = nextTicket.incrementAndGet();
        tickets.put(key, ticket);
        return ticket;
    }

    /** Column offsets inside the radius ({@code dx^2 + dz^2 <= r^2 + r}), as dx, dz pairs; cached per radius. */
    private int[] disk(int radius) {
        if (cachedDisk == null || cachedDiskRadius != radius) {
            cachedDisk = diskOffsets(radius);
            cachedDiskRadius = radius;
        }
        return cachedDisk;
    }

    static int[] diskOffsets(int radius) {
        int[] offsets = new int[(2 * radius + 1) * (2 * radius + 1) * 2];
        int count = 0;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if (dx * dx + dz * dz <= radius * radius + radius) {
                    offsets[count++] = dx;
                    offsets[count++] = dz;
                }
            }
        }
        return java.util.Arrays.copyOf(offsets, count);
    }

    private void drain() {
        long current = generation.get();
        Result result;
        while ((result = results.poll()) != null) {
            ChunkMesh mesh = result.mesh();
            long key = result.key();
            if (result.generation() == current) {
                int prev = unfinished.get(key);
                if (prev > 1) {
                    unfinished.put(key, prev - 1);
                } else if (prev == 1) {
                    unfinished.remove(key);
                }
            }
            if (mesh == null) {
                continue; // a job that had nothing to do
            }
            Long latest = versions.get(key);
            if (result.generation() == current && wanted.contains(key)
                    && (latest == null || result.version() >= latest)) {
                renderer.submit(mesh);
            }
        }
    }

    /**
     * Re-meshes a section whose blocks or light changed (a no-op outside the loaded area). The old mesh stays
     * on screen until the new one arrives. Call on the render thread.
     */
    public void invalidate(int x, int y, int z) {
        long key = WorldRenderer.key(x, y, z);
        if (closed || !requested.contains(key)) {
            return;
        }
        versions.put(key, nextVersion.incrementAndGet());
        if (!queuedRemesh.add(key)) {
            return; // the queued job will see this change too
        }
        unfinished.addTo(key, 1);
        inFlight.incrementAndGet();
        int distance = (x - centerX) * (x - centerX) + (z - centerZ) * (z - centerZ);
        workers.execute(new Job(x, y, z, distance, generation.get(), true, tickets.getOrDefault(key, 0L)));
    }

    /**
     * Whether the section's newest blocks are meshed and on the GPU: no job is queued or running for it and no
     * mesh is waiting to be uploaded. Render thread.
     */
    public boolean settled(int x, int y, int z) {
        return !unfinished.containsKey(WorldRenderer.key(x, y, z)) && renderer.settled(x, y, z);
    }

    /** Sections still being generated, meshed, or uploaded. */
    public int pending() {
        return Math.max(0, inFlight.get()) + results.size() + renderer.pendingUploads();
    }

    /** Average meshing time per section in microseconds, including block generation. */
    public double averageMeshMicros() {
        long count = meshed.get();
        return count == 0 ? 0 : meshNanos.get() / 1000.0 / count;
    }

    private final class Job implements Runnable, Comparable<Job> {
        private final int x;
        private final int y;
        private final int z;
        private final int distance;
        private final long jobGeneration;
        /** A re-mesh after a change, rather than the section's first mesh. */
        private final boolean remesh;

        /** The section's request ticket when queued; see {@link #tickets}. */
        private final long ticket;

        Job(int x, int y, int z, int distance, long jobGeneration, boolean remesh, long ticket) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.distance = distance;
            this.jobGeneration = jobGeneration;
            this.remesh = remesh;
            this.ticket = ticket;
        }

        private boolean obsolete(long key) {
            Long current = tickets.get(key);
            return current == null || current != ticket;
        }

        @Override
        public int compareTo(Job other) {
            int order = Integer.compare(distance, other.distance);
            return order != 0 ? order : Integer.compare(other.y, y);
        }

        @Override
        public void run() {
            long key = WorldRenderer.key(x, y, z);
            ChunkMesh mesh = null;
            long version = 0L;
            try {
                if (remesh) {
                    queuedRemesh.remove(key);
                }
                if (closed || jobGeneration != generation.get() || obsolete(key)) {
                    return;
                }
                // Read after leaving the queue: every change up to here is in the blocks this job meshes.
                version = remesh ? versions.getOrDefault(key, 0L) : 0L;
                long start = System.nanoTime();
                if (source.empty(x, y, z)) {
                    mesh = ChunkMesher.empty(x, y, z);
                    return;
                }
                char[] ids = buffers.get();
                byte[] light = lightBuffers.get();
                source.fill(x, y, z, ids, light);
                byte[] biomes = null;
                if (needsBiomes) {
                    biomes = biomeBuffers.get();
                    source.fillBiomes(x, y, z, biomes);
                }
                mesh = meshers.get().mesh(x, y, z, ids, light, biomes, ambientOcclusion, leaves);
                meshNanos.addAndGet(System.nanoTime() - start);
                meshed.incrementAndGet();
                if (obsolete(key)) {
                    mesh = null;  // left while meshing: nothing to publish
                }
            } catch (RuntimeException failure) {
                System.err.println("Section " + x + "," + y + "," + z + " failed: " + failure);
            } finally {
                // Every job reports back, so the render thread can count it finished.
                results.add(new Result(jobGeneration, version, key, mesh));
                inFlight.decrementAndGet();
            }
        }
    }

    private static int unpackX(long key) {
        return (int) (key << 0 >> 42);
    }

    private static int unpackZ(long key) {
        return (int) (key << 22 >> 42);
    }

    private static int unpackY(long key) {
        return (int) (key << 44 >> 44);
    }

    @Override
    public void close() {
        closed = true;
        workers.shutdownNow();
        try {
            workers.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        results.clear();
    }
}
