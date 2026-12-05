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
package dev.galacticraft.dynamicdimensions.impl.gametest;

import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.galacticraft.dynamicdimensions.api.DynamicDimensionRegistry;
import dev.galacticraft.dynamicdimensions.api.PlayerRemover;
import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.command.DynamicDimensionsCommands;
import dev.galacticraft.dynamicdimensions.impl.mixin.MinecraftServerAccessor;
import net.fabricmc.fabric.api.entity.FakePlayer;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.apache.commons.io.FileUtils;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.UUID;

/**
 * Server GameTests for DynamicDimensions. Each test uses its own dimension id because tests in a batch run in parallel
 * on the same server. Dimension changes requested while levels tick are applied at the start of the next server tick,
 * so assertions run one or more ticks later.
 */
@ApiStatus.Internal
public class DynamicDimensionsGametest {
    private static final int MAX_TICKS = 40;
    private static final PlayerRemover TO_OVERWORLD = (server, player) -> player.teleport(new TeleportTransition(server.overworld(),
            Vec3.atBottomCenterOf(server.overworld().getRespawnData().pos()), Vec3.ZERO, 0, 0, TeleportTransition.DO_NOTHING));

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(Constants.MOD_ID, path);
    }

    private static ResourceKey<Level> key(Identifier id) {
        return ResourceKey.create(Registries.DIMENSION, id);
    }

    /**
     * A new, unregistered dimension type (a copy of the overworld type). The registry refuses the same instance twice.
     */
    private static @NotNull DimensionType createDimensionType(MinecraftServer server) {
        return DynamicDimensionsCommands.copyOverworldType(server.registryAccess());
    }

    /**
     * Superflat (bedrock, dirt, grass) generator; cheap to generate.
     */
    private static @NotNull ChunkGenerator flatGenerator(MinecraftServer server) {
        var access = server.registryAccess();
        return new FlatLevelSource(FlatLevelGeneratorSettings.getDefault(access.lookupOrThrow(Registries.BIOME),
                access.lookupOrThrow(Registries.STRUCTURE_SET), access.lookupOrThrow(Registries.PLACED_FEATURE)));
    }

    private static File dimensionDir(MinecraftServer server, Identifier id) {
        return ((MinecraftServerAccessor) server).getStorageSource().getDimensionPath(key(id)).toFile();
    }

    private static void deleteDir(GameTestHelper context, File file) {
        try {
            FileUtils.deleteDirectory(file);
        } catch (IOException e) {
            throw context.assertionException("Failed to delete dimension folder " + file + ": " + e);
        }
    }

    private static void assertGone(GameTestHelper context, MinecraftServer server, Identifier id) {
        DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        context.assertTrue(server.getLevel(key(id)) == null, "level " + id + " should be removed");
        context.assertFalse(server.levelKeys().contains(key(id)), "level key " + id + " should be removed");
        context.assertFalse(registry.dynamicDimensionExists(key(id)), id + " should no longer be a dynamic dimension");
        context.assertFalse(registry.anyDimensionExists(id), id + " should be unregistered everywhere");
        context.assertTrue(registry.canCreateDimension(id), id + " should be creatable again");
        context.assertFalse(server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).containsKey(id), "dimension type " + id + " should be unregistered");
        context.assertFalse(server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM).containsKey(id), "level stem " + id + " should be unregistered");
        assertRegistryConsistent(context, server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE));
        assertRegistryConsistent(context, server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM));
    }

    /**
     * Numeric ids must be dense and match lookups both ways: clients resolve dimension types by numeric id.
     */
    private static <T> void assertRegistryConsistent(GameTestHelper context, Registry<T> registry) {
        int size = registry.size();
        context.assertValueEqual(registry.keySet().size(), size, registry.key().identifier() + " key count");
        for (int i = 0; i < size; i++) {
            final int idx = i;
            T value = registry.byId(i);
            context.assertTrue(value != null, registry.key().identifier() + " has a hole at raw id " + i);
            context.assertValueEqual(registry.getId(value), i, registry.key().identifier() + " raw id of entry " + i);
            var key = registry.getResourceKey(value).orElseThrow(() -> context.assertionException(registry.key().identifier() + " entry " + idx + " has no key"));
            context.assertTrue(registry.getValue(key) == value, registry.key().identifier() + " key lookup mismatch for " + key);
            context.assertTrue(registry.get(key).orElseThrow().isBound(), registry.key().identifier() + " holder for " + key + " is unbound");
        }
        registry.getTags().forEach(tag -> tag.forEach(holder -> context.assertTrue(holder.unwrapKey().map(registry::containsKey).orElse(true),
                registry.key().identifier() + " tag " + tag.key().location() + " still references removed " + holder)));
    }

    private static ServerLevel createAndCheck(GameTestHelper context, MinecraftServer server, Identifier id) {
        DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        context.assertTrue(registry.canCreateDimension(id), id + " should be free");
        ServerLevel level = registry.createDynamicDimension(id, flatGenerator(server), createDimensionType(server));
        context.assertTrue(level != null, "createDynamicDimension(" + id + ") returned null");
        context.assertTrue(registry.dynamicDimensionExists(key(id)), id + " should be pending/existing right after creation");
        return level;
    }

    private static void assertLoaded(GameTestHelper context, MinecraftServer server, Identifier id) {
        DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        context.assertTrue(server.getLevel(key(id)) != null, "level " + id + " should be loaded");
        context.assertTrue(registry.dynamicDimensionExists(key(id)), id + " should be a dynamic dimension");
        context.assertTrue(registry.anyDimensionExists(id), id + " should be registered");
        context.assertTrue(server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).containsKey(id), "dimension type " + id + " should be registered");
        LevelStem stem = server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM).getValue(id);
        context.assertTrue(stem != null, "level stem " + id + " should be registered");
        context.assertTrue(server.getLevel(key(id)).dimensionTypeRegistration().is(id), "level " + id + " should use the registered dimension type");
        assertRegistryConsistent(context, server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE));
        assertRegistryConsistent(context, server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM));
    }

    /**
     * Create a dimension at runtime, place blocks in it, teleport an entity in, then delete it and check that the
     * level, its registry entries, its entities and its files are gone.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void createPopulateAndDeleteDimension(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final Identifier id = id("level_0");
        final File dir = dimensionDir(server, id);
        deleteDir(context, dir);
        createAndCheck(context, server, id);

        Entity pig = context.spawn(EntityTypes.PIG, new BlockPos(1, 2, 1));
        UUID pigId = pig.getUUID();

        context.runAfterDelay(1, () -> {
            assertLoaded(context, server, id);
            ServerLevel level = server.getLevel(key(id));
            BlockPos base = new BlockPos(0, 10, 0);
            level.setBlock(base, Blocks.GOLD_BLOCK.defaultBlockState(), 3);
            level.setBlock(base.above(), Blocks.REDSTONE_LAMP.defaultBlockState(), 3);
            context.assertTrue(level.getBlockState(base).is(Blocks.GOLD_BLOCK), "gold block should be placed in " + id);
            context.assertTrue(level.getBlockState(base.above()).is(Blocks.REDSTONE_LAMP), "lamp should be placed in " + id);
            context.assertTrue(level.getBlockState(new BlockPos(0, -61, 0)).is(Blocks.GRASS_BLOCK), "flat generator should have generated grass at y=-61");

            // Keep the target chunk entity-ticking (a forced ticket), as a consumer's teleporter would; the forced
            // ticket must not stop the dimension from being deleted later.
            context.assertTrue(level.setChunkForced(0, 0, true), "force-load spawn chunk of " + id);
            Entity moved = pig.teleport(new TeleportTransition(level, Vec3.atBottomCenterOf(base.above(2)), Vec3.ZERO, 0, 0, TeleportTransition.DO_NOTHING));
            context.assertTrue(moved != null, "pig teleport into " + id + " failed");
            context.assertTrue(moved.level() == level, "pig should now be in " + id);

            context.runAfterDelay(2, () -> {
                Entity inLevel = level.getEntity(pigId);
                context.assertTrue(inLevel != null && inLevel.isAlive(), "pig should be alive in " + id);
                context.assertTrue(context.getLevel().getEntity(pigId) == null, "pig should have left the test level");
                context.assertTrue(DynamicDimensionRegistry.from(server).deleteDynamicDimension(id, PlayerRemover.DEFAULT), "delete " + id);

                context.runAfterDelay(1, () -> {
                    assertGone(context, server, id);
                    context.assertFalse(dir.exists(), "files of deleted dimension " + id + " should be removed");
                    context.succeed();
                });
            });
        });
    }

    /**
     * A real {@code ServerPlayer} standing in a dynamic dimension is evacuated to the overworld by the default remover
     * when the dimension is deleted; it stays alive and in the world.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void playersAreEvacuatedOnDelete(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final Identifier id = id("level_6");
        createAndCheck(context, server, id);

        context.runAfterDelay(1, () -> {
            assertLoaded(context, server, id);
            ServerLevel level = server.getLevel(key(id));
            FakePlayer player = FakePlayer.get(level, new GameProfile(UUID.nameUUIDFromBytes("dynamicdimensions-evacuee".getBytes()), "dd_evacuee"));
            player.snapTo(0.5, -60, 0.5);
            level.addNewPlayer(player);
            context.assertTrue(level.players().contains(player), "fake player should be in " + id);

            context.assertTrue(DynamicDimensionRegistry.from(server).deleteDynamicDimension(id, null), "delete " + id + " (null remover = DEFAULT)");
            context.runAfterDelay(1, () -> {
                assertGone(context, server, id);
                context.assertTrue(player.level() == server.overworld(), "player should be evacuated to the overworld, was in " + player.level().dimension());
                context.assertTrue(server.overworld().players().contains(player), "player should be tracked by the overworld");
                context.assertTrue(!player.isRemoved() && player.isAlive(), "player should be alive and in the world");
                server.overworld().removePlayerImmediately(player, Entity.RemovalReason.DISCARDED);
                context.succeed();
            });
        });
    }

    /**
     * Unloading removes the level but keeps its files.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void unloadDynamicDimension(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final Identifier id = id("level_1");
        final File dir = dimensionDir(server, id);
        deleteDir(context, dir);
        createAndCheck(context, server, id);

        context.runAfterDelay(1, () -> {
            assertLoaded(context, server, id);
            server.getLevel(key(id)).setBlock(BlockPos.ZERO, Blocks.STONE.defaultBlockState(), 3);
            context.assertTrue(DynamicDimensionRegistry.from(server).unloadDynamicDimension(id, TO_OVERWORLD), "unload " + id);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, id);
                context.assertTrue(dir.isDirectory(), "unloaded dimension " + id + " should keep its files");
                deleteDir(context, dir);
                context.succeed();
            });
        });
    }

    /**
     * Deleting removes the level's files, even after an explicit save.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void removedDimensionsDelete(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final Identifier id = id("level_3");
        final File dir = dimensionDir(server, id);
        deleteDir(context, dir);
        createAndCheck(context, server, id);

        context.runAfterDelay(1, () -> {
            ServerLevel level = server.getLevel(key(id));
            context.assertTrue(level != null, "level " + id + " should be loaded");
            level.save(null, true, false);
            context.assertTrue(dir.isDirectory(), "saved dimension " + id + " should have a directory");

            context.assertTrue(DynamicDimensionRegistry.from(server).deleteDynamicDimension(id, TO_OVERWORLD), "delete " + id);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, id);
                context.assertFalse(dir.isDirectory(), "deleted dimension " + id + " should have no directory");
                context.succeed();
            });
        });
    }

    /**
     * Unloaded dimensions are saved and their data is loaded again by {@code loadDynamicDimension}.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void reloadDynamicDimension(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final Identifier id = id("level_4");
        final File dir = dimensionDir(server, id);
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        deleteDir(context, dir);
        createAndCheck(context, server, id);

        context.runAfterDelay(1, () -> {
            ServerLevel level = server.getLevel(key(id));
            context.assertTrue(level != null, "level " + id + " should be loaded");
            level.setBlock(BlockPos.ZERO, Blocks.REDSTONE_LAMP.defaultBlockState(), 3);

            context.assertTrue(registry.unloadDynamicDimension(id, TO_OVERWORLD), "unload " + id);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, id);
                context.assertTrue(dir.isDirectory(), "unloaded dimension " + id + " should keep its files");

                context.assertTrue(registry.loadDynamicDimension(id, flatGenerator(server), createDimensionType(server)) != null, "re-load " + id);
                context.runAfterDelay(1, () -> {
                    assertLoaded(context, server, id);
                    ServerLevel reloaded = server.getLevel(key(id));
                    context.assertTrue(reloaded != level, "re-loaded level should be a new instance");
                    context.assertTrue(reloaded.getBlockState(BlockPos.ZERO).is(Blocks.REDSTONE_LAMP), "block placed before unload should persist after re-load");
                    context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "cleanup delete " + id);
                    context.runAfterDelay(1, () -> {
                        assertGone(context, server, id);
                        context.succeed();
                    });
                });
            });
        });
    }

    /**
     * {@code createDynamicDimension} on an id with leftover files starts from a clean slate.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void recreateDynamicDimension(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final Identifier id = id("level_5");
        final File dir = dimensionDir(server, id);
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        deleteDir(context, dir);
        createAndCheck(context, server, id);

        context.runAfterDelay(1, () -> {
            ServerLevel level = server.getLevel(key(id));
            context.assertTrue(level != null, "level " + id + " should be loaded");
            level.setBlock(BlockPos.ZERO, Blocks.REDSTONE_LAMP.defaultBlockState(), 3);

            context.assertTrue(registry.unloadDynamicDimension(id, TO_OVERWORLD), "unload " + id);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, id);
                context.assertTrue(dir.isDirectory(), "unloaded dimension " + id + " should keep its files");

                context.assertTrue(registry.createDynamicDimension(id, flatGenerator(server), createDimensionType(server)) != null, "re-create " + id);
                context.runAfterDelay(1, () -> {
                    assertLoaded(context, server, id);
                    ServerLevel recreated = server.getLevel(key(id));
                    context.assertFalse(recreated.getBlockState(BlockPos.ZERO).is(Blocks.REDSTONE_LAMP), "re-created dimension should not contain old data");
                    context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "cleanup delete " + id);
                    context.runAfterDelay(1, () -> {
                        assertGone(context, server, id);
                        context.succeed();
                    });
                });
            });
        });
    }

    /**
     * Removing a dimension from the middle of the registry keeps the remaining raw ids dense and consistent
     * (clients mirror the same removal, so ids keep matching), and the other dimensions keep working.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void registryStaysConsistentAfterMiddleRemoval(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final List<Identifier> ids = List.of(id("level_7a"), id("level_7b"), id("level_7c"));
        final Registry<DimensionType> types = server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE);
        for (Identifier id : ids) {
            createAndCheck(context, server, id);
        }

        context.runAfterDelay(1, () -> {
            for (Identifier id : ids) assertLoaded(context, server, id);
            // Other tests run in parallel and add/remove their own entries, so only check relative ids:
            // a, b and c were registered back to back, so c sits two slots after a until b is removed.
            int idA = types.getId(types.getValue(ids.get(0)));
            context.assertValueEqual(types.getId(types.getValue(ids.get(2))) - idA, 2, "raw id distance a -> c before removal");
            context.assertTrue(registry.deleteDynamicDimension(ids.get(1), TO_OVERWORLD), "delete middle");

            context.runAfterDelay(1, () -> {
                assertGone(context, server, ids.get(1));
                assertLoaded(context, server, ids.get(0));
                assertLoaded(context, server, ids.get(2));
                context.assertValueEqual(types.getId(types.getValue(ids.get(2))) - types.getId(types.getValue(ids.get(0))), 1, "raw id distance a -> c after removing b");
                ServerLevel c = server.getLevel(key(ids.get(2)));
                c.setBlock(BlockPos.ZERO, Blocks.DIAMOND_BLOCK.defaultBlockState(), 3);
                context.assertTrue(c.getBlockState(BlockPos.ZERO).is(Blocks.DIAMOND_BLOCK), "remaining dimension should still accept blocks");
                context.assertTrue(registry.deleteDynamicDimension(ids.get(0), TO_OVERWORLD), "cleanup a");
                context.assertTrue(registry.deleteDynamicDimension(ids.get(2), TO_OVERWORLD), "cleanup c");
                context.runAfterDelay(1, () -> {
                    assertGone(context, server, ids.get(0));
                    assertGone(context, server, ids.get(2));
                    context.succeed();
                });
            });
        });
    }

    /**
     * Invalid requests are refused without side effects.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void invalidRequestsAreRefused(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier overworld = Level.OVERWORLD.identifier();

        context.assertFalse(registry.canCreateDimension(overworld), "overworld id must not be creatable");
        context.assertTrue(registry.createDynamicDimension(overworld, flatGenerator(server), createDimensionType(server)) == null, "creating over the overworld must fail");
        context.assertFalse(registry.canDeleteDimension(Level.OVERWORLD), "vanilla levels must not be deletable");
        context.assertFalse(registry.deleteDynamicDimension(overworld, TO_OVERWORLD), "deleting the overworld must fail");
        context.assertFalse(registry.unloadDynamicDimension(Level.NETHER.identifier(), TO_OVERWORLD), "unloading the nether must fail");

        DimensionType registered = server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).getValue(overworld);
        context.assertTrue(registry.createDynamicDimension(id("level_8"), flatGenerator(server), registered) == null, "re-using a registered DimensionType instance must fail");
        context.assertFalse(registry.anyDimensionExists(id("level_8")), "refused creation must not register anything");

        final Identifier dup = id("level_9");
        createAndCheck(context, server, dup);
        context.assertTrue(registry.createDynamicDimension(dup, flatGenerator(server), createDimensionType(server)) == null, "creating a pending id twice must fail");
        context.runAfterDelay(1, () -> {
            context.assertTrue(registry.createDynamicDimension(dup, flatGenerator(server), createDimensionType(server)) == null, "creating an existing id twice must fail");
            context.assertTrue(registry.deleteDynamicDimension(dup, TO_OVERWORLD), "cleanup " + dup);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, dup);
                context.succeed();
            });
        });
    }

    /**
     * The {@code /dynamicdimension} (alias {@code /dyndim}) commands, run through the real dispatcher: create with the
     * default generator/type, create with NBT generator/type encoded by the 26.2 codecs, unload, load and delete.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void commandsManageDimensions(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier plain = id("level_10");
        final Identifier nbt = id("level_11");
        deleteDir(context, dimensionDir(server, plain));
        deleteDir(context, dimensionDir(server, nbt));

        var ops = server.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        Tag generatorTag = ChunkGenerator.CODEC.encodeStart(ops, flatGenerator(server)).getOrThrow();
        Tag typeTag = DimensionType.DIRECT_CODEC.encodeStart(ops, createDimensionType(server)).getOrThrow();

        command(context, server, "dynamicdimension create " + plain);
        command(context, server, "dyndim create " + nbt + " " + generatorTag + " " + typeTag);
        context.assertTrue(registry.dynamicDimensionExists(key(plain)) && registry.dynamicDimensionExists(key(nbt)), "commands should create both dimensions");
        commandFails(context, server, "dynamicdimension create " + plain);
        commandFails(context, server, "dynamicdimension create minecraft:overworld");

        context.runAfterDelay(1, () -> {
            assertLoaded(context, server, plain);
            assertLoaded(context, server, nbt);
            DimensionType decoded = server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).getValue(nbt);
            DimensionType overworld = server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).getValue(Level.OVERWORLD.identifier());
            context.assertTrue(decoded.minY() == overworld.minY() && decoded.height() == overworld.height() && decoded.hasSkyLight() == overworld.hasSkyLight(),
                    "dimension type decoded from command NBT should match the encoded one");
            context.assertTrue(server.getLevel(key(nbt)).getChunkSource().getGenerator() instanceof FlatLevelSource, "generator decoded from command NBT should be flat");
            server.getLevel(key(plain)).setBlock(BlockPos.ZERO, Blocks.REDSTONE_LAMP.defaultBlockState(), 3);
            commandFails(context, server, "dynamicdimension delete minecraft:overworld");
            command(context, server, "dynamicdimension unload " + plain);
            command(context, server, "dyndim delete " + nbt);

            context.runAfterDelay(1, () -> {
                assertGone(context, server, plain);
                assertGone(context, server, nbt);
                context.assertTrue(dimensionDir(server, plain).isDirectory(), "/dynamicdimension unload should keep files");
                context.assertFalse(dimensionDir(server, nbt).exists(), "/dynamicdimension delete should remove files");
                command(context, server, "dynamicdimension load " + plain);

                context.runAfterDelay(1, () -> {
                    assertLoaded(context, server, plain);
                    context.assertTrue(server.getLevel(key(plain)).getBlockState(BlockPos.ZERO).is(Blocks.REDSTONE_LAMP), "/dynamicdimension load should restore saved blocks");
                    command(context, server, "dynamicdimension delete " + plain);
                    context.runAfterDelay(1, () -> {
                        assertGone(context, server, plain);
                        context.assertFalse(dimensionDir(server, plain).exists(), "/dynamicdimension delete should remove files");
                        context.succeed();
                    });
                });
            });
        });
    }

    private static void command(GameTestHelper context, MinecraftServer server, String command) {
        try {
            context.assertTrue(server.getCommands().getDispatcher().execute(command, server.createCommandSourceStack()) == 1, "/" + command + " should return 1");
        } catch (CommandSyntaxException e) {
            throw context.assertionException("/" + command + " failed: " + e.getMessage());
        }
    }

    private static void commandFails(GameTestHelper context, MinecraftServer server, String command) {
        try {
            server.getCommands().getDispatcher().execute(command, server.createCommandSourceStack());
        } catch (CommandSyntaxException expected) {
            return;
        }
        throw context.assertionException("/" + command + " should have failed");
    }
}
