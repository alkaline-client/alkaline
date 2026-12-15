package alkaline.game.net;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * One Minecraft TCP connection, legacy or modern (both families frame packets alike): VarInt length framing,
 * zlib compression above the server's threshold, and AES/CFB8 encryption with the shared secret once login
 * enables it. {@link #read} is called from one reader thread and {@link #send} from any thread (sends are
 * serialized).
 */
public final class Connection implements AutoCloseable {
    /** Vanilla rejects packets longer than 2 MiB (2^21) before decompression framing; so does this. */
    private static final int MAX_FRAME = 2 * 1024 * 1024;
    private static final int MAX_UNCOMPRESSED = 8 * 1024 * 1024;

    private final Socket socket;
    private InputStream in;
    private OutputStream out;
    private int inboundCompressionThreshold = -1;
    private int outboundCompressionThreshold = -1;
    private final Inflater inflater = new Inflater();
    private final Deflater deflater = new Deflater();
    private final Object sendLock = new Object();
    /** Guarded by {@link #sendLock}. */
    private final PacketBuffer sendBuffer = new PacketBuffer();
    /** Guarded by {@link #sendLock}. */
    private byte[] compressBuffer = new byte[256];
    /** Reused by the single reader thread for compressed frames up to 64 KiB. */
    private byte[] readScratch = new byte[4096];
    private volatile boolean closed;

    private Connection(Socket socket) throws IOException {
        this.socket = socket;
        in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
        out = new BufferedOutputStream(socket.getOutputStream(), 1 << 16);
    }

    public static Connection open(String host, int port, int timeoutMillis) throws IOException {
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), timeoutMillis);
            return new Connection(socket);
        } catch (IOException failure) {
            socket.close();
            throw failure;
        }
    }

    /** Wraps an already connected socket (the accepting side of a local test server). */
    public static Connection wrap(Socket socket) throws IOException {
        socket.setTcpNoDelay(true);
        return new Connection(socket);
    }

    /** Sets how long a read may block before failing (0: forever). */
    public void readTimeout(int millis) throws IOException {
        socket.setSoTimeout(millis);
    }

    /** Packets of at least {@code threshold} bytes are compressed from now on; negative disables it. */
    public void compression(int threshold) {
        inboundCompressionThreshold = threshold;
        outboundCompressionThreshold = threshold;
    }

    /** Enables inbound compression independently (protocol 778 apply_options). */
    public void inboundCompression(int threshold) {
        inboundCompressionThreshold = threshold;
    }

    /** Enables outbound compression independently (protocol 778 apply_options). */
    public void outboundCompression(int threshold) {
        synchronized (sendLock) {
            outboundCompressionThreshold = threshold;
        }
    }

    /** Encrypts inbound reads with the given initialized cipher, preserving already-buffered bytes. */
    public void encryptInbound(Cipher decrypt) {
        in = new BufferedInputStream(new CipherInputStream(in, decrypt), 1 << 16);
    }

    /** Encrypts outbound writes with the given initialized cipher after flushing pending unencrypted bytes. */
    public void encryptOutbound(Cipher encrypt) throws IOException {
        synchronized (sendLock) {
            out.flush();
            out = new BufferedOutputStream(new CipherOutputStream(socket.getOutputStream(), encrypt), 1 << 16);
        }
    }

    /** Encrypts both directions with AES/CFB8, the shared secret serving as key and IV, from now on. */
    public void encrypt(byte[] sharedSecret) throws IOException {
        try {
            SecretKeySpec key = new SecretKeySpec(sharedSecret, "AES");
            Cipher decrypt = Cipher.getInstance("AES/CFB8/NoPadding");
            decrypt.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(sharedSecret));
            Cipher encrypt = Cipher.getInstance("AES/CFB8/NoPadding");
            encrypt.init(Cipher.ENCRYPT_MODE, key, new IvParameterSpec(sharedSecret));
            synchronized (sendLock) {
                out.flush();
                in = new BufferedInputStream(new CipherInputStream(in, decrypt), 1 << 16);
                out = new BufferedOutputStream(new CipherOutputStream(socket.getOutputStream(), encrypt), 1 << 16);
            }
        } catch (GeneralSecurityException failure) {
            throw new IOException("AES/CFB8 is unavailable: " + failure.getMessage(), failure);
        }
    }

    /** Sends one packet: its id followed by the body. */
    public void send(int packetId, PacketBuffer body) throws IOException {
        synchronized (sendLock) {
            if (closed) {
                throw new IOException("Connection closed");
            }
            // The id and body go into one reused buffer, and compression into another: no per-packet copies.
            PacketBuffer packet = sendBuffer;
            packet.clear();
            packet.writeVarInt(packetId);
            if (body != null) {
                packet.writeBytes(body.array(), 0, body.size());
            }
            byte[] data = packet.array();
            int length = packet.size();
            if (outboundCompressionThreshold >= 0) {
                if (length >= outboundCompressionThreshold) {
                    deflater.reset();
                    deflater.setInput(data, 0, length);
                    deflater.finish();
                    if (compressBuffer.length < length + 64) {
                        compressBuffer = new byte[length + 64];
                    }
                    int compressed = 0;
                    while (!deflater.finished()) {
                        if (compressed == compressBuffer.length) {
                            compressBuffer = Arrays.copyOf(compressBuffer, compressBuffer.length * 2);
                        }
                        compressed += deflater.deflate(compressBuffer, compressed, compressBuffer.length - compressed);
                    }
                    writeVarInt(out, PacketBuffer.varIntSize(length) + compressed);
                    writeVarInt(out, length);
                    out.write(compressBuffer, 0, compressed);
                } else {
                    writeVarInt(out, length + 1);
                    writeVarInt(out, 0);
                    out.write(data, 0, length);
                }
            } else {
                writeVarInt(out, length);
                out.write(data, 0, length);
            }
            out.flush();
        }
    }

    /** Reads the next packet; its first field is the packet id (read it with {@link PacketBuffer#readVarInt}). */
    public PacketBuffer read() throws IOException {
        int length = readVarInt(in);
        if (length <= 0 || length > MAX_FRAME) {
            throw new IOException("Bad packet length " + length);
        }
        if (inboundCompressionThreshold < 0) {
            byte[] frame = new byte[length];
            readFully(in, frame);
            return PacketBuffer.wrap(frame);
        }
        byte[] frame = length <= 65_536 ? ensureReadScratch(length) : new byte[length];
        readFully(in, frame, 0, length);
        PacketBuffer header = new PacketBuffer(frame, 0, length);
        int dataLength = header.readVarInt();
        int offset = length - header.remaining();
        if (dataLength == 0) {
            return PacketBuffer.wrap(Arrays.copyOfRange(frame, offset, length));
        }
        if (dataLength < 0 || dataLength > MAX_UNCOMPRESSED) {
            throw new IOException("Bad uncompressed length " + dataLength);
        }
        byte[] data = new byte[dataLength];
        synchronized (inflater) {
            if (closed) {
                throw new IOException("Connection closed");
            }
            inflater.reset();
            inflater.setInput(frame, offset, length - offset);
            try {
                int produced = 0;
                while (produced < dataLength) {
                    int count = inflater.inflate(data, produced, dataLength - produced);
                    if (count == 0) {
                        // With room left in the output, no progress means the stream ended early, needs more input
                        // than the frame holds, or asks for a preset dictionary (which the protocol never uses).
                        if (inflater.needsDictionary()) {
                            throw new IOException("Compressed packet asks for a preset dictionary.");
                        }
                        break;
                    }
                    produced += count;
                }
                if (produced != dataLength) {
                    throw new IOException("Packet inflated to " + produced + " of " + dataLength + " bytes.");
                }
            } catch (DataFormatException malformed) {
                throw new IOException("Corrupt compressed packet: " + malformed.getMessage(), malformed);
            }
        }
        return PacketBuffer.wrap(data);
    }

    private byte[] ensureReadScratch(int length) {
        if (readScratch.length < length) {
            int next = Math.min(65_536, Math.max(length, readScratch.length * 2));
            readScratch = new byte[next];
        }
        return readScratch;
    }

    private static void readFully(InputStream in, byte[] target, int off, int length) throws IOException {
        int remaining = length;
        int offset = off;
        while (remaining > 0) {
            int read = in.read(target, offset, remaining);
            if (read < 0) {
                throw new EOFException("Connection closed");
            }
            offset += read;
            remaining -= read;
        }
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * Closes the socket (which also wakes a blocked reader) and frees the zlib state. The inflater and deflater
     * are ended under the locks their users hold, so a read or send racing a disconnect fails with an
     * {@link IOException} rather than touching freed native memory.
     */
    @Override
    public void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
            // Closing is best effort.
        }
        synchronized (inflater) {
            inflater.end();
        }
        synchronized (sendLock) {
            deflater.end();
        }
    }

    private static void writeVarInt(OutputStream out, int value) throws IOException {
        while ((value & ~0x7F) != 0) {
            out.write(value & 0x7F | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    private static int readVarInt(InputStream in) throws IOException {
        int value = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int read = in.read();
            if (read < 0) {
                throw new EOFException("Connection closed");
            }
            value |= (read & 0x7F) << shift;
            if ((read & 0x80) == 0) {
                return value;
            }
        }
        throw new IOException("VarInt too long");
    }

    private static void readFully(InputStream in, byte[] target) throws IOException {
        int read = 0;
        while (read < target.length) {
            int count = in.read(target, read, target.length - read);
            if (count < 0) {
                throw new EOFException("Connection closed");
            }
            read += count;
        }
    }
}
