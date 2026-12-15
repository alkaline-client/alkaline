package alkaline.game.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.junit.jupiter.api.Test;

/** Framing and compression of {@link Connection} against a raw loopback peer. */
class ConnectionTest {
    private static final Duration LIMIT = Duration.ofSeconds(5);

    @Test
    void compressedPacketsRoundTrip() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Connection connection = Connection.open("127.0.0.1", server.getLocalPort(), 2000);
             Socket peer = server.accept()) {
            connection.compression(16);
            byte[] body = new byte[300];
            for (int i = 0; i < body.length; i++) {
                body[i] = (byte) (i % 7);
            }
            connection.send(0x17, new PacketBuffer().writeBytes(body));
            connection.send(0x00, new PacketBuffer().writeVarInt(5)); // below the threshold: sent uncompressed

            DataInputStream in = new DataInputStream(peer.getInputStream());
            byte[] first = frame(in);
            PacketBuffer header = PacketBuffer.wrap(first);
            int dataLength = header.readVarInt();
            Inflater inflater = new Inflater();
            inflater.setInput(first, first.length - header.remaining(), header.remaining());
            byte[] inflated = new byte[dataLength];
            assertEquals(dataLength, inflater.inflate(inflated));
            inflater.end();
            PacketBuffer packet = PacketBuffer.wrap(inflated);
            assertEquals(0x17, packet.readVarInt());
            assertArrayEquals(body, packet.readBytes(packet.remaining()));

            PacketBuffer second = PacketBuffer.wrap(frame(in));
            assertEquals(0, second.readVarInt());
            assertEquals(0x00, second.readVarInt());
            assertEquals(5, second.readVarInt());

            // And the reverse direction: a compressed frame from the peer inflates to the same packet.
            writeCompressed(peer.getOutputStream(), inflated, null);
            PacketBuffer read = connection.read();
            assertEquals(0x17, read.readVarInt());
            assertArrayEquals(body, read.readBytes(read.remaining()));
        }
    }

    /** Review finding B2: a zlib stream that asks for a preset dictionary once spun the network thread forever. */
    @Test
    void presetDictionaryPacketFailsInsteadOfSpinning() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Connection connection = Connection.open("127.0.0.1", server.getLocalPort(), 2000);
             Socket peer = server.accept()) {
            connection.compression(0);
            writeCompressed(peer.getOutputStream(), new byte[64], new byte[]{1, 2, 3, 4});
            IOException failure = assertTimeoutPreemptively(LIMIT,
                    () -> assertThrows(IOException.class, connection::read));
            assertEquals("Compressed packet asks for a preset dictionary.", failure.getMessage());
        }
    }

    @Test
    void truncatedCompressedPacketFails() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Connection connection = Connection.open("127.0.0.1", server.getLocalPort(), 2000);
             Socket peer = server.accept()) {
            connection.compression(0);
            byte[] compressed = deflate(new byte[1000], null);
            byte[] cut = java.util.Arrays.copyOf(compressed, compressed.length / 2);
            writeFrame(peer.getOutputStream(), 1000, cut);
            assertTimeoutPreemptively(LIMIT, () -> assertThrows(IOException.class, connection::read));
        }
    }

    /** Review finding B5: a send racing a disconnect must fail with an IOException, not a NullPointerException. */
    @Test
    void sendAfterCloseIsAnIoException() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Connection connection = Connection.open("127.0.0.1", server.getLocalPort(), 2000);
            try (Socket peer = server.accept()) {
                assertTrue(peer.isConnected());
                connection.compression(0);
                connection.close();
                assertThrows(IOException.class,
                        () -> connection.send(0x17, new PacketBuffer().writeBytes(new byte[64])));
                assertThrows(IOException.class, connection::read);
            }
        }
    }

    private static byte[] deflate(byte[] data, byte[] dictionary) {
        Deflater deflater = new Deflater();
        if (dictionary != null) {
            deflater.setDictionary(dictionary);
        }
        deflater.setInput(data);
        deflater.finish();
        byte[] buffer = new byte[data.length + 64];
        int length = 0;
        while (!deflater.finished()) {
            length += deflater.deflate(buffer, length, buffer.length - length);
        }
        deflater.end();
        return java.util.Arrays.copyOf(buffer, length);
    }

    private static void writeCompressed(OutputStream out, byte[] data, byte[] dictionary) throws IOException {
        writeFrame(out, data.length, deflate(data, dictionary));
    }

    private static void writeFrame(OutputStream out, int dataLength, byte[] compressed) throws IOException {
        PacketBuffer body = new PacketBuffer().writeVarInt(dataLength).writeBytes(compressed);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        byte[] length = new PacketBuffer().writeVarInt(body.size()).toByteArray();
        frame.write(length);
        frame.write(body.toByteArray());
        out.write(frame.toByteArray());
        out.flush();
    }

    private static byte[] frame(DataInputStream in) throws IOException {
        int length = readVarInt(in);
        byte[] frame = new byte[length];
        in.readFully(frame);
        return frame;
    }

    private static int readVarInt(InputStream in) throws IOException {
        int value = 0;
        for (int shift = 0; ; shift += 7) {
            int read = in.read();
            if (read < 0) {
                throw new IOException("closed");
            }
            value |= (read & 0x7F) << shift;
            if ((read & 0x80) == 0) {
                return value;
            }
        }
    }
}
