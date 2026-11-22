package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.net.PacketBuffer;
import alkaline.version.Registries;
import alkaline.version.VersionData;
import java.io.IOException;
import org.junit.jupiter.api.Test;

/** Sound, particle, level event and block event packets as 26.3 encodes them. */
class ModernEffectsTest {
    private static final VersionData VERSION = VersionData.load("26.3");
    private static final ModernEffects EFFECTS = new ModernEffects(VERSION, new ItemCodec(VERSION));
    private static final Registries.Registry SOUNDS = VERSION.registries().get("sound_event");
    private static final Registries.Registry PARTICLES = VERSION.registries().get("particle_type");

    private static PacketBuffer read(PacketBuffer written) {
        return PacketBuffer.wrap(written.toByteArray());
    }

    /** Modern block position packing: x << 38 | z << 12 | y. */
    private static long position(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    @Test
    void decodesRegistrySoundsAtEighthBlocks() throws IOException {
        int hurt = SOUNDS.id("entity.player.hurt");
        assertTrue(hurt >= 0, "26.3 store lacks sound events");
        PacketBuffer packet = new PacketBuffer().writeVarInt(hurt + 1).writeVarInt(7)
                .writeInt(84).writeInt(-4).writeInt(513).writeFloat(1.0F).writeFloat(0.8F).writeLong(42L);
        PacketBuffer in = read(packet);
        ModernSession.Sound sound = EFFECTS.readSound(in);
        assertEquals(0, in.remaining());
        assertEquals("entity.player.hurt", sound.sound());
        assertTrue(Float.isNaN(sound.range()));
        assertEquals(7, sound.source());
        assertEquals(10.5, sound.x());
        assertEquals(-0.5, sound.y());
        assertEquals(64.125, sound.z());
        assertEquals(0.8F, sound.pitch());
        assertEquals(42L, sound.seed());
    }

    @Test
    void decodesInlineEntitySounds() throws IOException {
        PacketBuffer packet = new PacketBuffer().writeVarInt(0).writeString("custom:boom").writeBoolean(true)
                .writeFloat(32.0F).writeVarInt(5).writeVarInt(99).writeFloat(2.0F).writeFloat(1.0F).writeLong(-1L);
        PacketBuffer in = read(packet);
        ModernSession.EntitySound sound = EFFECTS.readEntitySound(in);
        assertEquals(0, in.remaining());
        assertEquals("custom:boom", sound.sound());
        assertEquals(32.0F, sound.range());
        assertEquals(99, sound.entityId());

        PacketBuffer badSource = new PacketBuffer().writeVarInt(1).writeVarInt(11);
        assertThrows(IOException.class, () -> EFFECTS.readEntitySound(read(badSource)));
    }

    @Test
    void decodesStopSound() throws IOException {
        ModernSession.StopSound all = ModernEffects.readStopSound(read(new PacketBuffer().writeByte(0)));
        assertEquals(-1, all.source());
        assertNull(all.sound());
        ModernSession.StopSound both = ModernEffects.readStopSound(read(new PacketBuffer().writeByte(3)
                .writeVarInt(1).writeString("minecraft:music.game")));
        assertEquals(1, both.source());
        assertEquals("music.game", both.sound());
    }

    private static PacketBuffer particleTail(PacketBuffer packet, int count) {
        return packet.writeBoolean(false).writeBoolean(true).writeDouble(1).writeDouble(2).writeDouble(3)
                .writeFloat(0.5F).writeFloat(0.25F).writeFloat(0.5F).writeFloat(0).writeFloat(0.1F).writeFloat(0)
                .writeVarInt(count).writeVarInt(0);
    }

    @Test
    void decodesSimpleAndTypedParticles() throws IOException {
        PacketBuffer crit = particleTail(new PacketBuffer().writeVarInt(PARTICLES.id("crit")), 12);
        ModernSession.Particles particles = EFFECTS.readParticles(read(crit));
        assertEquals("crit", particles.particle());
        assertInstanceOf(ModernEffects.None.class, particles.options());
        assertTrue(particles.alwaysShow());
        assertEquals(2.0, particles.y());
        assertEquals(0.25F, particles.spreadY());
        assertEquals(12, particles.count());

        PacketBuffer dust = particleTail(new PacketBuffer().writeVarInt(PARTICLES.id("dust")).writeInt(0xFF0000)
                .writeFloat(1.5F), 1);
        assertEquals(new ModernEffects.Dust(0xFF0000, 1.5F), EFFECTS.readParticles(read(dust)).options());

        int stone = VERSION.blocks().stateCount() > 1 ? 1 : 0;
        PacketBuffer block = particleTail(new PacketBuffer().writeVarInt(PARTICLES.id("block")).writeVarInt(stone),
                30);
        assertEquals(new ModernEffects.BlockState(stone), EFFECTS.readParticles(read(block)).options());

        PacketBuffer effect = particleTail(new PacketBuffer().writeVarInt(PARTICLES.id("entity_effect"))
                .writeInt(0x80FF00FF), 3);
        assertEquals(new ModernEffects.Color(0x80FF00FF), EFFECTS.readParticles(read(effect)).options());
    }

    @Test
    void decodesVibrationsToBlocksAndEntities() throws IOException {
        Registries.Registry sources = VERSION.registries().get("position_source_type");
        PacketBuffer toBlock = particleTail(new PacketBuffer().writeVarInt(PARTICLES.id("vibration"))
                .writeVarInt(sources.id("block")).writeLong(position(-5, -60, 300)).writeVarInt(20), 1);
        assertEquals(new ModernEffects.Vibration(-5, -60, 300, -1, 0.0F, 20),
                EFFECTS.readParticles(read(toBlock)).options());
        PacketBuffer toEntity = particleTail(new PacketBuffer().writeVarInt(PARTICLES.id("vibration"))
                .writeVarInt(sources.id("entity")).writeVarInt(17).writeFloat(1.62F).writeVarInt(8), 1);
        assertEquals(new ModernEffects.Vibration(0, 0, 0, 17, 1.62F, 8),
                EFFECTS.readParticles(read(toEntity)).options());
    }

    @Test
    void refusesParticlesWithBytesLeftOver() {
        // a dust particle read as if it were simple leaves its colour and scale behind
        PacketBuffer wrong = particleTail(new PacketBuffer().writeVarInt(PARTICLES.id("crit")), 1).writeInt(7);
        assertThrows(IOException.class, () -> EFFECTS.readParticles(read(wrong)));
        PacketBuffer outOfRange = new PacketBuffer().writeVarInt(PARTICLES.size());
        assertThrows(IOException.class, () -> EFFECTS.readParticles(read(outOfRange)));
    }

    @Test
    void decodesLevelAndBlockEvents() throws IOException {
        PacketBuffer level = new PacketBuffer().writeInt(2001).writeLong(position(10, 64, -20)).writeInt(1)
                .writeBoolean(false);
        PacketBuffer in = read(level);
        assertEquals(new ModernSession.LevelEvent(2001, 10, 64, -20, 1, false), ModernEffects.readLevelEvent(in));
        assertEquals(0, in.remaining());

        int noteBlock = VERSION.registries().get("block").id("note_block");
        assertTrue(noteBlock >= 0);
        PacketBuffer block = new PacketBuffer().writeLong(position(1, 2, 3)).writeByte(0).writeByte(200)
                .writeVarInt(noteBlock);
        in = read(block);
        assertEquals(new ModernSession.BlockEvent(1, 2, 3, 0, 200, "note_block"), EFFECTS.readBlockEvent(in));
        assertEquals(0, in.remaining());
    }
}
