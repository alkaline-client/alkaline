package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtIntArray;
import alkaline.game.data.nbt.NbtList;
import alkaline.game.data.nbt.NbtString;
import alkaline.version.BlockTable;
import alkaline.version.Registries;
import alkaline.version.VersionData;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Block entities in the modern world, and the sign, banner and skull data 26.3 sends. */
class ModernBlockEntitiesTest {
    private static final VersionData VERSION = VersionData.load("26.3");
    private static final BlockTable BLOCKS = VERSION.blocks();
    private static final Registries.Registry TYPES = VERSION.registries().get("block_entity_type");

    private static int block(String name) {
        for (int id = 0; id < BLOCKS.count(); id++) {
            if (BLOCKS.known(id) && BLOCKS.name(id).equals(name)) {
                return id;
            }
        }
        throw new AssertionError("26.3 has no block " + name);
    }

    private static ModernWorld worldWithColumn() {
        ModernWorld world = new ModernWorld(-4, 24, BLOCKS);
        world.put(new ChunkColumn(0, 0, -4, 24));
        return world;
    }

    private static NbtCompound text(String text) {
        NbtCompound component = new NbtCompound();
        component.putString("text", text);
        return component;
    }

    @Test
    void updatesOnlyBlockEntitiesOfTheSameType() {
        ModernWorld world = worldWithColumn();
        int sign = TYPES.id("sign");
        int banner = TYPES.id("banner");
        assertTrue(sign >= 0 && banner >= 0);
        world.setState(3, 64, 5, BLOCKS.defaultState(block("oak_sign")));
        assertTrue(world.updateBlockEntity(new ChunkColumn.BlockEntity(3, 64, 5, sign, new NbtCompound())));
        assertEquals(sign, world.blockEntity(3, 64, 5).type());
        assertFalse(world.updateBlockEntity(new ChunkColumn.BlockEntity(3, 64, 5, banner, new NbtCompound())),
                "a block entity of another type ignores the update");
        assertFalse(world.updateBlockEntity(new ChunkColumn.BlockEntity(40, 64, 5, sign, new NbtCompound())),
                "nothing is kept where no column is loaded");
    }

    @Test
    void dropsTheBlockEntityWhenTheBlockChanges() {
        ModernWorld world = worldWithColumn();
        int chest = block("chest");
        int chestType = TYPES.id("chest");
        world.setState(1, 70, 1, BLOCKS.firstState(chest));
        world.updateBlockEntity(new ChunkColumn.BlockEntity(1, 70, 1, chestType, null));
        world.setState(1, 70, 1, BLOCKS.firstState(chest) + 1);
        assertNotNull(world.blockEntity(1, 70, 1), "another state of the same block keeps it");
        world.setState(1, 70, 1, BLOCKS.defaultState(block("stone")));
        assertNull(world.blockEntity(1, 70, 1));
    }

    @Test
    void readsBothSidesOfASign() {
        NbtCompound front = new NbtCompound();
        NbtList messages = new NbtList();
        // mixed tag types, as NbtOps writes them: each wrapped under the empty key
        NbtCompound wrapped = new NbtCompound();
        wrapped.put("", new NbtString("Hello"));
        messages.add(wrapped);
        messages.add(text("PvP"));
        messages.add(text(""));
        messages.add(text("§cred"));
        front.put("messages", messages);
        front.putString("color", "lime");
        front.putBoolean("has_glowing_text", true);
        NbtCompound data = new NbtCompound();
        data.put("front_text", front);
        data.putBoolean("is_waxed", true);

        ModernBlockEntities.Sign sign = ModernBlockEntities.sign(data);
        assertEquals("Hello", Text.plain(sign.front().lines().get(0)));
        assertEquals("PvP", Text.plain(sign.front().lines().get(1)));
        assertEquals("lime", sign.front().color());
        assertTrue(sign.front().glowing());
        assertTrue(sign.waxed());
        assertEquals("black", sign.back().color(), "a missing side is blank and black");
        assertEquals("", Text.plain(sign.back().lines().get(3)));
        assertEquals(4, ModernBlockEntities.sign(null).front().lines().size());
    }

    @Test
    void readsBannerLayers() {
        NbtList patterns = new NbtList();
        NbtCompound stripe = new NbtCompound();
        stripe.putString("pattern", "minecraft:stripe_bottom");
        stripe.putString("color", "red");
        patterns.add(stripe);
        NbtCompound inline = new NbtCompound();
        NbtCompound pattern = new NbtCompound();
        pattern.putString("asset_id", "custom:wave");
        pattern.putString("translation_key", "block.custom.wave");
        inline.put("pattern", pattern);
        inline.putString("color", "blue");
        patterns.add(inline);
        NbtCompound broken = new NbtCompound();
        broken.putString("color", "white");
        patterns.add(broken);
        NbtCompound data = new NbtCompound();
        data.put("patterns", patterns);
        data.put("CustomName", text("Base"));

        ModernBlockEntities.Banner banner = ModernBlockEntities.banner(data);
        assertEquals(2, banner.layers().size());
        assertEquals(new ModernBlockEntities.Layer("minecraft:stripe_bottom", "red"), banner.layers().get(0));
        assertEquals(new ModernBlockEntities.Layer("custom:wave", "blue"), banner.layers().get(1));
        assertEquals("Base", Text.plain(banner.customName()));
    }

    @Test
    void readsSkullOwners() {
        UUID uuid = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5");
        NbtCompound profile = new NbtCompound();
        profile.putString("name", "Notch");
        profile.put("id", new NbtIntArray(new int[] {(int) (uuid.getMostSignificantBits() >> 32),
                (int) uuid.getMostSignificantBits(), (int) (uuid.getLeastSignificantBits() >> 32),
                (int) uuid.getLeastSignificantBits()}));
        NbtList properties = new NbtList();
        NbtCompound textures = new NbtCompound();
        textures.putString("name", "textures");
        textures.putString("value", "e30=");
        properties.add(textures);
        profile.put("properties", properties);
        NbtCompound data = new NbtCompound();
        data.put("profile", profile);
        data.putString("note_block_sound", "minecraft:entity.zombie.ambient");

        ModernBlockEntities.Skull skull = ModernBlockEntities.skull(data);
        assertEquals("Notch", skull.ownerName());
        assertEquals(uuid, skull.ownerId());
        assertEquals("e30=", skull.textures());
        assertEquals("minecraft:entity.zombie.ambient", skull.noteBlockSound());

        NbtCompound byName = new NbtCompound();
        byName.putString("profile", "jeb_");
        assertEquals("jeb_", ModernBlockEntities.skull(byName).ownerName());

        NbtCompound mapForm = new NbtCompound();
        NbtCompound map = new NbtCompound();
        NbtList values = new NbtList();
        values.add(new NbtString("abc"));
        map.put("textures", values);
        NbtCompound mapProfile = new NbtCompound();
        mapProfile.put("properties", map);
        mapForm.put("profile", mapProfile);
        assertEquals("abc", ModernBlockEntities.skull(mapForm).textures());
    }
}
