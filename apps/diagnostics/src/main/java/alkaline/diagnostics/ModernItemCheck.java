package alkaline.diagnostics;

import alkaline.config.Json;
import alkaline.protocol.modern.ClientOptions;
import alkaline.protocol.modern.ModernItemStack;
import alkaline.protocol.modern.ModernSession;
import alkaline.protocol.modern.ServerPolicy;
import alkaline.version.VersionData;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Checks the modern item codec against a real 26.3 server. For every item in the data generator's component
 * reports ({@code reports/minecraft/components/item}), the player (an operator) is given a stick carrying that
 * item's full default component set; since a stick's defaults differ, the server sends all of them in the
 * stick's component patch. Each slot packet must decode completely. A few hand-written stacks add components no
 * item has by default (names, dyes, trims, profiles, block predicates...).
 */
final class ModernItemCheck {
    private static final long WAIT_NANOS = 3_000_000_000L;

    private ModernItemCheck() {
    }

    static int run(String address, Path reports, String username, String versionId) throws IOException {
        String host = address;
        int port = 25565;
        int colon = address.lastIndexOf(':');
        if (colon > 0) {
            host = address.substring(0, colon);
            port = Integer.parseInt(address.substring(colon + 1));
        }
        Map<String, String> gives = new TreeMap<>();
        try (Stream<Path> files = Files.list(reports)) {
            for (Path file : files.sorted().toList()) {
                Map<?, ?> report = (Map<?, ?>) Json.parse(Files.readString(file, StandardCharsets.UTF_8), 1 << 22);
                String name = file.getFileName().toString().replace(".json", "");
                gives.put(name, "stick" + components((Map<?, ?>) report.get("components")));
            }
        }
        extras().forEach((name, stack) -> gives.put("extra/" + name, stack));
        VersionData version = VersionData.load(versionId);
        int stick = version.registries().get("item").id("stick");
        try (ModernSession session = ModernSession.connect(version, host, port, host, username, null, null,
                ServerPolicy.ACCEPT_CODE_OF_CONDUCT, ClientOptions.defaults(2))) {
            standUp(session);
            int ok = 0;
            int components = 0;
            List<String> failures = new ArrayList<>();
            for (Map.Entry<String, String> give : gives.entrySet()) {
                session.sendChat("/clear @s");
                awaitEmpty(session);
                session.sendChat("/give @s " + give.getValue());
                String result = awaitStack(session, give.getKey().startsWith("extra/") ? -1 : stick);
                if (result.startsWith("ok ")) {
                    ok++;
                    components += Integer.parseInt(result.substring(3));
                } else {
                    failures.add(give.getKey() + ": " + result);
                }
                if (session.isClosed()) {
                    failures.add("connection closed");
                    break;
                }
            }
            System.out.printf("Decoded %d of %d stacks, %d components in their patches%n", ok, gives.size(),
                    components);
            failures.stream().limit(40).forEach(failure -> System.out.println("  " + failure));
            if (failures.size() > 40) {
                System.out.println("  ... " + (failures.size() - 40) + " more");
            }
            return failures.isEmpty() ? 0 : 1;
        }
    }

    /** Waits for the player's menu to hold a decoded stack (of {@code item}, or any when -1). */
    private static String awaitStack(ModernSession session, int item) {
        long end = System.nanoTime() + WAIT_NANOS;
        String[] outcome = new String[1];
        while (System.nanoTime() < end && outcome[0] == null) {
            session.drainEvents(event -> {
                switch (event) {
                    case ModernSession.Unreadable unreadable -> outcome[0] = "UNREADABLE " + unreadable.packet()
                            + ": " + unreadable.reason();
                    case ModernSession.SystemChat chat when !success(chat.text()) -> outcome[0] = "server said: "
                            + chat.text();
                    case ModernSession.Disconnected gone -> outcome[0] = "disconnected: " + gone.reason();
                    default -> {
                    }
                }
            });
            for (int slot = 9; slot < 45 && outcome[0] == null; slot++) {
                ModernItemStack stack = session.inventory().playerSlot(slot);
                if (stack != null && (item < 0 || stack.item() == item)) {
                    outcome[0] = "ok " + stack.components().added().size();
                }
            }
            sleep(2);
        }
        return outcome[0] == null ? "no stack arrived" : outcome[0];
    }

    /** Command feedback that is not an error (translation keys: the client has no language table yet). */
    private static boolean success(String text) {
        return text.isBlank() || text.startsWith("commands.give.success") || text.startsWith("commands.clear.success")
                || text.startsWith("clear.failed");
    }

    private static void standUp(ModernSession session) throws IOException {
        long end = System.nanoTime() + 10_000_000_000L;
        boolean[] placed = new boolean[1];
        while (System.nanoTime() < end && !placed[0]) {
            session.drainEvents(event -> {
                if (event instanceof ModernSession.Teleport teleport) {
                    try {
                        session.acceptTeleport(teleport.id(), teleport.x(), teleport.y(), teleport.z(),
                                teleport.yaw(), teleport.pitch());
                        session.sendPlayerLoaded();
                        placed[0] = true;
                    } catch (IOException failure) {
                        throw new java.io.UncheckedIOException(failure);
                    }
                }
            });
            sleep(20);
        }
        drainUntilQuiet(session);
    }

    /** Waits until /clear has emptied the player's menu (at most a second). */
    private static void awaitEmpty(ModernSession session) {
        long end = System.nanoTime() + 1_000_000_000L;
        while (System.nanoTime() < end) {
            session.drainEvents(event -> {
            });
            boolean empty = true;
            for (int slot = 9; slot < 45 && empty; slot++) {
                empty = session.inventory().playerSlot(slot) == null;
            }
            if (empty) {
                return;
            }
            sleep(2);
        }
    }

    private static void drainUntilQuiet(ModernSession session) {
        for (int round = 0; round < 10; round++) {
            session.drainEvents(event -> {
            });
            sleep(5);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stacks with components no item has by default. */
    private static Map<String, String> extras() {
        Map<String, String> extras = new TreeMap<>();
        extras.put("named sword", "diamond_sword[custom_name=\"Blade\",enchantments={\"minecraft:sharpness\":5},"
                + "damage=12,unbreakable={},enchantment_glint_override=true,tooltip_style=\"minecraft:test\"]");
        extras.put("dyed trimmed chestplate", "leather_chestplate[dyed_color=16711680,"
                + "trim={material:\"minecraft:gold\",pattern:\"minecraft:coast\"}]");
        extras.put("head", "player_head[profile={name:\"Notch\"}]");
        extras.put("firework star", "firework_star[firework_explosion={shape:\"star\",colors:[16711680],"
                + "has_trail:true}]");
        extras.put("custom data", "stick[custom_data={a:1b},custom_model_data={floats:[1.0f],strings:[\"x\"]}]");
        extras.put("adventure", "diamond_pickaxe[can_break={blocks:\"minecraft:stone\"},"
                + "can_place_on={blocks:\"#minecraft:logs\",state:{axis:\"y\"}}]");
        extras.put("book", "written_book[written_book_content={title:\"T\",author:\"A\",pages:[\"page one\"]}]");
        extras.put("lodestone", "compass[lodestone_tracker={target:{dimension:\"minecraft:overworld\","
                + "pos:[1,2,3]},tracked:false}]");
        extras.put("potion", "potion[potion_contents={potion:\"minecraft:strength\",custom_color:255,"
                + "custom_effects:[{id:\"minecraft:speed\",amplifier:1b,duration:100}]}]");
        extras.put("shield", "shield[base_color=\"red\",banner_patterns=[{pattern:\"minecraft:stripe_top\","
                + "color:\"white\"}]]");
        extras.put("shulker", "shulker_box[container=[{slot:0,item:{id:\"minecraft:diamond_sword\",count:1,"
                + "components:{\"minecraft:damage\":5}}}]]");
        extras.put("modifiers", "stick[attribute_modifiers=[{type:\"minecraft:attack_damage\",amount:5,"
                + "id:\"minecraft:test\",operation:\"add_value\",slot:\"mainhand\",display:{type:\"override\","
                + "value:\"Hi\"}}]]");
        extras.put("block entity", "chest[block_entity_data={id:\"minecraft:chest\",Items:[]}]");
        return extras;
    }

    /** A component map as item-argument SNBT: {@code [id=value,...]}. */
    private static String components(Map<?, ?> components) {
        StringBuilder out = new StringBuilder("[");
        for (Map.Entry<?, ?> entry : components.entrySet()) {
            if (out.length() > 1) {
                out.append(',');
            }
            out.append(entry.getKey()).append('=');
            snbt(entry.getValue(), out);
        }
        return out.append(']').toString();
    }

    private static void snbt(Object value, StringBuilder out) {
        switch (value) {
            case null -> out.append("{}");
            case String text -> quote(text, out);
            case Boolean bool -> out.append(bool);
            case Number number -> out.append(number);
            case List<?> list -> {
                out.append('[');
                for (int index = 0; index < list.size(); index++) {
                    if (index > 0) {
                        out.append(',');
                    }
                    snbt(list.get(index), out);
                }
                out.append(']');
            }
            case Map<?, ?> map -> {
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    quote(String.valueOf(entry.getKey()), out);
                    out.append(':');
                    snbt(entry.getValue(), out);
                }
                out.append('}');
            }
            default -> quote(value.toString(), out);
        }
    }

    private static void quote(String text, StringBuilder out) {
        out.append('"');
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            if (c == '"' || c == '\\') {
                out.append('\\');
            }
            out.append(c);
        }
        out.append('"');
    }
}
