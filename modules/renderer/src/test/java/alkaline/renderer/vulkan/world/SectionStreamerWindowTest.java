package alkaline.renderer.vulkan.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The streamer's boundary-difference window update against recomputing the whole disk. */
class SectionStreamerWindowTest {
    private static Set<Long> full(int radius, int cx, int cz) {
        Set<Long> columns = new HashSet<>();
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if (dx * dx + dz * dz <= radius * radius + radius) {
                    columns.add(pack(cx + dx, cz + dz));
                }
            }
        }
        return columns;
    }

    private static long pack(int x, int z) {
        return (long) x << 32 | (z & 0xFFFFFFFFL);
    }

    @Test
    void randomPathsMatchFullRecomputation() {
        Random random = new Random(1234);
        for (int radius : new int[] {0, 1, 2, 8, 13, 32}) {
            int[] disk = SectionStreamer.diskOffsets(radius);
            int cx = random.nextInt(2000) - 1000;
            int cz = random.nextInt(2000) - 1000;
            Set<Long> window = full(radius, cx, cz);
            assertEquals(window.size(), disk.length / 2);
            for (int move = 0; move < 400; move++) {
                int nx;
                int nz;
                switch (move % 4) {
                    case 0 -> { nx = cx + random.nextInt(3) - 1; nz = cz + random.nextInt(3) - 1; }  // step
                    case 1 -> { nx = cx + random.nextInt(2 * radius + 3) - radius - 1; nz = cz; }   // run
                    case 2 -> { nx = -cx - 7; nz = cz - 3 * radius - 5; }                           // teleport
                    default -> { nx = cx - 1; nz = cz + 1; }                                        // diagonal
                }
                Set<Long> left = new HashSet<>();
                Set<Long> entered = new HashSet<>();
                SectionStreamer.columnDiff(disk, radius, cx, cz, nx, nz,
                        (x, z) -> assertTrue(left.add(pack(x, z))), (x, z) -> assertTrue(entered.add(pack(x, z))));
                for (long column : left) {
                    assertTrue(window.remove(column));
                }
                for (long column : entered) {
                    assertTrue(window.add(column));
                }
                cx = nx;
                cz = nz;
                assertEquals(full(radius, cx, cz), window);
            }
        }
    }
}
