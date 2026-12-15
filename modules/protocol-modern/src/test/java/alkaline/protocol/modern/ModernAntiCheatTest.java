package alkaline.protocol.modern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import alkaline.game.data.nbt.NbtCompound;
import alkaline.game.data.nbt.NbtString;
import alkaline.game.net.Connection;
import alkaline.game.net.PacketBuffer;
import alkaline.version.BlockTable;
import alkaline.version.PacketTable;
import alkaline.version.PacketTable.Direction;
import alkaline.version.VersionData;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Verifies 26.3/26.4 mechanics and protocol invariants enforced by modern anti-cheats (GrimAC, Polar, strict vanilla
 * {@code ServerGamePacketListenerImpl}): transaction/Ping FIFO ordering with inventory and tag mutations, duplicate
 * hotbar suppression, KeepSprint attack slowdown, movement physics/collision/scale/entity-push fixes, digging packet
 * ordering and rollback prediction, and item-use validation with {@code DATA_LIVING_ENTITY_FLAGS} sync.
 */
@Timeout(20)
class ModernAntiCheatTest {
    private static final VersionData V264 = VersionData.load("26.4");
    private static final PacketTable PACKETS_264 = V264.packets();
    private static final BlockTable BLOCKS_264 = V264.blocks();

    @Test
    void inventoryHeldSlotAndTagsApplyStrictlyBetweenPingsInArrivalOrder() throws Exception {
        int stoneBlock = V264.registries().get("block").id("stone");
        int appleItem = V264.registries().get("item").id("apple");

        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<List<String>> server = CompletableFuture.supplyAsync(() -> {
                try (Connection conn = Connection.wrap(listener.accept())) {
                    return serveTransactionOrder(conn, stoneBlock, appleItem);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });

            try (ModernSession session = ModernSession.connect(V264, "127.0.0.1", listener.getLocalPort(),
                    "localhost", "GrimCheck", null, null, ServerPolicy.ACCEPT_CODE_OF_CONDUCT,
                    ClientOptions.defaults(4))) {
                List<String> timeline = new ArrayList<>();
                boolean disconnected = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline && !disconnected) {
                    boolean[] sawEnd = {false};
                    session.drainEvents(event -> {
                        if (event instanceof ModernSession.HeldSlot hs) {
                            timeline.add("held:" + hs.slot() + ":invSlot=" + session.inventory().heldSlot()
                                    + ":pongs=" + session.pongs());
                        } else if (event instanceof ModernSession.InventoryChanged ic) {
                            ModernItemStack item = session.inventory().hotbar(4);
                            timeline.add("inv:" + ic.containerId() + ":hasApple=" + (item != null && item.item() == appleItem)
                                    + ":pongs=" + session.pongs());
                        } else if (event instanceof ModernSession.LivingFlags lf) {
                            int[] pickaxeTag = session.registries().tags("block").get("mineable/pickaxe");
                            timeline.add("living:" + lf.flags() + ":tagLen=" + (pickaxeTag == null ? 0 : pickaxeTag.length)
                                    + ":pongs=" + session.pongs());
                        } else if (event instanceof ModernSession.Disconnected) {
                            sawEnd[0] = true;
                        }
                    });
                    disconnected = sawEnd[0];
                    Thread.sleep(5);
                }
                assertTrue(disconnected);
                // Ping 100 was answered (pongs==1) BEFORE held/inventory/tag updates, and Ping 101 AFTER (pongs==2).
                assertEquals(List.of(
                        "held:4:invSlot=4:pongs=1",
                        "inv:0:hasApple=true:pongs=1",
                        "living:3:tagLen=1:pongs=1"
                ), timeline);
                assertEquals(2L, session.pongs());
            }
            assertEquals(List.of("pong 100", "pong 101"), server.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void duplicateHotbarSelectionIsSuppressedAndRidingNeverSendsPosition() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<List<String>> server = CompletableFuture.supplyAsync(() -> {
                try (Connection conn = Connection.wrap(listener.accept())) {
                    return serveHotbarAndRiding(conn);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });

            try (ModernSession session = ModernSession.connect(V264, "127.0.0.1", listener.getLocalPort(),
                    "localhost", "Rider", null, null, ServerPolicy.ACCEPT_CODE_OF_CONDUCT,
                    ClientOptions.defaults(4))) {
                boolean sent = false;
                boolean disconnected = false;
                ModernMovement movement = new ModernMovement(V264, session.registries(), session.world(),
                        session.entities());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline && !disconnected) {
                    boolean[] sawJoin = {false};
                    boolean[] sawEnd = {false};
                    session.drainEvents(event -> {
                        if (event instanceof ModernSession.JoinGame) {
                            sawJoin[0] = true;
                        } else if (event instanceof ModernSession.Disconnected) {
                            sawEnd[0] = true;
                        }
                    });
                    if (sawJoin[0] && !sent) {
                        sent = true;
                        // Initial slot is 0: selecting 0 must NOT send a duplicate SetCarriedItem(0).
                        session.selectHotbar(0);
                        session.selectHotbar(3);
                        session.selectHotbar(3); // duplicate suppressed
                        session.ensureCarriedItemSent(); // duplicate suppressed

                        // Riding tick: sends Input + MovePlayer.Rot + MoveVehicle, never MovePlayer.Pos.
                        ModernMovement.Input forward = new ModernMovement.Input(true, false, false, false, false, false, false);
                        movement.tickRiding(forward, 45.0F, 10.0F, null);
                        session.sendRidingMovement(movement, true, 10.0, 64.0, 20.0, 45.0F, 0.0F, true);
                        session.sendTickEnd();
                    }
                    disconnected = sawEnd[0];
                    Thread.sleep(5);
                }
            }
            assertEquals(List.of(
                    "carried 3",
                    "input 1",
                    "rot 45.0 10.0 false false",
                    "move_vehicle 10.0 64.0 20.0 45.0 0.0 true",
                    "tick_end"
            ), server.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void keepSprintAttackSlowdownAndNonAttackableGuard() {
        ModernCombat combat = new ModernCombat(V264);
        ModernAttributes attrs = new ModernAttributes();
        ServerRegistries registries = new ServerRegistries();
        registries.put("enchantment", List.of(
                new ServerRegistries.Entry("sharpness", null),
                new ServerRegistries.Entry("knockback", null)));
        ModernWorld world = flatStoneWorld();
        ModernEntities entities = new ModernEntities(V264.entities(),
                V264.registries().get("entity_type").id("player"));
        ModernMovement movement = new ModernMovement(V264, registries, world, entities);

        int playerType = V264.registries().get("entity_type").id("player");
        int zombieType = V264.registries().get("entity_type").id("zombie");
        int boatType = V264.registries().get("entity_type").id("oak_boat");
        int itemType = V264.registries().get("entity_type").id("item");
        int xpType = V264.registries().get("entity_type").id("experience_orb");
        entities.add(9, UUID.randomUUID(), playerType, 0.5, 65.0, 2.5, 0, 0, 0);
        entities.add(10, UUID.randomUUID(), zombieType, 0.5, 65.0, 4.5, 0, 0, 0);
        entities.add(13, UUID.randomUUID(), boatType, 2.5, 65.0, 2.5, 0, 0, 0);
        entities.add(11, UUID.randomUUID(), itemType, 0.5, 65.0, 2.0, 0, 0, 0);
        entities.add(12, UUID.randomUUID(), xpType, 0.5, 65.0, 2.0, 0, 0, 0);
        ModernEntities.Entity opponent = entities.get(9);
        ModernEntities.Entity zombie = entities.get(10);
        ModernEntities.Entity boat = entities.get(13);

        // Non-attackable entities & self are rejected (prevents invalid_entity_attacked disconnect).
        assertTrue(ModernCombat.canAttack(opponent, 1));
        assertTrue(ModernCombat.canAttack(zombie, 1));
        assertFalse(ModernCombat.canAttack(zombie, 10));
        assertFalse(ModernCombat.canAttack(entities.get(11), 1));
        assertFalse(ModernCombat.canAttack(entities.get(12), 1));

        // Sprint forward until sprinting with horizontal velocity
        movement.teleport(new ModernSession.Teleport(1, 0.5, 65.0, 0.5, 0, 0, 0, 0, 0, 0));
        ModernMovement.Input sprintForward = new ModernMovement.Input(true, false, false, false, false, false, true);
        for (int i = 0; i < 6; i++) {
            movement.tick(sprintForward, 0f, 0f);
            combat.tick(new ModernInventory(), attrs, movement);
        }
        assertTrue(movement.sprinting());
        double preZ = movement.motionZ();
        assertTrue(preZ > 0.05);

        // Ordinary mob (Entity.hurtClient == false) does NOT trigger client slowdown in 26.3/26.4
        assertFalse(combat.shouldApplyAttackSlowdown(null, zombie, attrs, movement, registries));
        // Vehicle (VehicleEntity.hurtClient == true) and remote player (RemotePlayer.hurtClient == true) DO slow down
        assertTrue(combat.shouldApplyAttackSlowdown(null, boat, attrs, movement, registries));
        assertTrue(combat.shouldApplyAttackSlowdown(null, opponent, attrs, movement, registries));
        movement.applyAttackSlowdown();
        assertFalse(movement.sprinting());
        assertEquals(preZ * 0.6, movement.motionZ(), 1e-9);

        // Weak charge sprint hit with no knockback does NOT trigger slowdown
        combat.resetOnlyAttackStrengthTicker();
        for (int i = 0; i < 2; i++) {
            movement.tick(sprintForward, 0f, 0f);
        }
        assertTrue(movement.sprinting());
        assertFalse(combat.shouldApplyAttackSlowdown(null, opponent, attrs, movement, registries));

        // Knockback I sword triggers slowdown on remote player even when not sprinting and at weak charge
        int swordId = V264.registries().get("item").id("diamond_sword");
        ModernItemStack kbSword = new ModernItemStack(swordId, 1,
                new ModernItemStack.Patch(Map.of("enchantments", Map.of(1, 1)), Set.of()));
        movement.applyAttackSlowdown(); // ensure not sprinting
        assertFalse(movement.sprinting());
        assertTrue(combat.shouldApplyAttackSlowdown(kbSword, opponent, attrs, movement, registries));
    }

    @Test
    void movementJumpInShallowMidAirWaterScaleEntityCollisionsAndPush() {
        ServerRegistries registries = new ServerRegistries();
        int wallBlock = V264.registries().get("block").id("cobblestone_wall");
        registries.putTags("block", Map.of("walls", new int[]{wallBlock}));
        ModernWorld world = flatStoneWorld();
        ModernEntities entities = new ModernEntities(V264.entities(),
                V264.registries().get("entity_type").id("player"));
        ModernMovement movement = new ModernMovement(V264, registries, world, entities);
        movement.setSelfEntityId(1);

        // 1. Mid-air shallow water jump: must swim up (+0.04), NEVER trigger ground jump (+0.42).
        int waterBlock = V264.registries().get("block").id("water");
        int shallowWater = BLOCKS_264.state(waterBlock, 7); // level=7 flowing shallow water
        world.setState(5, 66, 5, shallowWater);
        movement.teleport(new ModernSession.Teleport(1, 5.5, 66.05, 5.5, 0, -0.05, 0, 0, 0, 0));
        // Prime firstTick=false without landing
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        movement.teleport(new ModernSession.Teleport(2, 5.5, 66.05, 5.5, 0, -0.05, 0, 0, 0, 0));
        movement.tick(new ModernMovement.Input(false, false, false, false, true, false, false), 0f, 0f);
        assertFalse(movement.onGround());
        assertTrue(movement.motionY() < 0.25, "mid-air shallow water must not trigger jumpFromGround: " + movement.motionY());

        // 2. SCALE attribute scales eyeY and bounding box
        movement.attributes().apply(List.of(new ModernAttributes.Snapshot(ModernAttributes.SCALE, 0.5, List.of())));
        movement.teleport(new ModernSession.Teleport(3, 0.5, 65.0, 0.5, 0, 0, 0, 0, 0, 0));
        assertEquals(65.0 + 1.62F * 0.5F, movement.eyeY(), 1e-5);
        movement.attributes().reset();

        // 3a. Solid boat collision (height 0.5625 <= step_height 0.6): player steps onto the boat's deck
        int boatType = V264.registries().get("entity_type").id("oak_boat");
        entities.add(20, UUID.randomUUID(), boatType, 0.5, 65.0, 2.0, 0, 0, 0);
        movement.teleport(new ModernSession.Teleport(4, 0.5, 65.0, 0.5, 0, 0, 0, 0, 0, 0));
        ModernMovement.Input forward = new ModernMovement.Input(true, false, false, false, false, false, false);
        for (int i = 0; i < 12; i++) {
            movement.tick(forward, 0f, 0f);
        }
        assertEquals(65.5625, movement.y(), 1e-4, "expected player to step onto boat deck");
        assertTrue(movement.onGround());

        // 3b. Solid shulker collision (height 1.0 > step_height 0.6): blocks horizontal movement
        entities.clear();
        int shulkerType = V264.registries().get("entity_type").id("shulker");
        entities.add(20, UUID.randomUUID(), shulkerType, 0.5, 65.0, 2.0, 0, 0, 0);
        movement.teleport(new ModernSession.Teleport(4, 0.5, 65.0, 0.5, 0, 0, 0, 0, 0, 0));
        for (int i = 0; i < 15; i++) {
            movement.tick(forward, 0f, 0f);
        }
        // Shulker width is 1.0 -> minZ = 1.5; player half width 0.3 -> max z <= 1.2
        assertTrue(movement.z() <= 1.21, "expected shulker collision to block player, z=" + movement.z());
        assertTrue(movement.horizontalCollision());

        // 4. Pushable zombie repels overlapping player; armor stand does not
        entities.clear();
        int zombieType = V264.registries().get("entity_type").id("zombie");
        int standType = V264.registries().get("entity_type").id("armor_stand");
        entities.add(21, UUID.randomUUID(), standType, 0.7, 65.0, 0.5, 0, 0, 0);
        movement.teleport(new ModernSession.Teleport(5, 0.5, 65.0, 0.5, 0, 0, 0, 0, 0, 0));
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        assertEquals(0.0, movement.motionX(), 1e-9);

        entities.clear();
        entities.add(22, UUID.randomUUID(), zombieType, 0.7, 65.0, 0.5, 0, 0, 0);
        movement.teleport(new ModernSession.Teleport(6, 0.5, 65.0, 0.5, 0, 0, 0, 0, 0, 0));
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        // Zombie is at +X from player -> player pushed toward -X
        assertTrue(movement.motionX() < -0.01, "expected zombie push toward -X, motionX=" + movement.motionX());

        // Push filter (e.g., scoreboard NEVER collision rule) suppresses entity push
        movement.setEntityPushFilter(e -> false);
        movement.teleport(new ModernSession.Teleport(7, 0.5, 65.0, 0.5, 0, 0, 0, 0, 0, 0));
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        assertEquals(0.0, movement.motionX(), 1e-9);
    }

    @Test
    void diggingAbortUsesDownDirectionChecksCompletionBeforeFaceChangeAndRollsBackPrediction() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<List<String>> server = CompletableFuture.supplyAsync(() -> {
                try (Connection conn = Connection.wrap(listener.accept())) {
                    return serveDigging(conn);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });

            try (ModernSession session = ModernSession.connect(V264, "127.0.0.1", listener.getLocalPort(),
                    "localhost", "Digger", null, null, ServerPolicy.ACCEPT_CODE_OF_CONDUCT,
                    ClientOptions.defaults(4))) {
                boolean ready = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < deadline && !ready) {
                    boolean[] joined = {false};
                    session.drainEvents(e -> {
                        if (e instanceof ModernSession.JoinGame) {
                            joined[0] = true;
                        }
                    });
                    ready = joined[0];
                    Thread.sleep(5);
                }
                assertTrue(ready);

                ModernWorld world = session.world();
                world.put(new ChunkColumn(0, 0, -4, 24));
                int stone = BLOCKS_264.defaultState(V264.registries().get("block").id("stone"));
                int dirt = BLOCKS_264.defaultState(V264.registries().get("block").id("dirt"));
                world.setState(0, 64, 2, stone);
                world.setState(1, 64, 2, dirt);

                ModernMovement movement = new ModernMovement(V264, session.registries(), world);
                movement.teleport(new ModernSession.Teleport(1, 0.5, 65.0, 0.5, 0, 0, 0, 0, 0, 0));
                movement.border().setSize(10.0); // [-5, 5]
                ModernDigging digging = new ModernDigging(V264, session.registries());

                // Out-of-range block (> 4.5) and outside-border block send NO packets
                world.setState(8, 64, 0, stone);
                assertFalse(digging.startDestroyBlock(session, world, session.inventory(), movement.attributes(),
                        movement, 8, 64, 0, ModernPicker.WEST, 0));

                // Start digging stone on EAST face, then abort -> ABORT must send Direction.DOWN (0)!
                assertTrue(digging.startDestroyBlock(session, world, session.inventory(), movement.attributes(),
                        movement, 0, 64, 2, ModernPicker.EAST, 0));
                digging.stopDestroyBlock(session);

                // Instant creative break predicts air locally, then rolls back on ack if server sent no BlockUpdate
                assertTrue(digging.startDestroyBlock(session, world, session.inventory(), movement.attributes(),
                        movement, 1, 64, 2, ModernPicker.UP, 1));
                assertEquals(0, world.state(1, 64, 2)); // predicted broken
                digging.acknowledged(2, world);
                assertEquals(dirt, world.state(1, 64, 2)); // rolled back to server truth!

                // Instant break confirmed by server BlockUpdate stays air after ack
                assertTrue(digging.startDestroyBlock(session, world, session.inventory(), movement.attributes(),
                        movement, 1, 64, 2, ModernPicker.UP, 1));
                assertEquals(0, world.state(1, 64, 2));
                digging.onServerBlockUpdate(1, 64, 2, 0);
                digging.acknowledged(3, world);
                assertEquals(0, world.state(1, 64, 2));

                session.sendTickEnd();
            }
            assertEquals(List.of(
                    "action 0 0,64,2 dir=5 seq=1",
                    "action 2 0,64,2 dir=0 seq=0",
                    "action 0 1,64,2 dir=1 seq=2",
                    "action 0 1,64,2 dir=1 seq=3",
                    "tick_end"
            ), server.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void itemUseValidationAndLivingFlagsPreventNoSlowDesync() {
        ModernCombat combat = new ModernCombat(V264);
        ModernCooldowns cooldowns = new ModernCooldowns();
        ModernInventory inv = new ModernInventory();
        ModernAttributes attrs = new ModernAttributes();
        ModernMovement movement = new ModernMovement(V264, new ServerRegistries(), flatStoneWorld());

        int appleId = V264.registries().get("item").id("apple");
        int gappleId = V264.registries().get("item").id("golden_apple");
        int bowId = V264.registries().get("item").id("bow");
        int arrowId = V264.registries().get("item").id("arrow");
        int crossbowId = V264.registries().get("item").id("crossbow");
        int shieldId = V264.registries().get("item").id("shield");

        ModernItemStack apple = new ModernItemStack(appleId, 1, ModernItemStack.Patch.EMPTY);
        ModernItemStack gapple = new ModernItemStack(gappleId, 1, ModernItemStack.Patch.EMPTY);
        ModernItemStack bow = new ModernItemStack(bowId, 1, ModernItemStack.Patch.EMPTY);
        ModernItemStack arrow = new ModernItemStack(arrowId, 1, ModernItemStack.Patch.EMPTY);
        ModernItemStack chargedXbow = new ModernItemStack(crossbowId, 1,
                new ModernItemStack.Patch(Map.of("charged_projectiles", List.of(List.of(arrowId, 1))), Set.of()));
        ModernItemStack shield = new ModernItemStack(shieldId, 1, ModernItemStack.Patch.EMPTY);

        // Full hunger apple refused in survival; golden apple allowed; hungry apple allowed
        assertFalse(combat.startUsingItem(ModernSession.HAND_MAIN, apple, cooldowns, inv, 20, false, false, null));
        assertTrue(combat.startUsingItem(ModernSession.HAND_MAIN, gapple, cooldowns, inv, 20, false, false, null));
        combat.stopUsingItem();
        assertTrue(combat.startUsingItem(ModernSession.HAND_MAIN, apple, cooldowns, inv, 19, false, false, null));
        inv.setInventorySlot(0, apple);
        // Must NOT auto-stop client-side at 32 ticks (waits for server EntityEvent(9) or LivingFlags)
        for (int i = 0; i < 40; i++) {
            combat.tick(inv, attrs, movement);
        }
        assertTrue(combat.isUsingItem());

        // Server clears DATA_LIVING_ENTITY_FLAGS -> stops immediately
        combat.syncLivingFlags(0, inv, movement);
        assertFalse(combat.isUsingItem());

        // Bow without arrows fails in survival, succeeds once arrow is in inventory
        assertFalse(combat.startUsingItem(ModernSession.HAND_MAIN, bow, cooldowns, inv, 20, false, false, null));
        inv.setInventorySlot(9, arrow);
        assertTrue(combat.startUsingItem(ModernSession.HAND_MAIN, bow, cooldowns, inv, 20, false, false, null));
        combat.stopUsingItem();

        // Charged crossbow shoots instantly, never enters continuous use
        assertFalse(combat.startUsingItem(ModernSession.HAND_MAIN, chargedXbow, cooldowns, inv, 20, false, false, null));

        // Server sets DATA_LIVING_ENTITY_FLAGS (using + offhand = 3) -> syncs offhand shield use
        inv.setInventorySlot(40, shield);
        combat.syncLivingFlags(3, inv, movement);
        assertTrue(combat.isUsingItem());
        assertEquals(ModernSession.HAND_OFF, combat.useHand());

        // Switching hotbar slot keeps offhand shield active, but cancels main-hand use even with identical item
        inv.setHeldSlot(1);
        combat.tick(inv, attrs, movement);
        assertTrue(combat.isUsingItem());
        combat.stopUsingItem();

        inv.setInventorySlot(0, gapple);
        inv.setInventorySlot(1, gapple);
        inv.setHeldSlot(0);
        assertTrue(combat.startUsingItem(ModernSession.HAND_MAIN, gapple, cooldowns, inv, 20, false, false, null));
        combat.tick(inv, attrs, movement);
        assertTrue(combat.isUsingItem());
        inv.setHeldSlot(1);
        combat.tick(inv, attrs, movement);
        assertFalse(combat.isUsingItem());

        // Spear carries piercing_weapon component
        int spearId = V264.registries().get("item").id("netherite_spear");
        assertTrue(spearId >= 0);
        ModernItemStack spear = new ModernItemStack(spearId, 1, ModernItemStack.Patch.EMPTY);
        assertTrue(combat.isPiercingWeapon(spear));
    }

    @Test
    void elytraFireworkBoostAndTridentRiptideMatchVanilla264Physics() throws Exception {
        ModernWorld world = flatStoneWorld();
        ModernEntities entities = new ModernEntities(V264.entities(), V264.registries().get("entity_type").id("player"));
        ServerRegistries registries = new ServerRegistries();
        ModernMovement movement = new ModernMovement(V264, registries, world, entities);
        movement.setSelfEntityId(7);

        // 1. Elytra + attached FireworkRocketEntity boosts deltaMovement after LocalPlayer.tick
        int fireworkType = V264.registries().get("entity_type").id("firework_rocket");
        entities.add(99, UUID.randomUUID(), fireworkType, 8.5, 90.0, 8.5, 0, 0, 0);
        // Decode index 9 DATA_ATTACHED_TO_TARGET (serializer 19 = OPTIONAL_UNSIGNED_INT; value = entityId + 1 = 8)
        ItemCodec itemCodec = new ItemCodec(V264);
        ModernEffects effects = new ModernEffects(V264, itemCodec);
        PacketBuffer fwData = new PacketBuffer().writeVarInt(99).writeByte(9).writeVarInt(19).writeVarInt(8).writeByte(0xFF);
        ModernEntities.Data decoded = ModernEntities.readData(fwData, itemCodec, effects);
        decoded.applyTo(entities);
        assertEquals(7, entities.get(99).attachedEntityId());

        movement.equipment(true, false);
        movement.teleport(new ModernSession.Teleport(1, 8.5, 90.0, 8.5, 0, 0, 0, 0, 0, 0));
        movement.sharedFlags(0x80); // fallFlying = true
        // Tick 1 (facing +Z: yaw=0, pitch=0 -> look = (0, 0, 1)):
        // During tick 1 travel runs unboosted (tiny glide lift ~0.002), then firework boosts motionZ by ~0.85
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        assertTrue(movement.z() < 8.55, "tick 1 should travel unboosted, z=" + movement.z());
        assertTrue(movement.motionZ() > 0.8, "expected firework boost after tick 1, motionZ=" + movement.motionZ());
        // Tick 2 moves forward with the boosted velocity
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        assertTrue(movement.z() > 9.2, "expected forward glide distance on tick 2, z=" + movement.z());
        // Remove firework -> no further boost
        entities.remove(99);
        double speedAfterRemove = movement.motionZ();
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        assertTrue(movement.motionZ() < speedAfterRemove);

        // 2. Trident Riptide III launch + ground lift + SPIN_ATTACK pose + mob collision rebound
        movement.reset(false);
        movement.setSelfEntityId(7);
        movement.teleport(new ModernSession.Teleport(2, 8.5, 65.0, 8.5, 0, 0, 0, 0, 0, 0));
        // Settle onto ground at y=65 (tick 1 applies gravity, tick 2 lands on the floor)
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        assertTrue(movement.onGround());

        // Launch Riptide III facing +Z (yaw=0, pitch=0) -> strength = 3.0 * (1 + 3) / 4 = 3.0, lift y by ~1.2
        movement.startRiptide(3);
        assertEquals(66.2, movement.y(), 0.01);
        assertFalse(movement.onGround());
        assertEquals(3.0, movement.motionZ(), 1e-4);
        assertEquals(20, movement.autoSpinAttackTicks());

        // Server sends DATA_LIVING_ENTITY_FLAGS bit 2 -> Pose.SPIN_ATTACK (0.6 tall, 0.4 eye height)
        movement.livingFlags(4);
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        assertEquals(ModernMovement.Pose.SPIN_ATTACK, movement.pose());
        assertEquals(0.4, movement.eyeY() - movement.y(), 1e-5);
        assertEquals(19, movement.autoSpinAttackTicks());

        // Living entity directly in riptide path triggers checkAutoSpinAttack (-0.2x rebound and ends spin)
        int zombieType = V264.registries().get("entity_type").id("zombie");
        entities.add(77, UUID.randomUUID(), zombieType, movement.x(), movement.y(), movement.z() + 1.0, 0, 0, 0);
        double preHitZ = movement.motionZ();
        assertTrue(preHitZ > 1.0);
        movement.tick(ModernMovement.Input.NONE, 0f, 0f);
        assertEquals(0, movement.autoSpinAttackTicks());
        assertTrue(movement.motionZ() < 0.0, "expected -0.2x rebound on mob hit, motionZ=" + movement.motionZ());

        // 3. Server clearing sprint via SetEntityData(bit 3=0) + UpdateAttributes([]) lets next tick re-add sprinting
        movement.reset(false);
        movement.setSelfEntityId(7);
        movement.teleport(new ModernSession.Teleport(3, 8.5, 65.0, 8.5, 0, 0, 0, 0, 0, 0));
        ModernMovement.Input sprintForward = new ModernMovement.Input(true, false, false, false, false, false, true);
        movement.tick(sprintForward, 0f, 0f);
        assertTrue(movement.sprinting());
        assertEquals(0.13, movement.attributes().value(ModernAttributes.MOVEMENT_SPEED), 1e-5);
        // Simulate server causeExtraKnockback / spear hit clearing bit 3 + sending UpdateAttributes without sprinting
        movement.sharedFlags(0);
        movement.attributes().apply(List.of(new ModernAttributes.Snapshot(ModernAttributes.MOVEMENT_SPEED, 0.1F, List.of())));
        assertFalse(movement.sprinting());
        // Next tick with sprint+forward held re-enables sprinting and restores 0.13 movement speed
        movement.tick(sprintForward, 0f, 0f);
        assertTrue(movement.sprinting());
        assertEquals(0.13, movement.attributes().value(ModernAttributes.MOVEMENT_SPEED), 1e-5);
    }

    // ---- helpers --------------------------------------------------------------------------------------------

    private static ModernWorld flatStoneWorld() {
        ModernWorld world = new ModernWorld(-4, 24, BLOCKS_264);
        ChunkColumn col = new ChunkColumn(0, 0, -4, 24);
        int stone = BLOCKS_264.defaultState(V264.registries().get("block").id("stone"));
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                col.setState(x, 64, z, stone);
            }
        }
        world.put(col);
        return world;
    }

    private static void handshakeAndLogin264(Connection conn) throws IOException {
        expect(conn, "handshake", "intention");
        String user = expect(conn, "login", "hello").readString();
        send(conn, "login", "login_finished", new PacketBuffer()
                .writeUuid(UUID.randomUUID()).writeString(user).writeVarInt(0)
                .writeUuid(UUID.randomUUID()).writeByte(0));
        expect(conn, "login", "login_acknowledged");
        expect(conn, "configuration", "custom_payload");
        expect(conn, "configuration", "client_information");
        NbtCompound overworld = new NbtCompound();
        overworld.putInt("min_y", -64);
        overworld.putInt("height", 384);
        send(conn, "configuration", "registry_data", new PacketBuffer().writeString("minecraft:dimension_type")
                .writeVarInt(1).writeString("minecraft:overworld").writeBoolean(true).writeUnnamedNbt(overworld));
        send(conn, "configuration", "registry_data", new PacketBuffer().writeString("minecraft:worldgen/biome")
                .writeVarInt(1).writeString("minecraft:plains").writeBoolean(false));
        send(conn, "configuration", "finish_configuration", null);
        expect(conn, "configuration", "finish_configuration");

        PacketBuffer login = new PacketBuffer().writeInt(7).writeBoolean(false)
                .writeVarInt(1).writeString("minecraft:overworld")
                .writeVarInt(20).writeVarInt(8).writeVarInt(6)
                .writeBoolean(false).writeBoolean(true).writeBoolean(false)
                .writeVarInt(0).writeString("minecraft:overworld")
                .writeVarInt(0).writeVarInt(0).writeBoolean(false).writeBoolean(false)
                .writeVarInt(0).writeVarInt(63)
                .writeBoolean(false).writeBoolean(false);
        send(conn, "play", "login", login);
    }

    private static List<String> serveTransactionOrder(Connection conn, int stoneBlock, int appleItem) throws IOException {
        handshakeAndLogin264(conn);
        send(conn, "play", "ping", new PacketBuffer().writeInt(100));
        send(conn, "play", "set_held_slot", new PacketBuffer().writeVarInt(4));
        // Set player inventory slot 4 (hotbar 4) to 1 apple with empty patch (0 added, 0 removed)
        send(conn, "play", "set_player_inventory", new PacketBuffer()
                .writeVarInt(4).writeVarInt(1).writeVarInt(appleItem).writeVarInt(0).writeVarInt(0));
        // Update block tag mineable/pickaxe = [stoneBlock]
        send(conn, "play", "update_tags", new PacketBuffer()
                .writeVarInt(1).writeString("minecraft:block")
                .writeVarInt(1).writeString("minecraft:mineable/pickaxe")
                .writeVarInt(1).writeVarInt(stoneBlock));
        // Local player DATA_LIVING_ENTITY_FLAGS index 8, serializer DATA_BYTE (0), value 3 (using + offhand)
        send(conn, "play", "set_entity_data", new PacketBuffer()
                .writeVarInt(7).writeByte(8).writeVarInt(0).writeByte(3).writeByte(0xFF));
        send(conn, "play", "ping", new PacketBuffer().writeInt(101));

        List<String> log = new ArrayList<>();
        while (log.size() < 2) {
            PacketBuffer p = conn.read();
            int id = p.readVarInt();
            if (id == PACKETS_264.require("play", Direction.SERVERBOUND, "pong")) {
                log.add("pong " + p.readInt());
            }
        }
        send(conn, "play", "disconnect", new PacketBuffer().writeUnnamedNbt(new NbtString("done")));
        return log;
    }

    private static List<String> serveHotbarAndRiding(Connection conn) throws IOException {
        handshakeAndLogin264(conn);
        List<String> log = new ArrayList<>();
        int carriedId = PACKETS_264.require("play", Direction.SERVERBOUND, "set_carried_item");
        int inputId = PACKETS_264.require("play", Direction.SERVERBOUND, "player_input");
        int rotId = PACKETS_264.require("play", Direction.SERVERBOUND, "move_player_rot");
        int posId = PACKETS_264.require("play", Direction.SERVERBOUND, "move_player_pos");
        int posRotId = PACKETS_264.require("play", Direction.SERVERBOUND, "move_player_pos_rot");
        int vehicleId = PACKETS_264.id("play", Direction.SERVERBOUND, "move_vehicle");
        int tickEndId = PACKETS_264.require("play", Direction.SERVERBOUND, "client_tick_end");
        while (true) {
            PacketBuffer p = conn.read();
            int id = p.readVarInt();
            if (id == carriedId) {
                log.add("carried " + p.readShort());
            } else if (id == inputId) {
                log.add("input " + p.readUnsignedByte());
            } else if (id == rotId) {
                float y = p.readFloat();
                float pt = p.readFloat();
                int flags = p.readUnsignedByte();
                log.add("rot " + y + " " + pt + " " + ((flags & 1) != 0) + " " + ((flags & 2) != 0));
            } else if (id == posId || id == posRotId) {
                log.add("UNEXPECTED_POS");
            } else if (id == vehicleId && vehicleId >= 0) {
                log.add("move_vehicle " + p.readDouble() + " " + p.readDouble() + " " + p.readDouble()
                        + " " + p.readFloat() + " " + p.readFloat() + " " + p.readBoolean());
            } else if (id == tickEndId) {
                log.add("tick_end");
                break;
            }
        }
        send(conn, "play", "disconnect", new PacketBuffer().writeUnnamedNbt(new NbtString("done")));
        return log;
    }

    private static List<String> serveDigging(Connection conn) throws IOException {
        handshakeAndLogin264(conn);
        List<String> log = new ArrayList<>();
        int actionId = PACKETS_264.require("play", Direction.SERVERBOUND, "player_action");
        int tickEndId = PACKETS_264.require("play", Direction.SERVERBOUND, "client_tick_end");
        while (true) {
            PacketBuffer p = conn.read();
            int id = p.readVarInt();
            if (id == actionId) {
                int act = p.readVarInt();
                long pos = p.readLong();
                int dir = p.readUnsignedByte();
                int seq = p.readVarInt();
                log.add("action " + act + " " + ModernSession.blockX(pos) + "," + ModernSession.blockY(pos) + ","
                        + ModernSession.blockZ(pos) + " dir=" + dir + " seq=" + seq);
            } else if (id == tickEndId) {
                log.add("tick_end");
                break;
            }
        }
        send(conn, "play", "disconnect", new PacketBuffer().writeUnnamedNbt(new NbtString("done")));
        return log;
    }

    private static void send(Connection conn, String state, String name, PacketBuffer body) throws IOException {
        conn.send(PACKETS_264.require(state, Direction.CLIENTBOUND, name), body);
    }

    private static PacketBuffer expect(Connection conn, String state, String name) throws IOException {
        PacketBuffer packet = conn.read();
        int id = packet.readVarInt();
        int expected = PACKETS_264.require(state, Direction.SERVERBOUND, name);
        assertEquals(expected, id, "expected " + state + "/" + name);
        return packet;
    }
}
