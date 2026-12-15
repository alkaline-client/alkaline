package alkaline.diagnostics;

import alkaline.protocol.modern.ClientOptions;
import alkaline.protocol.modern.ModernSession;
import alkaline.protocol.modern.ModernWorld;
import alkaline.protocol.modern.ServerPolicy;
import alkaline.version.BlockTable;
import alkaline.version.VersionData;
import java.io.IOException;

/**
 * Joins a 26.3+ server in offline mode without a window and stands still for a few seconds: accepts the
 * teleport, reports Player Loaded once the column under the player arrives, sends a position and Client Tick End
 * every tick, then prints what arrived and the blocks under the player by name. Proves the modern protocol path
 * headless, the way {@link ConnectTest} does for 1.8.9.
 */
final class ModernConnectTest {
    private ModernConnectTest() {
    }

    static int run(String address, String username, int seconds, String versionId) {
        String host = address;
        int port = 25565;
        int colon = address.lastIndexOf(':');
        if (colon > 0) {
            host = address.substring(0, colon);
            port = Integer.parseInt(address.substring(colon + 1));
        }
        VersionData version = VersionData.load(versionId);
        long started = System.nanoTime();
        try (ModernSession session = ModernSession.connect(version, host, port, host, username, null, null,
                ServerPolicy.ACCEPT_CODE_OF_CONDUCT, ClientOptions.defaults(4))) {
            System.out.printf("Logged in as %s (%s), brand %s, %d registries, features %s (%.0f ms)%n",
                    session.profile().name(), session.profile().uuid(), session.brand(),
                    session.registries().registryNames().size(), session.features(),
                    (System.nanoTime() - started) / 1e6);
            Player player = new Player();
            long end = System.nanoTime() + seconds * 1_000_000_000L;
            int[] counts = new int[4];  // chunks, block changes, chat, teleports
            String[] gone = new String[1];
            while (System.nanoTime() < end && gone[0] == null) {
                session.drainEvents(event -> {
                    try {
                        switch (event) {
                            case ModernSession.JoinGame join -> System.out.println("Join: " + join);
                            case ModernSession.Teleport teleport -> {
                                player.apply(teleport);
                                counts[3]++;
                                System.out.println("Teleport: " + teleport);
                                session.acceptTeleport(teleport.id(), player.x, player.y, player.z, player.yaw,
                                        player.pitch);
                            }
                            case ModernSession.ChunkLoaded ignored -> counts[0]++;
                            case ModernSession.BlockChanged ignored -> counts[1]++;
                            case ModernSession.SystemChat chat -> {
                                counts[2]++;
                                System.out.println("Chat: " + chat.text());
                            }
                            case ModernSession.Disconnected disconnected -> gone[0] = disconnected.reason();
                            case ModernSession.Health health -> System.out.println("Health: " + health);
                            case ModernSession.PlayerChat line -> System.out.println("Player chat ("
                                    + (line.signed() ? "signed" : "unsigned") + "): " + line.text());
                            case ModernSession.InventoryChanged changed -> counts[1] += 0;
                            case ModernSession.Unreadable unreadable -> System.out.println("Unreadable: "
                                    + unreadable);
                            case ModernSession.SpawnPosition spawn -> System.out.println("Spawn: " + spawn);
                            default -> {
                            }
                        }
                    } catch (IOException failure) {
                        gone[0] = failure.getMessage();
                    }
                });
                if (player.placed) {
                    ModernWorld world = session.world();
                    if (!player.loaded && world.isLoaded(Math.floorDiv((int) Math.floor(player.x), 16),
                            Math.floorDiv((int) Math.floor(player.z), 16))) {
                        player.loaded = true;
                        session.sendPlayerLoaded();
                        String refused = session.sendChat("Hello from Alkaline (unsigned)");
                        System.out.println(refused == null ? "Sent chat (secure chat enforced: "
                                + session.enforcesSecureChat() + ")" : "Chat refused: " + refused);
                        session.sendChat("/me waves");
                        System.out.printf("Player loaded after %.0f ms%n", (System.nanoTime() - started) / 1e6);
                    }
                    session.sendPositionRotation(player.x, player.y, player.z, player.yaw, player.pitch, true, false);
                    session.sendTickEnd();
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (gone[0] != null) {
                System.out.println("Disconnected: " + gone[0]);
            }
            ModernWorld world = session.world();
            System.out.printf("Chunks received %d, loaded %d; block changes %d; chat %d; teleports %d%n", counts[0],
                    world.loadedColumns(), counts[1], counts[2], counts[3]);
            int x = (int) Math.floor(player.x);
            int z = (int) Math.floor(player.z);
            int feet = (int) Math.floor(player.y);
            BlockTable blocks = version.blocks();
            System.out.println("Column at the player, top down:");
            for (int y = feet + 1; y >= feet - 4; y--) {
                int state = world.state(x, y, z);
                System.out.printf("  y%-4d %-40s sky %2d block %2d biome %s%n", y, describe(blocks, state),
                        world.skyLight(x, y, z), world.blockLight(x, y, z),
                        session.registries().name("worldgen/biome", world.biome(x, y, z)));
            }
            return world.loadedColumns() > 0 && gone[0] == null ? 0 : 1;
        } catch (IOException failure) {
            System.err.println("Connection failed: " + failure.getMessage());
            return 1;
        }
    }

    /** A state as {@code name[property=value,...]}, from the version store's block table. */
    private static String describe(BlockTable blocks, int state) {
        int block = blocks.blockOfState(state);
        StringBuilder text = new StringBuilder(blocks.name(block));
        String[][] properties = blocks.properties(block);
        if (properties.length > 0) {
            text.append('[');
            for (int index = 0; index < properties.length; index++) {
                String name = properties[index][0];
                text.append(index == 0 ? "" : ",").append(name).append('=')
                        .append(properties[index][1 + blocks.value(state, name)]);
            }
            text.append(']');
        }
        return text.toString();
    }

    /** Where the server put the player (26.3 PositionMoveRotation.calculateAbsolute, position and rotation). */
    private static final class Player {
        double x;
        double y;
        double z;
        float yaw;
        float pitch;
        boolean placed;
        boolean loaded;

        void apply(ModernSession.Teleport teleport) {
            int relative = teleport.relative();
            x = ((relative & 1) != 0 ? x : 0) + teleport.x();
            y = ((relative & 2) != 0 ? y : 0) + teleport.y();
            z = ((relative & 4) != 0 ? z : 0) + teleport.z();
            yaw = ((relative & 8) != 0 ? yaw : 0) + teleport.yaw();
            pitch = Math.clamp(((relative & 16) != 0 ? pitch : 0) + teleport.pitch(), -90f, 90f);
            placed = true;
        }
    }
}
