package alkaline.clientapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientMainTest {
    @Test
    void parsesStandardLauncherArguments(@TempDir Path tempDir) {
        Path gameDir = tempDir.resolve("instance/.minecraft");
        Path assetsDir = tempDir.resolve("assets");
        ClientMain.LaunchOptions options = ClientMain.LaunchOptions.parse(new String[] {
            "--username", "PrismPlayer",
            "--version", "Alkaline-2026.2.1",
            "--gameDir", gameDir.toString(),
            "--assetsDir", assetsDir.toString(),
            "--assetIndex", "1.8",
            "--uuid", "01234567-89ab-cdef-0123-456789abcdef",
            "--accessToken", "0",
            "--userType", "msa",
            "--versionType", "release",
            "--userProperties", "{}",
            "--clientId", "cid",
            "--xuid", "xid",
            "--width", "1600",
            "--height", "900",
            "--fullscreen",
            "--demo"
        });
        assertEquals("PrismPlayer", options.username());
        assertEquals(gameDir.toAbsolutePath(), options.gameDirectory());
        assertEquals(assetsDir.toAbsolutePath(), options.assetsDirectory());
        assertEquals("1.8", options.assetIndex());
        assertEquals("01234567-89ab-cdef-0123-456789abcdef", options.uuid());
        assertEquals("0", options.accessToken());
        assertEquals("msa", options.userType());
        assertEquals(1600, options.width());
        assertEquals(900, options.height());
    }

    @Test
    void parsesQuickPlayAndServerPortFallbacks(@TempDir Path tempDir) {
        Path gameDir = tempDir.resolve(".minecraft");
        ClientMain.LaunchOptions quickJoin = ClientMain.LaunchOptions.parse(new String[] {
            "--quickPlayMultiplayer", "play.example.net:25565"
        });
        assertEquals("play.example.net:25565", quickJoin.join());

        ClientMain.LaunchOptions serverPort = ClientMain.LaunchOptions.parse(new String[] {
            "--server", "mc.example.net",
            "--port", "25577",
            "--gameDir", gameDir.toString(),
            "--quickPlaySingleplayer", "Survival World"
        });
        assertEquals("mc.example.net:25577", serverPort.join());
        assertEquals(gameDir.resolve("saves").resolve("Survival World").toAbsolutePath(), serverPort.world());
    }

    @Test
    void rejectsUnknownArgument() {
        assertThrows(IllegalArgumentException.class, () ->
                ClientMain.LaunchOptions.parse(new String[] {"--definitely-unknown-flag"}));
    }
}
