/*
 * Copyright (c) 2021-2026 Team Galacticraft
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package dev.galacticraft.dynamicdimensions.impl.gametest.client;

import dev.galacticraft.dynamicdimensions.api.DynamicDimensionRegistry;
import dev.galacticraft.dynamicdimensions.api.PlayerRemover;
import dev.galacticraft.dynamicdimensions.api.event.DynamicDimensionLoadCallback;
import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.command.DynamicDimensionsCommands;
import dev.galacticraft.dynamicdimensions.impl.gametest.TestHooks;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerConnection;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerConnection;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.ApiStatus;

import java.util.List;

/**
 * Client GameTests, played like a player would:
 * <ol>
 *     <li>singleplayer: create a dimension while connected, enter it (screenshot), delete it with the player inside,
 *     land back in the overworld still connected (screenshot);</li>
 *     <li>singleplayer restart: a {@link DynamicDimensionLoadCallback} (the consumer API) re-creates the dimension on
 *     every start; the player logs out inside it, the world is re-opened and the player is back inside with the
 *     blocks intact (screenshot); without the callback the player falls back to the overworld;</li>
 *     <li>dedicated server (real network connection, so sync payloads go through their codecs): a dimension created
 *     before the client joins arrives through configuration-phase registry sync, one created while connected arrives
 *     through the create payload; both are entered and deleted. Then, over the same real connection:
 *     <ul>
 *         <li>a dimension is removed from the middle of the registry and, in the same server task, the player is sent
 *         into a dimension registered after it (whose raw id the removal shifts);</li>
 *         <li>a listener of the added event creates another dimension (nested creation);</li>
 *         <li>dimensions are created and removed while a player is still in the configuration phase, after the
 *         registry sync it received there;</li>
 *         <li>a player rejoins the server while the dimension they logged out in is removed during their
 *         configuration phase, and is spawned in the overworld.</li>
 *     </ul></li>
 * </ol>
 * After every step the client's dimension-type registry must match the server's id-for-id.
 */
@ApiStatus.Internal
public final class DynamicDimensionsClientGametest implements FabricClientGameTest {
    private static final Block[] PALETTE = {Blocks.GOLD_BLOCK, Blocks.DIAMOND_BLOCK, Blocks.EMERALD_BLOCK, Blocks.LAPIS_BLOCK, Blocks.REDSTONE_BLOCK};
    /** Flat generator: grass top at y=-61, so the player stands at y=-60. */
    private static final int FLOOR_Y = -60;
    private static final BlockPos MARKER = new BlockPos(0, FLOOR_Y, 3);
    private static final Identifier RESTART_ID = id("client_restart");

    /** Whether the test's load callback re-creates {@link #RESTART_ID} when a server starts. */
    private static volatile boolean loadRestartDimension = false;

    @Override
    public void runTest(ClientGameTestContext context) {
        DynamicDimensionLoadCallback.register((server, loader) -> {
            if (loadRestartDimension) {
                loader.loadDynamicDimension(RESTART_ID, flatGenerator(server), DynamicDimensionsCommands.copyOverworldType(server.registryAccess()));
            }
        });

        singleplayer(context);
        singleplayerRestart(context);
        dedicatedServer(context);
    }

    private static void singleplayer(ClientGameTestContext context) {
        try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(true).create()) {
            waitInOverworld(context, world.getConnection());
            Identifier id = id("client_sp");
            check(!clientKnows(context, id), "client should not know " + id + " yet");

            createOnServer(world.getServer(), id);
            waitClientKnows(context, id);
            assertRegistriesMatch(context, world.getServer(), "singleplayer after create");

            buildAndEnter(context, world.getServer(), world.getConnection(), id);
            context.takeScreenshot("dynamicdimensions-singleplayer-inside-dimension");

            deleteAndCheckEvacuated(context, world.getServer(), world.getConnection(), id, "singleplayer");
            context.takeScreenshot("dynamicdimensions-singleplayer-back-in-overworld");
        }
    }

    private static void singleplayerRestart(ClientGameTestContext context) {
        loadRestartDimension = true;
        TestWorldSave save;
        try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(true).create()) {
            save = world.getWorldSave();
            waitInOverworld(context, world.getConnection());
            // Loaded by the callback during startup, before the player joined: known from the join-time registry sync.
            check(world.getServer().computeOnServer(s -> s.getLevel(key(RESTART_ID)) != null), "load callback should create " + RESTART_ID + " on start");
            waitClientKnows(context, RESTART_ID);
            assertRegistriesMatch(context, world.getServer(), "restart, first start");
            buildAndEnter(context, world.getServer(), world.getConnection(), RESTART_ID);
            // leave the world with the player inside the dynamic dimension
        }

        try (TestSingleplayerContext world = save.open()) {
            context.waitFor(client -> client.player != null && client.level != null && client.gui.screen() == null);
            context.waitFor(client -> client.level.dimension() == key(RESTART_ID));
            world.getConnection().waitForChunksRender();
            context.runOnClient(client -> {
                check(client.level.getBlockState(MARKER).is(Blocks.GLOWSTONE), "blocks placed before the restart should still be there");
                check(client.level.getBlockState(new BlockPos(0, FLOOR_Y + 2, 6)).is(PALETTE[2]), "wall placed before the restart should still be there");
            });
            assertRegistriesMatch(context, world.getServer(), "restart, second start");
            context.takeScreenshot("dynamicdimensions-restart-rejoined-inside-dimension");
            // leave again with the player inside, then restart without the consumer re-creating the dimension
        } finally {
            loadRestartDimension = false;
        }

        try (TestSingleplayerContext world = save.open()) {
            waitInOverworld(context, world.getConnection());
            check(!clientKnows(context, RESTART_ID), "without the load callback " + RESTART_ID + " should not exist");
            check(world.getServer().computeOnServer(s -> s.getPlayerList().getPlayers().getFirst().level().dimension() == Level.OVERWORLD),
                    "player saved in a dimension that no longer exists should be placed in the overworld");
            context.takeScreenshot("dynamicdimensions-restart-without-callback-overworld");
        }
    }

    private static void dedicatedServer(ClientGameTestContext context) {
        try (TestDedicatedServerContext server = context.worldBuilder().setUseConsistentSettings(true).createServer()) {
            Identifier early = id("client_ds_early");
            createOnServer(server, early);
            server.waitFor(s -> s.getLevel(key(early)) != null);

            try (TestDedicatedServerConnection connection = server.connect()) {
                waitInOverworld(context, connection);
                // created before joining: must arrive with the configuration-phase registry sync, not a payload
                check(clientKnows(context, early) && context.computeOnClient(client -> client.getConnection().levels().contains(key(early))),
                        "client joining after creation should know " + early);
                assertRegistriesMatch(context, server, "dedicated after join");

                Identifier live = id("client_ds");
                createOnServer(server, live);
                waitClientKnows(context, live);
                assertRegistriesMatch(context, server, "dedicated after create");
                buildAndEnter(context, server, connection, live);
                context.takeScreenshot("dynamicdimensions-dedicated-inside-dimension");
                deleteAndCheckEvacuated(context, server, connection, live, "dedicated");
                context.takeScreenshot("dynamicdimensions-dedicated-back-in-overworld");

                // the early dimension now sits after a removed id; it must still resolve and render
                buildAndEnter(context, server, connection, early);
                deleteAndCheckEvacuated(context, server, connection, early, "dedicated early");

                middleRemovalThenTeleport(context, server, connection);
                nestedCreation(context, server, connection);
            }

            changesDuringConfiguration(context, server);
            spawnLevelRemovedDuringConfiguration(context, server);
        }
    }

    /**
     * Removing b out of [a, b, c] shifts c's raw id down by one. The removal and the respawn packet that sends the
     * player into c (which names c's dimension type by raw id) leave the server in the same task, so the client must
     * have applied the removal before it decodes the respawn packet.
     */
    private static void middleRemovalThenTeleport(ClientGameTestContext context, TestDedicatedServerContext server, TestServerConnection connection) {
        Identifier a = id("client_ds_a"), b = id("client_ds_b"), c = id("client_ds_c");
        for (Identifier id : List.of(a, b, c)) createOnServer(server, id);
        for (Identifier id : List.of(a, b, c)) waitClientKnows(context, id);
        assertRegistriesMatch(context, server, "dedicated before middle removal");
        int before = server.computeOnServer(s -> rawId(s, c));

        server.runOnServer(s -> {
            ServerLevel level = s.getLevel(key(c));
            level.setBlock(MARKER, Blocks.GLOWSTONE.defaultBlockState(), 3);
            check(DynamicDimensionRegistry.from(s).deleteDynamicDimension(b, PlayerRemover.DEFAULT), "delete " + b);
            ServerPlayer player = s.getPlayerList().getPlayers().getFirst();
            player.teleport(new TeleportTransition(level, new Vec3(0.5, FLOOR_Y, 0.5), Vec3.ZERO, 0, 10, TeleportTransition.DO_NOTHING));
        });
        server.waitFor(s -> s.getLevel(key(b)) == null && !s.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).containsKey(b));
        check(server.computeOnServer(s -> rawId(s, c)) == before - 1, "removing b should shift c's raw id down by one");
        context.waitFor(client -> client.level != null && client.level.dimension() == key(c) && client.gui.screen() == null && client.player != null);
        connection.waitForChunksRender();
        context.runOnClient(client -> {
            check(client.level.dimensionTypeRegistration().is(c), "client level should use c's dimension type after b was removed, got " + client.level.dimensionTypeRegistration());
            check(client.level.getBlockState(MARKER).is(Blocks.GLOWSTONE), "client should see the marker placed in " + c);
            check(!client.getConnection().levels().contains(key(b)), "client should have forgotten " + b);
        });
        assertRegistriesMatch(context, server, "dedicated after middle removal");
        context.takeScreenshot("dynamicdimensions-dedicated-after-middle-removal");

        deleteAndCheckEvacuated(context, server, connection, c, "dedicated c");
        deleteAndCheckEvacuated(context, server, connection, a, "dedicated a");
    }

    /** A dimension created from a listener of the added event reaches the client after its parent, in server order. */
    private static void nestedCreation(ClientGameTestContext context, TestDedicatedServerContext server, TestServerConnection connection) {
        Identifier parent = id("client_ds_parent"), child = id("client_ds_child");
        TestHooks.nestedCreated = false;
        TestHooks.nestedChild = child;
        TestHooks.nestedParent = parent;
        createOnServer(server, parent);
        server.waitFor(s -> s.getLevel(key(child)) != null);
        check(TestHooks.nestedCreated, "the added listener should have created " + child);
        waitClientKnows(context, parent);
        waitClientKnows(context, child);
        assertRegistriesMatch(context, server, "dedicated after nested create");
        deleteAndCheckEvacuated(context, server, connection, parent, "dedicated nested parent");
        deleteAndCheckEvacuated(context, server, connection, child, "dedicated nested child");
    }

    /**
     * While the player is in the configuration phase (after the registry sync it received there, before it is in the
     * player list) one dimension is created and another is removed. Neither change reaches the player through the
     * play-phase payloads, so the join-time sync and the re-sent create payload must reconcile them.
     */
    private static void changesDuringConfiguration(ClientGameTestContext context, TestDedicatedServerContext server) {
        Identifier mid = id("client_ds_mid"), late = id("client_ds_late");
        createOnServer(server, mid);
        TestHooks.onSpawnChosen = s -> {
            check(s.getPlayerList().getPlayers().isEmpty(), "the hook should run before the player is in the player list");
            check(TestHooks.create(s, late) != null, "create " + late + " during configuration");
            check(DynamicDimensionRegistry.from(s).deleteDynamicDimension(mid, PlayerRemover.DEFAULT), "delete " + mid + " during configuration");
        };
        try (TestDedicatedServerConnection connection = server.connect()) {
            waitInOverworld(context, connection);
            check(TestHooks.onSpawnChosen == null, "the configuration-phase hook should have run");
            waitClientKnows(context, late);
            server.waitFor(s -> s.getLevel(key(mid)) == null);
            context.waitFor(client -> !client.getConnection().registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).containsKey(mid)
                    && !client.getConnection().levels().contains(key(mid)));
            assertRegistriesMatch(context, server, "dedicated after configuration-phase changes");
            buildAndEnter(context, server, connection, late);
            context.takeScreenshot("dynamicdimensions-dedicated-created-during-configuration");
            deleteAndCheckEvacuated(context, server, connection, late, "dedicated late");
        } finally {
            TestHooks.onSpawnChosen = null;
        }
    }

    /**
     * The player logs out inside a dimension; when they reconnect, that dimension is removed after their spawn level
     * was chosen (during configuration). They must be spawned in the overworld instead of in the closed level.
     */
    private static void spawnLevelRemovedDuringConfiguration(ClientGameTestContext context, TestDedicatedServerContext server) {
        Identifier rejoin = id("client_ds_rejoin");
        createOnServer(server, rejoin);
        try (TestDedicatedServerConnection connection = server.connect()) {
            waitInOverworld(context, connection);
            waitClientKnows(context, rejoin);
            buildAndEnter(context, server, connection, rejoin);
            // disconnect with the player inside the dimension
        }
        server.waitFor(s -> s.getPlayerList().getPlayers().isEmpty());

        TestHooks.onSpawnChosen = s -> check(DynamicDimensionRegistry.from(s).deleteDynamicDimension(rejoin, PlayerRemover.DEFAULT),
                "delete " + rejoin + " during configuration");
        try (TestDedicatedServerConnection connection = server.connect()) {
            waitInOverworld(context, connection);
            check(TestHooks.onSpawnChosen == null, "the configuration-phase hook should have run");
            server.waitFor(s -> s.getLevel(key(rejoin)) == null);
            check(server.computeOnServer(s -> s.getPlayerList().getPlayers().size() == 1
                    && s.getPlayerList().getPlayers().getFirst().level().dimension() == Level.OVERWORLD), "rejoining player should be in the overworld");
            check(server.computeOnServer(s -> {
                ServerPlayer player = s.getPlayerList().getPlayers().getFirst();
                return s.overworld().noCollision(player) && player.getY() >= s.overworld().getMinY();
            }), "rejoining player should be spawned at a safe spot");
            check(!clientKnows(context, rejoin), "client should not know the removed " + rejoin);
            context.runOnClient(client -> check(client.getConnection().getConnection().isConnected(), "client should still be connected"));
            assertRegistriesMatch(context, server, "dedicated after spawn level removal");
            context.takeScreenshot("dynamicdimensions-dedicated-rejoined-after-spawn-level-removed");
        } finally {
            TestHooks.onSpawnChosen = null;
        }
    }

    private static int rawId(MinecraftServer server, Identifier id) {
        Registry<DimensionType> types = server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE);
        return types.getId(types.getValue(id));
    }

    private static void waitInOverworld(ClientGameTestContext context, TestServerConnection connection) {
        context.waitFor(client -> client.player != null && client.level != null && client.gui.screen() == null && client.level.dimension() == Level.OVERWORLD);
        connection.waitForChunksRender();
    }

    private static void createOnServer(TestServerContext server, Identifier id) {
        server.runOnServer(s -> check(DynamicDimensionRegistry.from(s).createDynamicDimension(id, flatGenerator(s), DynamicDimensionsCommands.copyOverworldType(s.registryAccess())) != null,
                "createDynamicDimension(" + id + ") returned null"));
        server.waitFor(s -> s.getLevel(key(id)) != null);
    }

    private static boolean clientKnows(ClientGameTestContext context, Identifier id) {
        return context.computeOnClient(client -> client.getConnection().registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).containsKey(id));
    }

    private static void waitClientKnows(ClientGameTestContext context, Identifier id) {
        context.waitFor(client -> client.getConnection().registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).containsKey(id)
                && client.getConnection().levels().contains(key(id)));
    }

    /** Builds a coloured wall and a glowstone marker in front of the spawn point and moves the player in, facing it. */
    private static void buildAndEnter(ClientGameTestContext context, TestServerContext server, TestServerConnection connection, Identifier id) {
        server.runOnServer(s -> {
            ServerLevel level = s.getLevel(key(id));
            for (int x = -4; x <= 4; x++) {
                for (int y = 0; y < 5; y++) {
                    level.setBlock(new BlockPos(x, FLOOR_Y + y, 6), PALETTE[Math.floorMod(x + y, PALETTE.length)].defaultBlockState(), 3);
                }
            }
            level.setBlock(MARKER, Blocks.GLOWSTONE.defaultBlockState(), 3);
            ServerPlayer player = s.getPlayerList().getPlayers().getFirst();
            player.teleport(new TeleportTransition(level, new Vec3(0.5, FLOOR_Y, 0.5), Vec3.ZERO, 0, 10, TeleportTransition.DO_NOTHING));
        });
        context.waitFor(client -> client.level != null && client.level.dimension() == key(id) && client.gui.screen() == null && client.player != null);
        connection.waitForChunksRender();
        context.runOnClient(client -> {
            check(client.level.dimensionTypeRegistration().is(id), "client level should use the synced dimension type " + id);
            check(client.level.getBlockState(new BlockPos(0, FLOOR_Y + 2, 6)).is(PALETTE[2]), "client should see the wall placed in " + id);
            check(client.level.getBlockState(MARKER).is(Blocks.GLOWSTONE), "client should see the marker placed in " + id);
        });
    }

    /** Deletes the dimension with the player inside: it must be evacuated, not kicked, and both sides must forget it. */
    private static void deleteAndCheckEvacuated(ClientGameTestContext context, TestServerContext server, TestServerConnection connection, Identifier id, String label) {
        server.runOnServer(s -> check(DynamicDimensionRegistry.from(s).deleteDynamicDimension(id, PlayerRemover.DEFAULT), label + ": delete failed"));
        server.waitFor(s -> s.getLevel(key(id)) == null && !s.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).containsKey(id));
        context.waitFor(client -> client.level != null && client.level.dimension() == Level.OVERWORLD && client.gui.screen() == null && client.player != null);
        context.waitFor(client -> !client.getConnection().registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).containsKey(id)
                && !client.getConnection().levels().contains(key(id)));
        connection.waitForChunksRender();
        check(server.computeOnServer(s -> s.getPlayerList().getPlayers().size()) == 1, label + ": player should still be connected");
        check(server.computeOnServer(s -> s.getPlayerList().getPlayers().getFirst().level().dimension() == Level.OVERWORLD), label + ": server player should be in the overworld");
        context.runOnClient(client -> check(client.getConnection() != null && client.getConnection().getConnection().isConnected(), label + ": client should still be connected"));
        assertRegistriesMatch(context, server, label + " after delete");
    }

    /** Client and server dimension-type registries must agree on every id <-> raw id mapping (packets use raw ids). */
    private static void assertRegistriesMatch(ClientGameTestContext context, TestServerContext server, String label) {
        String serverIds = server.computeOnServer(s -> describe(s.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE)));
        String clientIds = context.computeOnClient((Minecraft client) -> describe(client.getConnection().registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE)));
        check(serverIds.equals(clientIds), label + ": dimension type registries differ\n server=" + serverIds + "\n client=" + clientIds);
    }

    private static String describe(Registry<DimensionType> registry) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < registry.size(); i++) {
            builder.append(i).append('=').append(registry.getKey(registry.byId(i))).append(';');
        }
        return builder.toString();
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(Constants.MOD_ID, path);
    }

    private static ResourceKey<Level> key(Identifier id) {
        return ResourceKey.create(Registries.DIMENSION, id);
    }

    private static FlatLevelSource flatGenerator(MinecraftServer server) {
        var access = server.registryAccess();
        return new FlatLevelSource(FlatLevelGeneratorSettings.getDefault(access.lookupOrThrow(Registries.BIOME),
                access.lookupOrThrow(Registries.STRUCTURE_SET), access.lookupOrThrow(Registries.PLACED_FEATURE)));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
