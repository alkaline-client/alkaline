package alkaline.game.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.net.PacketBuffer;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplayRoundTripTest {
    @TempDir
    Path directory;

    private static PacketBuffer packet(int id, int value) {
        byte[] bytes = new PacketBuffer().writeVarInt(id).writeInt(value).toByteArray();
        PacketBuffer buffer = PacketBuffer.wrap(bytes);
        return buffer;
    }

    /** Records 30 seconds: a packet every 10 ms, a self state per tick, a marker at 12 s. */
    private Path record(Path path) throws IOException {
        long start = 1_000_000_000L;
        try (ReplayWriter writer = new ReplayWriter(path, start, 1_700_000_000_000L, "mc.example.net", "Steve")) {
            for (int step = 0; step < 3000; step++) {
                long nanos = start + step * 10_000_000L;
                writer.received(nanos, packet(0x15, step));
                if (step % 5 == 0) {
                    writer.self(nanos, new SelfState(step, 64.0, -step, step * 0.5f, -10f, 0.25f, step % 9,
                            SelfState.ON_GROUND | (step % 2 == 0 ? SelfState.SPRINTING : 0)));
                }
                if (step == 1200) {
                    writer.marker(nanos, "clutch");
                }
            }
            assertEquals(0, writer.dropped());
        }
        return path;
    }

    @Test
    void everyRecordComesBackInOrderWithItsTime() throws IOException {
        Path path = record(directory.resolve("session.akr"));
        try (ReplayReader reader = new ReplayReader(path)) {
            assertTrue(reader.finished());
            assertEquals("mc.example.net", reader.server());
            assertEquals("Steve", reader.player());
            assertEquals(1_700_000_000_000L, reader.startEpochMillis());
            assertTrue(reader.blocks().size() >= 6, "5 s blocks over 30 s: " + reader.blocks().size());
            assertEquals(List.of(new ReplayReader.Marker(12_000_000L, "clutch")), reader.markers());
            assertEquals(29_990_000L, reader.durationMicros());
            List<ReplayReader.Record> records = new ArrayList<>();
            reader.records(0L, record -> records.add(record));
            assertEquals(3000 + 600 + 1, records.size());
            int packets = 0;
            long previous = -1;
            for (ReplayReader.Record record : records) {
                assertTrue(record.micros() >= previous);
                previous = record.micros();
                if (record.kind() == ReplayFormat.SERVER_PACKET) {
                    PacketBuffer in = PacketBuffer.wrap(record.payload());
                    assertEquals(0x15, in.readVarInt());
                    assertEquals(packets, in.readInt());
                    assertEquals(packets * 10_000L, record.micros());
                    packets++;
                } else if (record.kind() == ReplayFormat.SELF_STATE) {
                    SelfState state = SelfState.decode(record.payload());
                    assertEquals(64.0, state.y());
                    assertEquals(state.x() * 10_000L, record.micros());
                }
            }
            assertEquals(3000, packets);
        }
    }

    @Test
    void readingFromATimeStartsAtTheBlockThatReachesIt() throws IOException {
        Path path = record(directory.resolve("seek.akr"));
        try (ReplayReader reader = new ReplayReader(path)) {
            long[] first = {-1};
            reader.records(20_000_000L, record -> {
                first[0] = record.micros();
                return false;
            });
            ReplayReader.Block block = reader.blocks().stream().filter(b -> b.lastMicros() >= 20_000_000L)
                    .findFirst().orElseThrow();
            assertEquals(block.firstMicros(), first[0]);
            assertTrue(first[0] <= 20_000_000L && first[0] > 10_000_000L);
        }
    }

    @Test
    void aRecordingCutShortKeepsItsCompleteBlocks() throws IOException {
        Path path = record(directory.resolve("crash.akr"));
        long cut;
        try (ReplayReader reader = new ReplayReader(path)) {
            // Lose the index and half of the last block, as a crash while writing it would.
            ReplayReader.Block last = reader.blocks().getLast();
            long indexAt = Files.size(path);
            cut = last.offset() + (indexAt - last.offset()) / 4;
        }
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            file.setLength(cut);
        }
        try (ReplayReader reader = new ReplayReader(path)) {
            assertFalse(reader.finished());
            assertEquals(List.of(new ReplayReader.Marker(12_000_000L, "clutch")), reader.markers());
            int[] count = {0};
            reader.records(0L, record -> {
                count[0]++;
                return true;
            });
            assertTrue(count[0] > 2000 && count[0] < 3601, "records kept: " + count[0]);
        }
    }

    @Test
    void selfStatesSurviveEncoding() {
        SelfState state = new SelfState(1.5, -2.25, 3e7, 359.5f, -90f, 0.75f, 8,
                SelfState.SNEAKING | SelfState.USING_ITEM);
        assertEquals(state, SelfState.decode(state.encode()));
        assertArrayEquals(state.encode(), SelfState.decode(state.encode()).encode());
    }
}
