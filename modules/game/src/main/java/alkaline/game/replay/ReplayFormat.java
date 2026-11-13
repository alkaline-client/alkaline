package alkaline.game.replay;

/**
 * The Alkaline replay file ({@code .akr}), version 1. Everything is big-endian.
 *
 * <pre>
 * header   "AKRP"  u16 version  u16 protocol (47)  u64 start (epoch ms)  str server  str player
 * block*   u32 compressed length  u32 raw length  u64 first time  u64 last time  deflate(records)
 * index    "AKRI"  u32 blocks  { u64 file offset  u64 first time  u64 last time }*
 *                  u32 markers { u64 time  str label }*
 * trailer  u64 index offset  "AKRE"
 * record   u8 kind  varlong time since the previous record  varint length  payload
 * str      u16 length  UTF-8 bytes
 * </pre>
 *
 * Times are microseconds since recording started. A file whose writer never closed it has no index or trailer: its
 * blocks still read in order from just after the header, so a crash loses at most the block being filled. The index
 * and trailer are uncompressed so tools that only need the timeline (the Rust replay kit) read them without
 * inflating anything or understanding Minecraft packets.
 */
public final class ReplayFormat {
    public static final int HEADER_MAGIC = 0x414B5250; // "AKRP"
    public static final int INDEX_MAGIC = 0x414B5249; // "AKRI"
    public static final int TRAILER_MAGIC = 0x414B5245; // "AKRE"
    public static final int VERSION = 1;
    public static final int PROTOCOL = 47;
    /** Bytes of a block's header before its compressed records. */
    public static final int BLOCK_HEADER_BYTES = 24;
    /** Bytes of the trailer: the index offset and the magic. */
    public static final int TRAILER_BYTES = 12;

    /** A play packet from the server as received: its id VarInt, then its fields. */
    public static final int SERVER_PACKET = 0;
    /** The local player at the end of a tick ({@link SelfState}); the server never echoes it back. */
    public static final int SELF_STATE = 1;
    /** A marker the player set; the payload is its UTF-8 label. */
    public static final int MARKER = 2;

    private ReplayFormat() {
    }
}
