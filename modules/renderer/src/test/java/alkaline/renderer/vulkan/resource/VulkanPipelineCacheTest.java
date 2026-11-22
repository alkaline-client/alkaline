package alkaline.renderer.vulkan.resource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which cache files are trusted: right checksum, version-one header, this device's identity. */
class VulkanPipelineCacheTest {
    private static final byte[] IDENTITY = new byte[24];

    static {
        for (int index = 0; index < IDENTITY.length; index++) {
            IDENTITY[index] = (byte) (index * 7 + 3);
        }
    }

    private static byte[] data(int version, byte[] identity) {
        return ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).putInt(32).putInt(version).put(identity)
                .putLong(0x1234_5678_9ABCL).array();
    }

    private static Path write(Path dir, byte[] data, boolean goodCrc) throws Exception {
        CRC32 crc = new CRC32();
        crc.update(data);
        Path file = dir.resolve("cache.bin");
        Files.write(file, ByteBuffer.allocate(data.length + 8).order(ByteOrder.LITTLE_ENDIAN).put(data)
                .putLong(goodCrc ? crc.getValue() : crc.getValue() ^ 1).array());
        return file;
    }

    @Test
    void loadsOnlyMatchingIntactData(@TempDir Path dir) throws Exception {
        byte[] good = data(1, IDENTITY);
        assertArrayEquals(good, VulkanPipelineCache.read(write(dir, good, true), IDENTITY));
        assertNull(VulkanPipelineCache.read(write(dir, good, false), IDENTITY));
        assertNull(VulkanPipelineCache.read(write(dir, data(2, IDENTITY), true), IDENTITY));
        byte[] other = IDENTITY.clone();
        other[23]++;
        assertNull(VulkanPipelineCache.read(write(dir, data(1, other), true), IDENTITY));
        assertNull(VulkanPipelineCache.read(dir.resolve("missing.bin"), IDENTITY));
    }
}
