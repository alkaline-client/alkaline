package alkaline.protocol.modern;

import alkaline.game.net.PacketBuffer;
import alkaline.version.Registries;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.Map;

/**
 * Readers for the play packets that make sounds and particles, ported from the 26.3 {@code Clientbound*Packet}
 * codecs each method names. Sound and particle ids resolve to names through the release's registries, so the
 * game looks assets up by name. They run on the reader thread and return {@link ModernSession} events.
 */
public final class ModernEffects {
    /** A particle's extra fields (26.3 {@code ParticleOptions}); {@link None} for a simple particle type. */
    public sealed interface ParticleOptions {
    }

    /** SimpleParticleType: nothing more. */
    public record None() implements ParticleOptions {
    }

    /** BlockParticleOption ({@code block}, {@code falling_dust}...): a block state id. */
    public record BlockState(int state) implements ParticleOptions {
    }

    /** DustParticleOptions: an RGB colour and a scale. */
    public record Dust(int rgb, float scale) implements ParticleOptions {
    }

    /** DustColorTransitionOptions: from and to RGB colours and a scale. */
    public record DustTransition(int fromRgb, int toRgb, float scale) implements ParticleOptions {
    }

    /** ColorParticleOption ({@code entity_effect}, {@code tinted_leaves}, {@code flash}): an ARGB colour. */
    public record Color(int argb) implements ParticleOptions {
    }

    /** SpellParticleOption ({@code effect}, {@code instant_effect}): an RGB colour and a power. */
    public record Spell(int rgb, float power) implements ParticleOptions {
    }

    /** PowerParticleOption ({@code dragon_breath}). */
    public record Power(float power) implements ParticleOptions {
    }

    /** ItemParticleOption ({@code item}): the item that breaks apart. */
    public record Item(ModernItemStack item) implements ParticleOptions {
    }

    /**
     * VibrationParticleOption: the destination is a block ({@code entityId} -1, at x, y, z) or an entity (by id,
     * {@code yOffset} above its feet); it arrives after {@code ticks}.
     */
    public record Vibration(int x, int y, int z, int entityId, float yOffset, int ticks) implements ParticleOptions {
    }

    /** TrailParticleOption: the point it flies to, its RGB colour, and its duration in ticks. */
    public record Trail(double x, double y, double z, int rgb, int ticks) implements ParticleOptions {
    }

    /** GeyserParticleOptions ({@code geyser}, {@code geyser_plume}). */
    public record Geyser(int waterBlocks) implements ParticleOptions {
    }

    /** GeyserBaseParticleOptions ({@code geyser_base}, {@code geyser_poof}). */
    public record GeyserBase(int waterBlocks, float burstImpulse) implements ParticleOptions {
    }

    /** SculkChargeParticleOptions. */
    public record SculkCharge(float roll) implements ParticleOptions {
    }

    /** ShriekParticleOption. */
    public record Shriek(int delayTicks) implements ParticleOptions {
    }

    /** 26.4 BubbleColumnUpParticleOptions ({@code bubble_column_up}). */
    public record BubbleColumnUp(float popChance) implements ParticleOptions {
    }

    /** 26.4 WaterCurrentDownParticleOptions ({@code current_down}). */
    public record CurrentDown(float radius) implements ParticleOptions {
    }

    private static final None NONE = new None();

    // The options codec of each 26.3+ ParticleTypes entry that has one; every other type is simple.
    private enum Kind { SIMPLE, BLOCK, DUST, DUST_TRANSITION, COLOR, SPELL, POWER, ITEM, VIBRATION, TRAIL, GEYSER,
        GEYSER_BASE, SCULK_CHARGE, SHRIEK, BUBBLE_COLUMN_UP, CURRENT_DOWN }

    private static final Map<String, Kind> KINDS = Map.ofEntries(
            Map.entry("block", Kind.BLOCK), Map.entry("block_marker", Kind.BLOCK),
            Map.entry("falling_dust", Kind.BLOCK), Map.entry("dust_pillar", Kind.BLOCK),
            Map.entry("block_crumble", Kind.BLOCK),
            Map.entry("dust", Kind.DUST), Map.entry("dust_color_transition", Kind.DUST_TRANSITION),
            Map.entry("entity_effect", Kind.COLOR), Map.entry("tinted_leaves", Kind.COLOR),
            Map.entry("flash", Kind.COLOR),
            Map.entry("effect", Kind.SPELL), Map.entry("instant_effect", Kind.SPELL),
            Map.entry("dragon_breath", Kind.POWER), Map.entry("item", Kind.ITEM),
            Map.entry("vibration", Kind.VIBRATION), Map.entry("trail", Kind.TRAIL),
            Map.entry("geyser", Kind.GEYSER), Map.entry("geyser_plume", Kind.GEYSER),
            Map.entry("geyser_base", Kind.GEYSER_BASE), Map.entry("geyser_poof", Kind.GEYSER_BASE),
            Map.entry("sculk_charge", Kind.SCULK_CHARGE), Map.entry("shriek", Kind.SHRIEK));

    // SoundSource values; ClientboundLevelParticlesPacket.RandomizationType values
    static final int SOUND_SOURCES = 11;
    private static final int RANDOMIZATION_TYPES = 3;
    // ClientboundSoundPacket.LOCATION_ACCURACY: positions travel as eighths of a block
    private static final double LOCATION_ACCURACY = 8.0;

    private final Registries.Registry sounds;
    private final Registries.Registry particles;
    private final Registries.Registry blocks;
    private final Kind[] kinds;
    private final int entitySource;
    private final ItemCodec items;

    ModernEffects(VersionData version, ItemCodec items) {
        this.items = items;
        sounds = version.registries().get("sound_event");
        particles = version.registries().get("particle_type");
        blocks = version.registries().get("block");
        boolean v778 = version.protocol() >= 778;
        kinds = new Kind[particles.size()];
        for (int id = 0; id < kinds.length; id++) {
            String name = particles.name(id);
            if (v778 && "bubble_column_up".equals(name)) {
                kinds[id] = Kind.BUBBLE_COLUMN_UP;
            } else if (v778 && "current_down".equals(name)) {
                kinds[id] = Kind.CURRENT_DOWN;
            } else {
                kinds[id] = KINDS.getOrDefault(name, Kind.SIMPLE);
            }
        }
        entitySource = version.registries().get("position_source_type").id("entity");
    }

    /** ClientboundSoundPacket: sound holder, source, fixed-point position, volume, pitch, seed. */
    ModernSession.Sound readSound(PacketBuffer packet) throws IOException {
        String[] sound = new String[1];
        float range = readSoundEvent(packet, sound);
        int source = source(packet.readVarInt());
        double x = packet.readInt() / LOCATION_ACCURACY;
        double y = packet.readInt() / LOCATION_ACCURACY;
        double z = packet.readInt() / LOCATION_ACCURACY;
        return new ModernSession.Sound(sound[0], range, source, x, y, z, packet.readFloat(), packet.readFloat(),
                packet.readLong());
    }

    /** ClientboundSoundEntityPacket: sound holder, source, entity id, volume, pitch, seed. */
    ModernSession.EntitySound readEntitySound(PacketBuffer packet) throws IOException {
        String[] sound = new String[1];
        float range = readSoundEvent(packet, sound);
        int source = source(packet.readVarInt());
        int entity = packet.readVarInt();
        return new ModernSession.EntitySound(sound[0], range, source, entity, packet.readFloat(),
                packet.readFloat(), packet.readLong());
    }

    /** ClientboundStopSoundPacket: a flags byte (1 source, 2 sound name), then those fields. */
    static ModernSession.StopSound readStopSound(PacketBuffer packet) throws IOException {
        int flags = packet.readByte();
        int source = (flags & 1) != 0 ? source(packet.readVarInt()) : -1;
        String sound = (flags & 2) != 0 ? ServerRegistries.shorten(packet.readString()) : null;
        return new ModernSession.StopSound(source, sound);
    }

    /**
     * SoundEvent.STREAM_CODEC, a holder: a var int that is a sound_event id + 1, or 0 followed by the event
     * itself (identifier and optional fixed range). Writes the name to {@code name}; returns the range, NaN for
     * a registry event or a variable range.
     */
    float readSoundEvent(PacketBuffer packet, String[] name) throws IOException {
        int holder = packet.readVarInt();
        if (holder != 0) {
            name[0] = sounds.name(holder - 1);
            if (name[0] == null) {
                throw new IOException("Sound event id " + (holder - 1) + " out of range " + sounds.size() + ".");
            }
            return Float.NaN;
        }
        name[0] = ServerRegistries.shorten(packet.readString());
        return packet.readBoolean() ? packet.readFloat() : Float.NaN;
    }

    /** A particle type id and its {@link ParticleOptions} (26.3 {@code ParticleTypes.STREAM_CODEC}). */
    record TypedParticle(String particle, ParticleOptions options) {
    }

    TypedParticle readTypedParticle(PacketBuffer packet) throws IOException {
        int type = packet.readVarInt();
        if (type < 0 || type >= kinds.length) {
            throw new IOException("Particle type " + type + " out of range " + kinds.length + ".");
        }
        return new TypedParticle(particles.name(type), readOptions(kinds[type], packet));
    }

    /**
     * ClientboundLevelParticlesPacket: particle type and options, limiter override, always show, position,
     * spread, maximum speeds, count, randomization type. A type this table misreads would leave bytes over, so
     * leftovers fail the packet rather than producing wrong particles.
     */
    ModernSession.Particles readParticles(PacketBuffer packet) throws IOException {
        int type = packet.readVarInt();
        if (type < 0 || type >= kinds.length) {
            throw new IOException("Particle type " + type + " out of range " + kinds.length + ".");
        }
        ParticleOptions options = readOptions(kinds[type], packet);
        boolean overrideLimiter = packet.readBoolean();
        boolean alwaysShow = packet.readBoolean();
        double x = packet.readDouble();
        double y = packet.readDouble();
        double z = packet.readDouble();
        float spreadX = packet.readFloat();
        float spreadY = packet.readFloat();
        float spreadZ = packet.readFloat();
        float speedX = packet.readFloat();
        float speedY = packet.readFloat();
        float speedZ = packet.readFloat();
        int count = packet.readVarInt();
        int randomization = packet.readVarInt();
        if (randomization < 0 || randomization >= RANDOMIZATION_TYPES) {
            randomization = 0;  // ByIdMap.OutOfBoundsStrategy.ZERO
        }
        if (packet.remaining() != 0) {
            throw new IOException("Particle " + particles.name(type) + " left " + packet.remaining() + " bytes.");
        }
        return new ModernSession.Particles(particles.name(type), options, overrideLimiter, alwaysShow, x, y, z,
                spreadX, spreadY, spreadZ, speedX, speedY, speedZ, count, randomization);
    }

    private ParticleOptions readOptions(Kind kind, PacketBuffer packet) throws IOException {
        return switch (kind) {
            case SIMPLE -> NONE;
            case BLOCK -> new BlockState(packet.readVarInt());
            case DUST -> new Dust(packet.readInt(), packet.readFloat());
            case DUST_TRANSITION -> new DustTransition(packet.readInt(), packet.readInt(), packet.readFloat());
            case COLOR -> new Color(packet.readInt());
            case SPELL -> new Spell(packet.readInt(), packet.readFloat());
            case POWER -> new Power(packet.readFloat());
            case ITEM -> new Item(items.readTemplate(packet));
            case VIBRATION -> readVibration(packet);
            case TRAIL -> new Trail(packet.readDouble(), packet.readDouble(), packet.readDouble(), packet.readInt(),
                    packet.readVarInt());
            case GEYSER -> new Geyser(packet.readInt());
            case GEYSER_BASE -> new GeyserBase(packet.readInt(), packet.readFloat());
            case SCULK_CHARGE -> new SculkCharge(packet.readFloat());
            case SHRIEK -> new Shriek(packet.readVarInt());
            case BUBBLE_COLUMN_UP -> new BubbleColumnUp(packet.readFloat());
            case CURRENT_DOWN -> new CurrentDown(packet.readFloat());
        };
    }

    /** PositionSource.STREAM_CODEC (block: a position; entity: id and y offset), then the arrival tick count. */
    private Vibration readVibration(PacketBuffer packet) throws IOException {
        int sourceType = packet.readVarInt();
        if (sourceType == entitySource) {
            int entity = packet.readVarInt();
            float offset = packet.readFloat();
            return new Vibration(0, 0, 0, entity, offset, packet.readVarInt());
        }
        long position = packet.readLong();
        return new Vibration(ModernSession.blockX(position), ModernSession.blockY(position),
                ModernSession.blockZ(position), -1, 0.0F, packet.readVarInt());
    }

    /** ClientboundLevelEventPacket: event type, block position, data, and whether every player hears it. */
    static ModernSession.LevelEvent readLevelEvent(PacketBuffer packet) throws IOException {
        int type = packet.readInt();
        long position = packet.readLong();
        return new ModernSession.LevelEvent(type, ModernSession.blockX(position), ModernSession.blockY(position),
                ModernSession.blockZ(position), packet.readInt(), packet.readBoolean());
    }

    /** ClientboundBlockEventPacket: position, two unsigned bytes, and the block by registry id. */
    ModernSession.BlockEvent readBlockEvent(PacketBuffer packet) throws IOException {
        long position = packet.readLong();
        int type = packet.readUnsignedByte();
        int data = packet.readUnsignedByte();
        int block = packet.readVarInt();
        String name = blocks.name(block);
        if (name == null) {
            throw new IOException("Block id " + block + " out of range " + blocks.size() + ".");
        }
        return new ModernSession.BlockEvent(ModernSession.blockX(position), ModernSession.blockY(position),
                ModernSession.blockZ(position), type, data, name);
    }

    /** FriendlyByteBuf.readEnum(SoundSource): an ordinal that must exist. */
    private static int source(int ordinal) throws IOException {
        if (ordinal < 0 || ordinal >= SOUND_SOURCES) {
            throw new IOException("Sound source " + ordinal + ".");
        }
        return ordinal;
    }
}
