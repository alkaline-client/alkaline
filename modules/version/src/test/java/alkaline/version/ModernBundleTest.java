package alkaline.version;

import alkaline.version.PacketTable.Direction;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The generated 26.3 bundle, checked against values read from the 26.3 data generator's reports. */
class ModernBundleTest {
    private static final VersionData DATA = VersionData.load("26.3");

    @Test
    void identity() {
        assertEquals(777, DATA.protocol());
        assertEquals(Family.MODERN, DATA.family());
        assertEquals("34", DATA.assetIndex());
        assertEquals(-4, DATA.minSectionY());
        assertEquals(19, DATA.maxSectionY());
        assertEquals("26.3", DATA.displayName());
        assertEquals("26.3", VersionData.release(Family.MODERN, 777));
        assertEquals("1.8.9", VersionData.release(Family.LEGACY, 47));
        assertEquals(null, VersionData.release(Family.LEGACY, 777));
        VersionData modern = VersionData.load("26.4");
        assertEquals(778, modern.protocol());
        assertEquals("modern", modern.displayName());
        assertEquals("26.4", VersionData.release(Family.MODERN, 778));
        int pick = modern.registries().get("item").id("diamond_pickaxe");
        ItemTable.Facts pickFacts = modern.items().facts(pick);
        assertEquals(1561, pickFacts.maxDamage());
        assertTrue(pickFacts.tool() != null && !pickFacts.tool().rules().isEmpty());
    }

    @Test
    void downloadsAndSoundSetDefaultsBakedPerVersion() {
        for (String id : new String[]{"1.8.9", "26.3", "26.4"}) {
            VersionData data = VersionData.load(id);
            VersionData.Downloads downloads = data.downloads();
            assertTrue(downloads != null, id + " missing downloads");
            assertTrue(downloads.client() != null && downloads.client().sha1().length() == 40
                    && downloads.client().size() > 0 && downloads.client().url().startsWith("https://"),
                    id + " invalid client download");
            assertTrue(downloads.assetIndex() != null && downloads.assetIndex().sha1().length() == 40
                    && downloads.assetIndex().size() > 0 && downloads.assetIndex().url().startsWith("https://"),
                    id + " invalid assetIndex download");
        }
        assertEquals("1.8", VersionData.load("1.8.9").assetIndex());
        assertEquals("34", VersionData.load("26.3").assetIndex());
        assertEquals("36", VersionData.load("26.4").assetIndex());

        // 26.4 replaces inline SoundType with block_sound_set defaults baked from data/minecraft/block_sound_set/.
        VersionData v264 = VersionData.load("26.4");
        StateTable states264 = v264.blocks().states();
        int brittleIce = v264.blocks().defaultState(v264.registries().get("block").id("brittle_ice"));
        assertEquals("brittle_ice", states264.soundSet(brittleIce));
        assertEquals("block.brittle_ice.step", states264.defaultSoundSet("brittle_ice").step());
        assertEquals("block.wool.step", states264.defaultSoundSet("fire").step());
        assertEquals("block.fire.extinguish", states264.defaultSoundSet("fire").breakSound());
        assertEquals("block.grass.step", states264.defaultSoundSet("crop").step());
        assertEquals("block.big_dripleaf.step", states264.defaultSoundSet("lily_pad").step());
        assertEquals("", states264.defaultSoundSet("cactus_flower").step());
        assertEquals(0.3F, states264.defaultSoundSet("anvil").volume());
        assertEquals(1.5F, states264.defaultSoundSet("metal").pitch());
    }

    @Test
    void statesFitSixteenBitCellsAndFollowVanillaNumbering() {
        BlockTable blocks = DATA.blocks();
        assertEquals(1286, blocks.count());
        assertEquals(35723, blocks.stateCount());
        assertTrue(blocks.stateCount() <= 1 << 16);
        int stairs = DATA.registries().get("block").id("oak_stairs");
        assertEquals("oak_stairs", blocks.name(stairs));
        // Report: facing=north, half=top, shape=straight, waterlogged=true is state 5463; waterlogged=false 5464.
        assertEquals(5463, blocks.firstState(stairs));
        assertEquals(5463, blocks.state(stairs, 0, 0, 0, 0));
        assertEquals(stairs, blocks.blockOfState(5464));
        assertEquals(1, blocks.value(5464, "waterlogged"));
        assertEquals(0, blocks.value(5464, "facing"));
        assertEquals(-1, blocks.value(5464, "lit"));
        assertEquals(0, blocks.blockOfState(0));
        assertEquals("air", blocks.name(0));
    }

    @Test
    void packetsAndRegistries() {
        PacketTable packets = DATA.packets();
        assertEquals(144, packets.count("play", Direction.CLIENTBOUND));
        assertEquals(69, packets.count("play", Direction.SERVERBOUND));
        assertEquals(1, packets.id("play", Direction.CLIENTBOUND, "add_entity"));
        assertEquals(0, packets.id("handshake", Direction.SERVERBOUND, "intention"));
        assertEquals("accept_teleportation", packets.name("play", Direction.SERVERBOUND, 0));
        assertEquals(-1, packets.id("play", Direction.CLIENTBOUND, "no_such_packet"));
        assertEquals(499, DATA.registries().get("block").id("acacia_button"));
        assertEquals(1658, DATA.registries().get("item").size());
        assertEquals(161, DATA.registries().get("entity_type").size());
    }

    @Test
    void probedStateFacts() {
        BlockTable blocks = DATA.blocks();
        StateTable states = blocks.states();
        ShapeTable shapes = DATA.shapes();
        Registries.Registry ids = DATA.registries().get("block");
        int stone = blocks.defaultState(ids.id("stone"));
        assertEquals(0, states.light(stone));
        assertEquals(15, states.dampening(stone));
        assertTrue(states.has(stone, StateTable.StateFlag.CAN_OCCLUDE));
        assertEquals(ShapeTable.FULL, states.collision(stone));
        assertEquals("block.stone.step", states.soundType(stone).step());
        assertEquals(1.5F, states.destroyTime(stone));
        assertEquals(15, states.light(blocks.defaultState(ids.id("glowstone"))));
        assertEquals(0.98F, states.friction(ids.id("ice")));
        assertEquals(0.4F, states.speedFactor(ids.id("soul_sand")));
        assertEquals(0.5F, states.jumpFactor(ids.id("honey_block")));
        // Soul sand collides 14 pixels high.
        double[] soul = shapes.boxes(states.collision(blocks.defaultState(ids.id("soul_sand"))));
        assertEquals(1, soul.length / 6);
        assertEquals(0.875, soul[4], 1e-9);
        assertEquals(StateTable.OFFSET_XYZ, states.offsetType(ids.id("short_grass")));
        assertEquals(0.25F, states.maxHorizontalOffset(ids.id("short_grass")));
        int water = blocks.defaultState(ids.id("water"));
        assertEquals("water", states.fluid(water));
        assertEquals(8, states.fluidAmount(water));
        assertEquals(ShapeTable.EMPTY, states.collision(water));
        assertEquals("invisible", states.renderShape(water));
        assertTrue(states.has(blocks.defaultState(0), StateTable.StateFlag.AIR));
        assertEquals(0, shapes.boxCount(ShapeTable.EMPTY));
    }
}
