package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.NbtString;
import alkaline.game.net.PacketBuffer;
import alkaline.version.VersionData;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ItemCodecTest {
    private static final VersionData VERSION = VersionData.load("26.3");
    private final ItemCodec codec = new ItemCodec(VERSION);

    @Test
    void everyComponentTypeHasAReader() {
        assertEquals(List.of(), codec.missing());
        assertEquals(List.of(), new ItemCodec(VersionData.load("26.4")).missing());
    }

    @Test
    void readsAnEnchantedNamedSword() throws IOException {
        var types = VERSION.registries().get("data_component_type");
        int sword = VERSION.registries().get("item").id("diamond_sword");
        PacketBuffer out = new PacketBuffer().writeVarInt(1).writeVarInt(sword)
                .writeVarInt(4).writeVarInt(1)
                .writeVarInt(types.id("damage")).writeVarInt(12)
                .writeVarInt(types.id("custom_name")).writeUnnamedNbt(new NbtString("Blade"))
                .writeVarInt(types.id("enchantments")).writeVarInt(1).writeVarInt(5).writeVarInt(3)
                .writeVarInt(types.id("trim")).writeVarInt(3).writeVarInt(0).writeString("minecraft:test")
                .writeUnnamedNbt(new NbtString("Test")).writeBoolean(false)
                .writeVarInt(types.id("tooltip_display"));
        PacketBuffer in = PacketBuffer.wrap(out.toByteArray());
        ModernItemStack stack = codec.readStack(in);
        assertEquals(0, in.remaining());
        assertEquals(sword, stack.item());
        assertEquals(12, stack.damage());
        assertEquals("Blade", Text.plain(stack.customName()));
        assertEquals(Map.of(5, 3), stack.enchantments());
        assertTrue(stack.glint());
        assertTrue(stack.components().removed().contains("tooltip_display"));
        assertEquals(List.of(2, List.of("minecraft:test", new NbtString("Test"), false)), stack.component("trim"));
    }

    @Test
    void emptySlotsAreNull() throws IOException {
        assertNull(codec.readStack(PacketBuffer.wrap(new PacketBuffer().writeVarInt(0).toByteArray())));
    }
}
