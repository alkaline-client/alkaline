package alkaline.client.worlds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.NbtIo;
import alkaline.game.data.nbt.NbtCompound;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class IntegratedServerTest {
    @TempDir
    Path temp;

    private static NbtCompound read(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            return NbtIo.readCompressed(input);
        }
    }

    private static void write(NbtCompound tag, Path file) throws IOException {
        try (OutputStream output = Files.newOutputStream(file)) {
            NbtIo.writeCompressed(tag, output);
        }
    }

    @Test
    void aVanillaSaveRoundTripsThroughTheDedicatedServer() throws IOException {
        Path save = temp.resolve("saves").resolve("Old Save");
        Files.createDirectories(save);
        NbtCompound player = new NbtCompound();
        player.putFloat("Health", 17f);
        NbtCompound data = new NbtCompound();
        data.putString("LevelName", "My World");
        data.putInt("GameType", 1);
        data.putByte("Difficulty", (byte) 3);
        data.putBoolean("allowCommands", true);
        data.put("Player", player);
        NbtCompound level = new NbtCompound();
        level.put("Data", data);
        write(level, save.resolve("level.dat"));

        Path home = temp.resolve("server");
        // Review finding S7: nothing starts until the player agreed to the EULA in Alkaline's notice.
        assertThrows(IOException.class, () -> IntegratedServer.Launch.prepare(home,
                new IntegratedServer.World(save, "My World"), "Steve", 8));
        Files.createDirectories(home);
        Files.writeString(home.resolve("eula.txt"), "# Accepted by Alkaline for its local singleplayer server\neula=true\n");
        assertFalse(IntegratedServer.eulaAccepted(home), "an older automatic acceptance is not the player's");
        IntegratedServer.acceptEula(home);
        assertTrue(IntegratedServer.eulaAccepted(home));
        IntegratedServer.Launch launch = IntegratedServer.Launch.prepare(home,
                new IntegratedServer.World(save, "My World"), "Steve", 8);

        UUID uuid = IntegratedServer.offlineUuid("Steve");
        assertEquals(17f, read(save.resolve("playerdata").resolve(uuid + ".dat")).getFloat("Health"));
        assertTrue(Files.isSameFile(launch.container.resolve("Old Save"), save));
        assertTrue(Files.isSameFile(launch.container.resolve("Old Save_nether").resolve("DIM-1"), save.resolve("DIM-1")));
        assertTrue(Files.isSameFile(launch.container.resolve("Old Save_the_end").resolve("DIM1"), save.resolve("DIM1")));
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(home.resolve("server.properties"))) {
            properties.load(input);
        }
        assertEquals("1", properties.getProperty("gamemode"));
        assertEquals("3", properties.getProperty("difficulty"));
        assertEquals("false", properties.getProperty("online-mode"));
        assertEquals("127.0.0.1", properties.getProperty("server-ip"));
        assertTrue(Files.readString(home.resolve("ops.json")).contains(uuid.toString()));
        assertTrue(Files.readString(home.resolve("eula.txt")).contains("eula=true"));

        // The server renames the world to its level name and saves the player under its UUID.
        NbtCompound saved = read(save.resolve("level.dat"));
        saved.getCompound("Data").putString("LevelName", "Old Save");
        write(saved, save.resolve("level.dat"));
        NbtCompound played = new NbtCompound();
        played.putFloat("Health", 9f);
        write(played, save.resolve("playerdata").resolve(uuid + ".dat"));

        launch.finish();
        NbtCompound restored = read(save.resolve("level.dat")).getCompound("Data");
        assertEquals("My World", restored.getString("LevelName"));
        assertEquals(9f, restored.getCompound("Player").getFloat("Health"));
        // Preparing again reuses the links.
        IntegratedServer.Launch.prepare(home, new IntegratedServer.World(save, "My World"), "Steve", 8);
    }

    @Test
    void newWorldFoldersFollowVanillasNaming() throws IOException {
        Path saves = temp.resolve("saves");
        WorldLibrary library = new WorldLibrary(saves);
        assertEquals(saves.resolve("New World"), library.newWorldFolder("New World"));
        Files.createDirectories(saves.resolve("New World"));
        assertEquals(saves.resolve("New World-"), library.newWorldFolder("New World"));
        assertEquals(saves.resolve("a_b_"), library.newWorldFolder("a/b?"));
        assertEquals(saves.resolve("_CON_"), library.newWorldFolder("CON"));
    }
}
