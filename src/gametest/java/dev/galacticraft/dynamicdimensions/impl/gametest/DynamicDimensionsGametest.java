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
import com.mojang.serialization.Lifecycle;
import dev.galacticraft.dynamicdimensions.api.DynamicDimensionProperties;
import dev.galacticraft.dynamicdimensions.api.event.DynamicDimensionLoadCallback;
import dev.galacticraft.dynamicdimensions.impl.DynamicDimensionRegistryImpl;
import dev.galacticraft.dynamicdimensions.impl.config.DynamicDimensionsConfig;
import dev.galacticraft.dynamicdimensions.impl.fabric.config.DynamicDimensionsConfigImpl;
import dev.galacticraft.dynamicdimensions.impl.network.DimensionTypeMirror;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import org.joml.Vector3f;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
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
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import org.apache.commons.io.FileUtils;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import dev.galacticraft.dynamicdimensions.impl.registry.RegistryUtil;
import dev.galacticraft.dynamicdimensions.impl.storage.LevelStorageGuard;
import io.netty.buffer.Unpooled;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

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
        // the dimension type keeps its raw id until the server stops (retired), so raw ids of later types never shift
        context.assertTrue(!server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).containsKey(id)
                || ((DynamicDimensionRegistryImpl) registry).isTypeRetired(id), "dimension type " + id + " should be unregistered or retired");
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
     * Removing a dimension from the middle of the registry retires its dimension type: no raw id shifts (tags and
     * other packets that clients decode by raw id stay valid), the caller's {@link DimensionType} instance is released
     * and can be used for a new dimension under another id, and the other dimensions keep working.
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
            Holder.Reference<DimensionType> holderB = types.get(ids.get(1)).orElseThrow();
            DimensionType typeB = holderB.value();
            int rawB = types.getId(typeB);
            context.assertTrue(registry.deleteDynamicDimension(ids.get(1), TO_OVERWORLD), "delete middle");

            context.runAfterDelay(1, () -> {
                assertGone(context, server, ids.get(1));
                context.assertTrue(((DynamicDimensionRegistryImpl) registry).isTypeRetired(ids.get(1)), "the type of b should be retired");
                context.assertTrue(holderB.isBound() && holderB.value() != typeB, "the retired holder of b should be bound to a copy");
                context.assertValueEqual(types.getId(holderB.value()), rawB, "raw id of the retired type of b");
                context.assertValueEqual(types.getId(typeB), -1, "the DimensionType instance of b should be released");
                assertLoaded(context, server, ids.get(0));
                assertLoaded(context, server, ids.get(2));
                context.assertValueEqual(types.getId(types.getValue(ids.get(2))) - types.getId(types.getValue(ids.get(0))), 2, "raw id distance a -> c after removing b");
                ServerLevel c = server.getLevel(key(ids.get(2)));
                c.setBlock(BlockPos.ZERO, Blocks.DIAMOND_BLOCK.defaultBlockState(), 3);
                context.assertTrue(c.getBlockState(BlockPos.ZERO).is(Blocks.DIAMOND_BLOCK), "remaining dimension should still accept blocks");
                // the released instance can back a new dimension under another id
                final Identifier reuse = id("level_7d");
                context.assertTrue(registry.createDynamicDimension(reuse, flatGenerator(server), typeB) != null, "create with the released DimensionType of b");
                context.runAfterDelay(1, () -> {
                    assertLoaded(context, server, reuse);
                    context.assertTrue(types.getValue(reuse) == typeB, reuse + " should use the released instance");
                    context.assertTrue(registry.deleteDynamicDimension(ids.get(0), TO_OVERWORLD), "cleanup a");
                    context.assertTrue(registry.deleteDynamicDimension(ids.get(2), TO_OVERWORLD), "cleanup c");
                    context.assertTrue(registry.deleteDynamicDimension(reuse, TO_OVERWORLD), "cleanup " + reuse);
                    context.runAfterDelay(1, () -> {
                        assertGone(context, server, ids.get(0));
                        assertGone(context, server, ids.get(2));
                        assertGone(context, server, reuse);
                        context.succeed();
                    });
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

    /**
     * Dimension folders must never overlap: a dimension cannot be created inside or above another dimension's folder,
     * through reserved or non-normal path segments, through a symlink, or over a folder that already holds level data
     * below it. Refused requests delete nothing.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void storageConflictsAreRefused(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier child = id("nest_13/a");
        deleteDir(context, dimensionDir(server, id("nest_13")));
        createAndCheck(context, server, child);
        context.assertFalse(registry.canCreateDimension(id("nest_13")), "a dimension must not be created above another dimension's folder");
        context.assertFalse(registry.canCreateDimension(id("nest_13/a/b")), "a dimension must not be created inside another dimension's folder");
        for (String bad : List.of("bad_13/region", "bad_13/x/entities", "bad_13//x", "bad_13/../x", "bad_13/./x", "bad_13/")) {
            context.assertFalse(registry.canCreateDimension(id(bad)), bad + " must be refused");
            context.assertTrue(TestHooks.create(server, id(bad)) == null, "creating " + bad + " must fail");
            context.assertFalse(registry.anyDimensionExists(id(bad)), "refused " + bad + " must not register anything");
        }

        Path target = null;
        Path link = dimensionDir(server, id("link_13")).toPath();
        Path parentData = dimensionDir(server, id("par_13")).toPath();
        Path nested = dimensionDir(server, id("nested_13")).toPath();
        try {
            // a symlinked dimension folder pointing outside the world
            target = Files.createTempDirectory("dynamicdimensions-link-target");
            Path outside = Files.writeString(target.resolve("keep.txt"), "must survive");
            Files.deleteIfExists(link);
            Files.createDirectories(link.getParent());
            Files.createSymbolicLink(link, target);
            context.assertTrue(TestHooks.create(server, id("link_13")) == null, "creating through a symlinked folder must fail");
            context.assertTrue(Files.isRegularFile(outside), "the file behind the symlink must survive");

            // a folder whose parent holds level data
            Files.createDirectories(parentData.resolve("region"));
            context.assertFalse(registry.canCreateDimension(id("par_13/child")), "a dimension must not be created inside another level's data");

            // level data nested below the folder (e.g. an old dimension with a longer id)
            Path region = Files.createDirectories(nested.resolve("inner/region")).resolve("r.0.0.mca");
            Files.writeString(region, "region data");
            context.assertTrue(TestHooks.create(server, id("nested_13")) == null, "creating over nested level data must fail");
            context.assertTrue(registry.loadDynamicDimension(id("nested_13"), flatGenerator(server), createDimensionType(server)) == null, "loading over nested level data must fail");
            context.assertTrue(Files.isRegularFile(region), "nested level data must survive a refused create");
        } catch (IOException e) {
            throw context.assertionException("test setup failed: " + e);
        } finally {
            try {
                Files.deleteIfExists(link);
                if (target != null) FileUtils.deleteDirectory(target.toFile());
            } catch (IOException ignored) {
            }
            deleteDir(context, parentData.toFile());
            deleteDir(context, nested.toFile());
        }

        context.runAfterDelay(1, () -> {
            assertLoaded(context, server, child);
            context.assertTrue(registry.deleteDynamicDimension(child, TO_OVERWORLD), "cleanup " + child);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, child);
                deleteDir(context, dimensionDir(server, id("nest_13")));
                context.succeed();
            });
        });
    }

    /**
     * Both command roots ({@code /dynamicdimension} and the {@code /dyndim} redirect) require the configured
     * permission level: a redirect does not check the requirement of its target.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void lowPermissionSourceIsDenied(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier id = id("perm_14");
        final var dispatcher = server.getCommands().getDispatcher();
        // one level below the configured level (2 by default), like a moderator
        final CommandSourceStack low = server.createCommandSourceStack().withPermission(LevelBasedPermissionSet.forLevel(PermissionLevel.byId(Constants.CONFIG.commandPermissionLevel() - 1)));
        final CommandSourceStack owner = server.createCommandSourceStack().withPermission(LevelBasedPermissionSet.forLevel(PermissionLevel.OWNERS));
        context.assertTrue(Constants.CONFIG.commandPermissionLevel() > 0, "the test needs a permission level above 0");

        for (String root : List.of("dynamicdimension", "dyndim")) {
            var node = dispatcher.getRoot().getChild(root);
            context.assertTrue(node != null, "/" + root + " should be registered");
            context.assertFalse(node.canUse(low), "/" + root + " must not be usable without permission");
            context.assertTrue(node.canUse(owner), "/" + root + " should be usable by an operator");
            for (String sub : List.of("create", "load", "unload", "delete")) {
                String command = root + " " + sub + " " + id;
                try {
                    dispatcher.execute(command, low);
                    throw context.assertionException("/" + command + " should be refused for a low-permission source");
                } catch (CommandSyntaxException expected) {
                    // unknown or incomplete command for this source
                }
            }
        }
        context.assertFalse(registry.anyDimensionExists(id), "refused commands must not create anything");
        context.succeed();
    }

    /**
     * The command permission level is validated: the config file loader replaces an out-of-range value with the
     * strictest level instead of clamping a negative value to "everyone", and the setter refuses invalid values.
     */
    @GameTest
    public void configRejectsInvalidPermissionLevels(@NotNull GameTestHelper context) {
        for (int level = DynamicDimensionsConfigImpl.MIN_PERMISSION_LEVEL; level <= DynamicDimensionsConfigImpl.MAX_PERMISSION_LEVEL; level++) {
            context.assertTrue(DynamicDimensionsConfigImpl.isValidPermissionLevel(level), "level " + level + " should be valid");
            context.assertValueEqual(DynamicDimensionsConfigImpl.sanitizePermissionLevel(level, "test"), level, "valid level " + level + " should be kept");
        }
        for (int level : new int[]{-1, 5, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            context.assertFalse(DynamicDimensionsConfigImpl.isValidPermissionLevel(level), "level " + level + " should be invalid");
            context.assertValueEqual(DynamicDimensionsConfigImpl.sanitizePermissionLevel(level, "test"), 4, "invalid level " + level + " should become 4 (owners only)");
        }
        DynamicDimensionsConfig config = Constants.CONFIG;
        int before = config.commandPermissionLevel();
        for (int level : new int[]{-1, 5}) {
            try {
                config.commandPermissionLevel(level);
                throw context.assertionException("setting the permission level to " + level + " should be refused");
            } catch (IllegalArgumentException expected) {
                context.assertValueEqual(config.commandPermissionLevel(), before, "a refused value must not change the permission level");
            }
        }
        context.succeed();
    }

    /** A generator whose chunk-map state cannot be built: level construction fails half-way. */
    private static final class FailingFlatLevelSource extends FlatLevelSource {
        FailingFlatLevelSource(FlatLevelSource template) {
            super(template.settings());
        }

        @Override
        public @NotNull ChunkGeneratorStructureState createState(@NotNull HolderLookup<StructureSet> structureSets, @NotNull RandomState randomState, long legacyLevelSeed) {
            throw new IllegalStateException("deliberate level construction failure");
        }
    }

    private static void assertNothingRegistered(GameTestHelper context, MinecraftServer server, Identifier id) {
        DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        context.assertFalse(registry.anyDimensionExists(id), id + " must not stay registered");
        context.assertFalse(registry.dynamicDimensionExists(key(id)), id + " must not stay a dynamic dimension");
        context.assertTrue(registry.canCreateDimension(id), id + " must be creatable after the failure");
        assertRegistryConsistent(context, server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE));
        assertRegistryConsistent(context, server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM));
    }

    /**
     * The startup loader validates like the runtime API. A rejected dimension (for example a legacy dimension whose id
     * collides with another) or one whose construction fails is skipped: the loader returns {@code null}, nothing stays
     * registered, its files are kept, and other dimensions still load.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void startupLoaderValidatesAndRollsBack(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistryImpl registry = (DynamicDimensionRegistryImpl) DynamicDimensionRegistry.from(server);
        final DynamicDimensionLoadCallback.DynamicDimensionLoader loader = registry.startupLoader();
        final Identifier failing = id("fail_15");
        final FlatLevelSource flat = (FlatLevelSource) flatGenerator(server);

        for (Identifier bad : List.of(Level.OVERWORLD.identifier(), id("bad_15/region"))) {
            context.assertTrue(loader.loadDynamicDimension(bad, flatGenerator(server), createDimensionType(server)) == null, "the startup loader must reject " + bad);
            context.assertTrue(loader.loadDynamicDimension(bad, flatGenerator(server), createDimensionType(server), new TestProperties(0), server) == null,
                    "the startup loader must reject " + bad + " with properties");
        }
        context.assertFalse(registry.anyDimensionExists(id("bad_15/region")), "a rejected startup load must not register anything");

        // two legacy dimensions with the same id: the second is skipped, its files kept, and later ones still load
        final Identifier collide = id("collide_15");
        final Identifier after = id("after_15");
        deleteDir(context, dimensionDir(server, collide));
        context.assertTrue(loader.loadDynamicDimension(collide, flatGenerator(server), createDimensionType(server)) != null, "first startup load of " + collide);
        Path marker;
        try {
            marker = Files.writeString(Files.createDirectories(dimensionDir(server, collide).toPath()).resolve("keep.txt"), "must survive");
        } catch (IOException e) {
            throw context.assertionException("test setup failed: " + e);
        }
        context.assertTrue(loader.loadDynamicDimension(collide, flatGenerator(server), createDimensionType(server)) == null, "a colliding startup load must be skipped");
        context.assertTrue(Files.isRegularFile(marker), "a skipped startup load must keep the files");
        context.assertTrue(loader.loadDynamicDimension(after, flatGenerator(server), createDimensionType(server)) != null, "loading continues after a skipped dimension");

        context.assertTrue(loader.loadDynamicDimension(failing, new FailingFlatLevelSource(flat), createDimensionType(server)) == null,
                "the startup loader reports a construction failure as null");
        assertNothingRegistered(context, server, failing);

        context.assertTrue(registry.createDynamicDimension(failing, new FailingFlatLevelSource(flat), createDimensionType(server)) == null,
                "the runtime API reports a construction failure as null");
        assertNothingRegistered(context, server, failing);
        context.runAfterDelay(1, () -> {
            assertNothingRegistered(context, server, failing);
            assertLoaded(context, server, collide);
            assertLoaded(context, server, after);
            context.assertTrue(registry.deleteDynamicDimension(collide, TO_OVERWORLD), "cleanup " + collide);
            context.assertTrue(registry.deleteDynamicDimension(after, TO_OVERWORLD), "cleanup " + after);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, collide);
                assertGone(context, server, after);
                context.succeed();
            });
        });
    }

    private static final class TestProperties extends DynamicDimensionProperties {
        private final int priority;

        TestProperties(int priority) {
            this.priority = priority;
        }

        @Override
        public int priority() {
            return this.priority;
        }

        @Override
        public Vector3f baseGravity() {
            return new Vector3f(0, -1, 0);
        }

        @Override
        public double basePressure() {
            return 1;
        }

        @Override
        public float universalDrag() {
            return 0;
        }

        @Override
        public Vector3f magneticNorth() {
            return new Vector3f(0, 0, -1);
        }
    }

    /**
     * Properties passed with a request that is then rejected (or fails) never replace or clear the properties of the
     * dimension that already owns the id; deleting the dimension clears them.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void propertiesSurviveRejectedRequests(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistryImpl registry = (DynamicDimensionRegistryImpl) DynamicDimensionRegistry.from(server);
        final Identifier id = id("props_16");
        final Identifier fresh = id("props_16b");
        final TestProperties p1 = new TestProperties(1);
        final TestProperties p2 = new TestProperties(2);
        deleteDir(context, dimensionDir(server, id));

        context.assertTrue(registry.createDynamicDimension(id, flatGenerator(server), createDimensionType(server), p1) != null, "create " + id + " with properties");
        context.assertTrue(registry.getDimensionProperties(key(id)) == p1, "properties should be set on creation");
        context.assertTrue(registry.createDynamicDimension(id, flatGenerator(server), createDimensionType(server), p2) == null, "a second create must be refused");
        context.assertTrue(registry.getDimensionProperties(key(id)) == p1, "a refused create must keep the existing properties");
        context.assertTrue(registry.loadDynamicDimension(id, flatGenerator(server), createDimensionType(server), p2) == null, "a second load must be refused");
        context.assertTrue(registry.getDimensionProperties(key(id)) == p1, "a refused load must keep the existing properties");

        // the default 5-argument loader method (used by third-party loaders) restores the previous value on failure
        DynamicDimensionLoadCallback.DynamicDimensionLoader throwing = (i, generator, type) -> {
            throw new IllegalStateException("deliberate loader failure");
        };
        for (Identifier target : List.of(id, fresh)) {
            try {
                throwing.loadDynamicDimension(target, flatGenerator(server), createDimensionType(server), p2, server);
                throw context.assertionException("the throwing loader should throw");
            } catch (IllegalStateException expected) {
                context.assertTrue(expected.getMessage().contains("deliberate"), "unexpected failure: " + expected);
            }
        }
        context.assertTrue(registry.getDimensionProperties(key(id)) == p1, "a failing loader must keep the existing properties");
        context.assertTrue(registry.getDimensionProperties(key(fresh)) == null, "a failing loader must not leave properties behind");

        context.assertTrue(registry.startupLoader().loadDynamicDimension(id, flatGenerator(server), createDimensionType(server), p2, server) == null,
                "the startup loader must reject an existing id");
        context.assertTrue(registry.getDimensionProperties(key(id)) == p1, "a rejected startup load must keep the existing properties");

        context.runAfterDelay(1, () -> {
            assertLoaded(context, server, id);
            context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "delete " + id);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, id);
                context.assertTrue(registry.getDimensionProperties(key(id)) == null, "deleting a dimension should clear its properties");
                context.succeed();
            });
        });
    }

    /**
     * The API refuses calls from other threads (with a clear message) before touching any state.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void offThreadCallsAreRejected(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistryImpl registry = (DynamicDimensionRegistryImpl) DynamicDimensionRegistry.from(server);
        final Identifier id = id("thread_18");
        final ChunkGenerator generator = flatGenerator(server);
        final DimensionType type = createDimensionType(server);
        final TestProperties properties = new TestProperties(0);
        final DynamicDimensionLoadCallback.DynamicDimensionLoader loader = registry.startupLoader();
        final Map<String, Supplier<Object>> calls = Map.of(
                "create", () -> registry.createDynamicDimension(id, generator, type),
                "create+properties", () -> registry.createDynamicDimension(id, generator, type, properties),
                "load", () -> registry.loadDynamicDimension(id, generator, type),
                "load+properties", () -> registry.loadDynamicDimension(id, generator, type, properties),
                "delete", () -> registry.deleteDynamicDimension(id, TO_OVERWORLD),
                "unload", () -> registry.unloadDynamicDimension(id, TO_OVERWORLD),
                "startup loader", () -> loader.loadDynamicDimension(id, generator, type),
                "setDimensionProperties", () -> {
                    registry.setDimensionProperties(key(id), properties);
                    return null;
                },
                "clearDimensionProperties", () -> {
                    registry.clearDimensionProperties(key(id));
                    return null;
                }
        );
        final List<String> failures = new ArrayList<>();
        Thread thread = new Thread(() -> calls.forEach((name, call) -> {
            try {
                call.get();
                failures.add(name + " was accepted off-thread");
            } catch (IllegalStateException e) {
                if (!e.getMessage().contains("server thread")) failures.add(name + " failed with an unexpected message: " + e.getMessage());
            } catch (Throwable t) {
                failures.add(name + " failed with " + t);
            }
        }), "dynamicdimensions-offthread-test");
        thread.start();
        try {
            thread.join(10_000);
        } catch (InterruptedException e) {
            throw context.assertionException("interrupted");
        }
        context.assertFalse(thread.isAlive(), "off-thread caller should finish");
        context.assertTrue(failures.isEmpty(), "off-thread calls: " + failures);
        context.assertFalse(registry.anyDimensionExists(id), "off-thread calls must not register anything");
        context.assertTrue(registry.getDimensionProperties(key(id)) == null, "off-thread calls must not set properties");
        context.runAfterDelay(1, () -> {
            context.assertFalse(registry.anyDimensionExists(id), "off-thread calls must not queue anything");
            context.succeed();
        });
    }

    /**
     * Dimension callbacks may use the registry: a listener that throws does not stop the others, and a listener of
     * the added event that deletes the new dimension and creates another one leaves everything consistent.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void callbacksMayReenterTheRegistry(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        TestHooks.reenterDeleteQueued = false;
        TestHooks.reenterCreated = false;
        context.assertTrue(TestHooks.create(server, TestHooks.REENTER_A) != null, "create " + TestHooks.REENTER_A);

        context.runAfterDelay(2, () -> {
            context.assertTrue(TestHooks.reenterDeleteQueued, "the added listener should be able to delete the new dimension");
            context.assertTrue(TestHooks.reenterCreated, "the added listener should be able to create another dimension");
            assertGone(context, server, TestHooks.REENTER_A);
            assertLoaded(context, server, TestHooks.REENTER_B);
            context.assertTrue(registry.deleteDynamicDimension(TestHooks.REENTER_B, TO_OVERWORLD), "cleanup " + TestHooks.REENTER_B);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, TestHooks.REENTER_B);
                context.succeed();
            });
        });
    }

    /**
     * A custom remover that throws, or that leaves the player in place, must not leave players in a removed level:
     * they get the default destination (a safe spot found by vanilla's spawn finder).
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void evacuationFallsBackForBadRemovers(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final Identifier id = id("evac_17");
        createAndCheck(context, server, id);

        context.runAfterDelay(1, () -> {
            assertLoaded(context, server, id);
            ServerLevel level = server.getLevel(key(id));
            FakePlayer thrower = FakePlayer.get(level, new GameProfile(UUID.nameUUIDFromBytes("dynamicdimensions-thrower".getBytes()), "dd_thrower"));
            FakePlayer stayer = FakePlayer.get(level, new GameProfile(UUID.nameUUIDFromBytes("dynamicdimensions-stayer".getBytes()), "dd_stayer"));
            for (FakePlayer player : List.of(thrower, stayer)) {
                player.snapTo(0.5, -60, 0.5);
                level.addNewPlayer(player);
            }
            PlayerRemover bad = (srv, player) -> {
                if (player == thrower) throw new IllegalStateException("deliberate remover failure");
                // otherwise: do nothing and leave the player behind
            };
            context.assertTrue(DynamicDimensionRegistry.from(server).deleteDynamicDimension(id, bad), "delete " + id);

            context.runAfterDelay(1, () -> {
                assertGone(context, server, id);
                ServerLevel overworld = server.overworld();
                for (FakePlayer player : List.of(thrower, stayer)) {
                    String name = player.getScoreboardName();
                    context.assertTrue(player.level() == overworld, name + " should be in the overworld, was in " + player.level().dimension());
                    context.assertTrue(overworld.players().contains(player), name + " should be tracked by the overworld");
                    context.assertTrue(!player.isRemoved() && player.isAlive(), name + " should be alive and in the world");
                    context.assertTrue(player.getY() >= overworld.getMinY(), name + " should not be below the world, y=" + player.getY());
                    context.assertTrue(overworld.noCollision(player), name + " should not be inside blocks at " + player.blockPosition());
                    overworld.removePlayerImmediately(player, Entity.RemovalReason.DISCARDED);
                }
                context.succeed();
            });
        });
    }

    /**
     * The client-side mirror (pure registry operations): a full sync rebuilds a diverged tail in the server's order and
     * rebinds entries whose order matches but whose definition changed, a create over a known (retired) id rebinds it
     * in place, and an impossible sync throws before changing anything.
     */
    @GameTest
    public void dimensionTypeMirrorReconciles(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final Identifier a = id("mirror_a"), b = id("mirror_b"), c = id("mirror_c"), d = id("mirror_d");
        MappedRegistry<DimensionType> registry = new MappedRegistry<>(Registries.DIMENSION_TYPE, Lifecycle.stable());
        for (Identifier id : List.of(a, b, c)) {
            registry.register(ResourceKey.create(Registries.DIMENSION_TYPE, id), createDimensionType(server), RegistrationInfo.BUILT_IN);
        }
        registry.freeze();

        DimensionTypeMirror.applySync(registry, List.of(a, b, c), Map.of());
        context.assertValueEqual(DimensionTypeMirror.ids(registry), List.of(a, b, c), "a matching sync changes nothing");

        // b was removed and d added on the server while the client was not listening
        DimensionType newC = createDimensionType(server);
        DimensionTypeMirror.applySync(registry, List.of(a, c, d), Map.of(c, newC, d, createDimensionType(server)));
        context.assertValueEqual(DimensionTypeMirror.ids(registry), List.of(a, c, d), "sync should rebuild the tail in server order");
        context.assertTrue(registry.getValue(c) == newC, "re-registered entries should use the server's definition");
        context.assertValueEqual(registry.getId(registry.getValue(d)), 2, "raw id of d");

        DimensionType oldA = registry.getValue(a);
        DimensionType notApplied = createDimensionType(server);
        try {
            DimensionTypeMirror.applySync(registry, List.of(a, d), Map.of(a, notApplied));
            throw context.assertionException("a sync that moves d without its definition must fail");
        } catch (IllegalStateException expected) {
            context.assertValueEqual(DimensionTypeMirror.ids(registry), List.of(a, c, d), "a failed sync must not change the registry");
            context.assertTrue(registry.getValue(a) == oldA, "a failed sync must not rebind matching entries");
        }

        // same ids in the same order, but the server replaced the definition of c (e.g. a different height)
        DimensionType redefinedC = createDimensionType(server);
        Holder.Reference<DimensionType> holderC = registry.get(c).orElseThrow();
        DimensionTypeMirror.applySync(registry, List.of(a, c, d), Map.of(c, redefinedC));
        context.assertValueEqual(DimensionTypeMirror.ids(registry), List.of(a, c, d), "a definition-only sync keeps the order");
        context.assertTrue(registry.getValue(c) == redefinedC && holderC.value() == redefinedC, "a definition-only sync rebinds c in place");
        context.assertValueEqual(registry.getId(redefinedC), 1, "raw id of the rebound c");
        context.assertValueEqual(registry.getId(newC), -1, "the old definition of c is released");

        // a new dimension taking over a retired id
        DimensionType newD = createDimensionType(server);
        DimensionTypeMirror.applyCreate(registry, d, newD);
        DimensionTypeMirror.applyCreate(registry, d, newD);
        context.assertValueEqual(DimensionTypeMirror.ids(registry), List.of(a, c, d), "creating over a known id keeps the order");
        context.assertTrue(registry.getValue(d) == newD, "creating over a known id rebinds it");
        context.assertValueEqual(registry.getId(newD), 2, "raw id of the rebound d");
        try {
            DimensionTypeMirror.applyCreate(registry, a, newD);
            throw context.assertionException("one DimensionType instance must not be bound to two ids");
        } catch (IllegalStateException expected) {
            context.assertTrue(registry.getValue(a) == oldA, "a refused rebind must not change a");
        }
        context.succeed();
    }

    private static boolean hasRegionFile(File dir) {
        File[] files = new File(dir, "region").listFiles((d, name) -> name.endsWith(".mca"));
        return files != null && files.length > 0;
    }

    /** Creates {@code id}, places a block and saves it to disk, then runs {@code then} on the loaded level. */
    private static void createAndSave(GameTestHelper context, MinecraftServer server, Identifier id, java.util.function.Consumer<ServerLevel> then) {
        deleteDir(context, dimensionDir(server, id));
        createAndCheck(context, server, id);
        context.runAfterDelay(1, () -> {
            ServerLevel level = server.getLevel(key(id));
            context.assertTrue(level != null, "level " + id + " should be loaded");
            level.setBlock(BlockPos.ZERO, Blocks.REDSTONE_LAMP.defaultBlockState(), 3);
            level.save(null, true, false);
            context.assertTrue(hasRegionFile(dimensionDir(server, id)), id + " should have region files after saving");
            then.accept(level);
        });
    }

    /**
     * A chunk system that does not finish flushing in time aborts the removal: the dimension stays loaded and keeps its
     * files and blocks.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void flushTimeoutKeepsDimension(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier id = id("fault_flush_21");
        createAndSave(context, server, id, level -> {
            // removals requested during a tick run when the levels have been ticked
            TestHooks.stuckChunkSystems.add(key(id));
            context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "queue delete " + id);
            context.runAfterDelay(1, () -> {
                TestHooks.stuckChunkSystems.remove(key(id));
                assertLoaded(context, server, id);
                context.assertTrue(server.getLevel(key(id)) == level, "the same level should stay loaded after a flush timeout");
                context.assertTrue(hasRegionFile(dimensionDir(server, id)), "the files of " + id + " must survive");
                context.assertTrue(level.getBlockState(BlockPos.ZERO).is(Blocks.REDSTONE_LAMP), "saved blocks must survive");
                context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "delete " + id + " once the chunk system is idle");
                context.runAfterDelay(1, () -> {
                    assertGone(context, server, id);
                    context.assertFalse(dimensionDir(server, id).exists(), "deleted dimension " + id + " should have no directory");
                    context.succeed();
                });
            });
        });
    }

    /**
     * A chunk write that fails (vanilla only logs it) aborts the removal: nothing is deleted and the dimension stays
     * loaded.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void writeFailureKeepsDimension(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier id = id("fault_write_21");
        final BlockPos changed = new BlockPos(1, 0, 1);
        final TestHooks.FailingChunk failing = new TestHooks.FailingChunk(key(id), ChunkPos.containing(changed));
        createAndSave(context, server, id, level -> {
            level.setBlock(changed, Blocks.DIAMOND_BLOCK.defaultBlockState(), 3);
            TestHooks.failingChunkWrites.add(failing);
            context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "queue delete " + id);
            context.runAfterDelay(1, () -> {
                TestHooks.failingChunkWrites.remove(failing);
                assertLoaded(context, server, id);
                context.assertTrue(server.getLevel(key(id)) == level, "the same level should stay loaded after a failed write");
                context.assertTrue(hasRegionFile(dimensionDir(server, id)), "the files of " + id + " must survive");
                context.assertTrue(level.getBlockState(BlockPos.ZERO).is(Blocks.REDSTONE_LAMP), "saved blocks must survive");
                context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "delete " + id + " once writes work");
                context.runAfterDelay(1, () -> {
                    assertGone(context, server, id);
                    context.succeed();
                });
            });
        });
    }

    /**
     * A failure to close the region files (vanilla only logs it) quarantines the dimension: it is unloaded, but its
     * registry entries and files are kept and the id cannot be reused.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void closeFailureQuarantinesDimension(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier id = id("fault_close_21");
        createAndSave(context, server, id, level -> {
            TestHooks.failingCloses.add(key(id));
            context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "queue delete " + id);
            context.runAfterDelay(1, () -> {
                TestHooks.failingCloses.remove(key(id));
                context.assertTrue(server.getLevel(key(id)) == null, "the closed level is no longer loaded");
                context.assertTrue(((DynamicDimensionRegistryImpl) registry).isQuarantined(key(id)), id + " should be quarantined");
                context.assertTrue(registry.anyDimensionExists(id), id + " stays registered (quarantined)");
                context.assertFalse(registry.canCreateDimension(id), "a quarantined id must not be reused");
                context.assertTrue(server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM).containsKey(id), "the level stem of " + id + " is kept");
                context.assertTrue(hasRegionFile(dimensionDir(server, id)), "the files of " + id + " must survive");
                context.succeed();
            });
        });
    }

    /**
     * A {@code DimensionRemovedCallback} (or a level UNLOAD listener) that moves a player into the dimension being
     * removed does not leave them in a closed level: the removal moves them out again.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void playersMovedInByRemovalCallbacksAreEvacuated(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final Identifier id = id("callback_22");
        createAndCheck(context, server, id);
        context.runAfterDelay(1, () -> {
            ServerLevel level = server.getLevel(key(id));
            FakePlayer intruder = FakePlayer.get(level, new GameProfile(UUID.nameUUIDFromBytes("dynamicdimensions-intruder".getBytes()), "dd_intruder"));
            TestHooks.removalHooks.put(id, removed -> {
                intruder.snapTo(0.5, -60, 0.5);
                removed.addNewPlayer(intruder);
            });
            context.assertTrue(DynamicDimensionRegistry.from(server).deleteDynamicDimension(id, TO_OVERWORLD), "delete " + id);
            context.runAfterDelay(1, () -> {
                context.assertFalse(TestHooks.removalHooks.containsKey(id), "the removal callback should have run");
                assertGone(context, server, id);
                context.assertTrue(intruder.level() == server.overworld(), "the intruder should be in the overworld, was in " + intruder.level().dimension());
                context.assertTrue(!level.players().contains(intruder), "the removed level must not track the intruder");
                server.overworld().removePlayerImmediately(intruder, Entity.RemovalReason.DISCARDED);
                context.succeed();
            });
        });
    }

    /**
     * Deletion never reaches data that validation did not check: a tree deeper than validation inspects, and a link
     * inside the directory, make the deletion refuse (the dimension is still removed, its files are kept). Links on
     * the way to the directory and non-portable names (trailing dots, empty segments) are refused up front.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void deletionStaysInsideCheckedStorage(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier deep = id("deep_19");
        final Identifier linked = id("linkin_19");
        final Identifier viaNamespace = Identifier.fromNamespaceAndPath("ddtest_link_ns", "inner");

        for (Identifier bad : List.of(id("trail_19."), id("trail_19./x"), Identifier.fromNamespaceAndPath("ddtest_dot.", "x"))) {
            context.assertFalse(registry.canCreateDimension(bad), bad + " (trailing dot) must be refused");
            context.assertTrue(TestHooks.create(server, bad) == null, "creating " + bad + " must fail");
        }
        Identifier emptyNamespace = Identifier.tryBuild("", "empty_19");
        if (emptyNamespace != null) {
            context.assertFalse(registry.canCreateDimension(emptyNamespace), "an empty namespace must be refused");
        }

        Path outside;
        Path nsLink = dimensionDir(server, viaNamespace).toPath().getParent();
        try {
            outside = Files.createTempDirectory("dynamicdimensions-outside");
            Files.writeString(outside.resolve("keep.txt"), "must survive");
            Files.deleteIfExists(nsLink);
            Files.createDirectories(nsLink.getParent());
            Files.createSymbolicLink(nsLink, outside);
        } catch (IOException e) {
            throw context.assertionException("test setup failed: " + e);
        }
        final Path target = outside;
        try {
            context.assertFalse(registry.canCreateDimension(viaNamespace), "a dimension below a symlinked namespace folder must be refused");
            context.assertTrue(TestHooks.create(server, viaNamespace) == null, "creating below a symlinked namespace folder must fail");
        } finally {
            try {
                Files.deleteIfExists(nsLink);
            } catch (IOException ignored) {
            }
        }
        context.assertTrue(Files.isRegularFile(target.resolve("keep.txt")), "data behind the namespace link must survive");

        deleteDir(context, dimensionDir(server, deep));
        deleteDir(context, dimensionDir(server, linked));
        createAndCheck(context, server, deep);
        createAndCheck(context, server, linked);
        context.runAfterDelay(1, () -> {
            Path deepFile;
            Path link = dimensionDir(server, linked).toPath().resolve("link");
            try {
                Path d = dimensionDir(server, deep).toPath();
                for (int i = 0; i < 40; i++) d = d.resolve("d" + i);
                deepFile = Files.writeString(Files.createDirectories(d).resolve("deep.txt"), "must survive");
                Files.createDirectories(link.getParent());
                Files.createSymbolicLink(link, target);
            } catch (IOException e) {
                throw context.assertionException("test setup failed: " + e);
            }
            context.assertTrue(registry.deleteDynamicDimension(deep, TO_OVERWORLD), "queue delete " + deep);
            context.assertTrue(registry.deleteDynamicDimension(linked, TO_OVERWORLD), "queue delete " + linked);
            context.runAfterDelay(1, () -> {
                try {
                    // the dimensions are removed, but their files are not deleted
                    context.assertTrue(server.getLevel(key(deep)) == null && !registry.anyDimensionExists(deep), deep + " should be removed");
                    context.assertFalse(registry.canCreateDimension(deep), "the kept, unverifiable directory of " + deep + " must not be reused");
                    context.assertTrue(server.getLevel(key(linked)) == null && !registry.anyDimensionExists(linked), linked + " should be removed");
                    // the kept directory still contains the link: loading or creating there is refused until it is gone
                    context.assertFalse(registry.canCreateDimension(linked), "the kept directory of " + linked + " contains a link and must not be reused");
                    context.assertTrue(Files.isRegularFile(deepFile), "data below the depth limit must survive");
                    context.assertTrue(dimensionDir(server, deep).isDirectory(), "the directory of " + deep + " must be kept");
                    context.assertTrue(Files.isSymbolicLink(link), "the link must survive");
                    context.assertTrue(Files.isRegularFile(target.resolve("keep.txt")), "data behind the link must survive");
                } finally {
                    // vanilla refuses to start a world that contains symlinks: always remove the link
                    try {
                        Files.deleteIfExists(link);
                        FileUtils.deleteDirectory(target.toFile());
                    } catch (IOException e) {
                        Constants.LOGGER.error("test cleanup failed", e);
                    }
                    deleteDir(context, dimensionDir(server, deep));
                    deleteDir(context, dimensionDir(server, linked));
                }
                context.assertTrue(registry.canCreateDimension(deep), deep + " should be creatable once its directory is gone");
                assertGone(context, server, linked);
                context.succeed();
            });
        });
    }

    // ---------------------------------------------------------------- third review pass

    /**
     * Saved data written asynchronously before the removal (an autosave, here a dirty raids file whose write is held
     * back) is waited for: {@code ServerLevel#save} does not wait for it because nothing is dirty any more.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void queuedSavedDataWriteIsAwaited(@NotNull GameTestHelper context) {
        assertRemovalWaitsForSavedData(context, id("saved_wait_31"), false);
    }

    @GameTest(maxTicks = MAX_TICKS)
    public void savedDataQueuedByRemovalCallbackIsAwaited(@NotNull GameTestHelper context) {
        assertRemovalWaitsForSavedData(context, id("callback_saved_wait_31"), true);
    }

    private static void assertRemovalWaitsForSavedData(GameTestHelper context, Identifier id, boolean duringRemoval) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        createAndSave(context, server, id, level -> {
            TestHooks.SavedDataGate gate = new TestHooks.SavedDataGate();
            Runnable queue = () -> {
                TestHooks.savedDataGates.put(level.getDataStorage(), gate);
                level.getRaids().setDirty();
                level.getDataStorage().scheduleSave();
            };
            if (duringRemoval) {
                TestHooks.removalHooks.put(id, removed -> queue.run());
            } else {
                queue.run();
            }
            Thread releaser = new Thread(() -> {
                try {
                    if (gate.entered.await(10, TimeUnit.SECONDS)) Thread.sleep(500);
                } catch (InterruptedException ignored) {
                } finally {
                    gate.release.countDown();
                }
            }, "dynamicdimensions-test-releaser");
            releaser.setDaemon(true);
            releaser.start();
            context.assertTrue(registry.unloadDynamicDimension(id, TO_OVERWORLD), "queue unload " + id);
            context.runAfterDelay(1, () -> {
                // the write is held for 500 ms after it started, longer than a tick: it can only have completed by now
                // if the removal waited for it
                boolean written = gate.completed;
                TestHooks.removalHooks.remove(id);
                TestHooks.savedDataGates.remove(level.getDataStorage());
                gate.release.countDown();
                context.assertTrue(gate.entered.getCount() == 0, "the held raids write should have started");
                context.assertTrue(server.getLevel(key(id)) == null, id + " should be unloaded once its write finished");
                context.assertTrue(written, "the queued saved data write must finish before the dimension is dropped");
                context.assertTrue(new File(dimensionDir(server, id), "data/minecraft/raids.dat").isFile(), "the raids data should be on disk");
                deleteDir(context, dimensionDir(server, id));
                context.succeed();
            });
        });
    }

    @GameTest(maxTicks = MAX_TICKS)
    public void failedChunkSerializationBlocksRemovalUntilRewritten(@NotNull GameTestHelper context) {
        MinecraftServer server = context.getLevel().getServer();
        DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        Identifier id = id("failed_serialize_31");
        ChunkPos failed = new ChunkPos(80, 80);
        ChunkPos unrelated = new ChunkPos(81, 80);
        createAndSave(context, server, id, level -> {
            IOWorker worker = (IOWorker) level.getChunkSource().chunkMap.chunkScanner();
            IllegalStateException failure = new IllegalStateException("deliberate test chunk serialization failure");
            var olderData = new CompletableFuture<CompoundTag>().orTimeout(5, TimeUnit.SECONDS);
            var olderWrite = worker.store(failed, olderData::join);
            var failedWrite = worker.store(failed, () -> {
                throw failure;
            });
            // Both stores are queued before the worker can process the earlier snapshot.
            olderData.complete(new CompoundTag());
            Throwable cause = failedWrite.orTimeout(5, TimeUnit.SECONDS).handle((ignored, error) -> error).join();
            context.assertTrue(cause == failure || (cause != null && cause.getCause() == failure),
                    "the write future must report the serialization failure");
            olderWrite.orTimeout(5, TimeUnit.SECONDS).join();
            worker.store(unrelated, new CompoundTag()).join();
            context.assertTrue(registry.unloadDynamicDimension(id, TO_OVERWORLD), "queue unload " + id);
            context.runAfterDelay(1, () -> {
                context.assertTrue(server.getLevel(key(id)) == level, "older or unrelated writes must not clear the serialization failure");
                worker.store(failed, new CompoundTag()).join();
                context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "retry after a matching successful write");
                context.runAfterDelay(1, () -> {
                    assertGone(context, server, id);
                    context.succeed();
                });
            });
        });
    }

    /**
     * A saved data write that failed before the removal aborts it while the data cannot be written again; once it
     * can, the removal writes it and proceeds.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void failedSavedDataWriteAbortsRemoval(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier id = id("saved_fail_31");
        createAndSave(context, server, id, level -> {
            TestHooks.SavedDataGate gate = new TestHooks.SavedDataGate();
            gate.fail = true;
            gate.release.countDown();
            TestHooks.savedDataGates.put(level.getDataStorage(), gate);
            level.getRaids().setDirty();
            level.getDataStorage().scheduleSave().join();
            context.assertFalse(LevelStorageGuard.of(level).failures().isEmpty(), "the failed raids write should be recorded");
            context.assertTrue(registry.unloadDynamicDimension(id, TO_OVERWORLD), "queue unload " + id);
            context.runAfterDelay(1, () -> {
                TestHooks.savedDataGates.remove(level.getDataStorage());
                context.assertTrue(server.getLevel(key(id)) == level, id + " must stay loaded while its saved data cannot be written");
                context.assertFalse(((DynamicDimensionRegistryImpl) registry).isQuarantined(key(id)), id + " must not be quarantined");
                context.assertTrue(registry.unloadDynamicDimension(id, TO_OVERWORLD), "queue unload " + id + " once writes work");
                context.runAfterDelay(1, () -> {
                    context.assertTrue(server.getLevel(key(id)) == null, id + " should be unloaded after the rewrite");
                    context.assertTrue(new File(dimensionDir(server, id), "data/minecraft/raids.dat").isFile(), "the raids data should have been written again");
                    deleteDir(context, dimensionDir(server, id));
                    context.succeed();
                });
            });
        });
    }

    /**
     * A failed chunk write stays outstanding after a later, unrelated successful write (vanilla marks the chunk saved
     * before writing it, so it is never saved again): the removal refuses until the retained chunk data is rewritten,
     * and the rewritten chunk is on disk afterwards.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void failedChunkWriteBlocksRemovalUntilRewritten(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier id = id("chunk_fail_31");
        final BlockPos inA = new BlockPos(1, 0, 1);
        final BlockPos inB = new BlockPos(40, 0, 1);
        final TestHooks.FailingChunk failing = new TestHooks.FailingChunk(key(id), ChunkPos.containing(inA));
        createAndSave(context, server, id, level -> {
            TestHooks.failingChunkWrites.add(failing);
            level.setBlock(inA, Blocks.DIAMOND_BLOCK.defaultBlockState(), 3);
            saveIgnoringFailures(level); // chunk A fails (vanilla logs it; a flush waiting for it may throw)
            level.setBlock(inB, Blocks.GOLD_BLOCK.defaultBlockState(), 3);
            saveIgnoringFailures(level); // chunk B is written; chunk A was marked saved and is not written again
            context.assertFalse(LevelStorageGuard.of(level).failures().isEmpty(), "the failed write of chunk A must stay outstanding after a later successful write");
            context.assertTrue(registry.unloadDynamicDimension(id, TO_OVERWORLD), "queue unload " + id);
            context.runAfterDelay(1, () -> {
                context.assertTrue(server.getLevel(key(id)) == level, id + " must stay loaded while chunk A cannot be written");
                context.assertFalse(((DynamicDimensionRegistryImpl) registry).isQuarantined(key(id)), id + " must not be quarantined");
                TestHooks.failingChunkWrites.remove(failing);
                context.assertTrue(registry.unloadDynamicDimension(id, TO_OVERWORLD), "queue unload " + id + " once writes work");
                context.runAfterDelay(1, () -> {
                    context.assertTrue(server.getLevel(key(id)) == null, id + " should be unloaded after chunk A was rewritten");
                    ServerLevel reloaded = registry.loadDynamicDimension(id, flatGenerator(server), createDimensionType(server));
                    context.assertTrue(reloaded != null, "reload " + id);
                    context.runAfterDelay(1, () -> {
                        ServerLevel loaded = server.getLevel(key(id));
                        context.assertTrue(loaded != null, id + " should be loaded again");
                        context.assertTrue(loaded.getBlockState(inA).is(Blocks.DIAMOND_BLOCK), "the rewritten chunk A must contain the block placed before the failure");
                        context.assertTrue(loaded.getBlockState(inB).is(Blocks.GOLD_BLOCK), "chunk B must be saved");
                        context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "cleanup " + id);
                        context.runAfterDelay(1, () -> {
                            assertGone(context, server, id);
                            context.succeed();
                        });
                    });
                });
            });
        });
    }

    /**
     * Ids of other dimensions are compared by the directory they really use: a level stem registered (by another mod
     * or a datapack) under a non-canonical id ({@code .}, {@code ..}, a trailing dot) still owns that directory, and
     * a retired (removed) dimension's directory is not nested into.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void aliasedStorageIdsConflict(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Registry<LevelStem> stems = server.registryAccess().lookupOrThrow(Registries.LEVEL_STEM);
        final Holder<DimensionType> overworldType = server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(BuiltinDimensionTypes.OVERWORLD);
        final Map<Identifier, Identifier> aliases = Map.of(
                id("alias_31/./y"), id("alias_31/y"),
                id("alias2_31/q/../y"), id("alias2_31/y"),
                id("alias3_31//y"), id("alias3_31/y"),
                id("alias4_31/y."), id("alias4_31/y"));
        List<Identifier> registered = new ArrayList<>();
        try {
            for (Map.Entry<Identifier, Identifier> alias : aliases.entrySet()) {
                RegistryUtil.registerUnfreeze(stems, alias.getKey(), new LevelStem(overworldType, flatGenerator(server)));
                registered.add(alias.getKey());
                Identifier canonical = alias.getValue();
                context.assertFalse(registry.canCreateDimension(canonical), canonical + " must conflict with the stem " + alias.getKey());
                context.assertTrue(TestHooks.create(server, canonical) == null, "creating " + canonical + " must fail");
                context.assertTrue(registry.loadDynamicDimension(canonical, flatGenerator(server), createDimensionType(server)) == null, "loading " + canonical + " must fail");
                Identifier inside = canonical.withSuffix("/z");
                context.assertFalse(registry.canCreateDimension(inside), inside + " must not be created inside the directory of " + alias.getKey());
                Identifier above = Identifier.fromNamespaceAndPath(canonical.getNamespace(), canonical.getPath().substring(0, canonical.getPath().indexOf('/')));
                context.assertFalse(registry.canCreateDimension(above), above + " must not contain the directory of " + alias.getKey());
            }
        } finally {
            for (Identifier alias : registered) RegistryUtil.unregister(stems, alias);
        }
        context.assertTrue(registry.canCreateDimension(id("alias_31/y")), "alias_31/y is free once the aliasing stem is gone");

        Identifier linked = id("known_link_alias_31");
        Identifier owner = id("known_link_owner_31");
        Path link = dimensionDir(server, linked).toPath();
        Path ownerDir = dimensionDir(server, owner).toPath();
        try {
            Files.createDirectories(ownerDir);
            Path marker = Files.writeString(ownerDir.resolve("marker"), "keep");
            Files.createSymbolicLink(link, ownerDir.toAbsolutePath());
            RegistryUtil.registerUnfreeze(stems, linked, new LevelStem(overworldType, flatGenerator(server)));
            context.assertTrue(TestHooks.create(server, owner) == null, "a registered dimension already uses this directory through a link");
            context.assertTrue(Files.isRegularFile(marker), "the shared directory must not be deleted");
        } catch (IOException e) {
            throw context.assertionException("test setup failed: " + e);
        } finally {
            RegistryUtil.unregister(stems, linked);
            try {
                Files.deleteIfExists(link);
            } catch (IOException e) {
                throw context.assertionException("test cleanup failed: " + e);
            }
            deleteDir(context, ownerDir.toFile());
        }

        // a retired dimension: its own id can be reused, but nothing may nest into or around its directory
        final Identifier retired = id("retired_31");
        createAndCheck(context, server, retired);
        context.runAfterDelay(1, () -> {
            context.assertTrue(registry.deleteDynamicDimension(retired, TO_OVERWORLD), "delete " + retired);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, retired);
                context.assertTrue(((DynamicDimensionRegistryImpl) registry).isTypeRetired(retired), retired + " should be retired");
                context.assertFalse(registry.canCreateDimension(retired.withSuffix("/x")), "a dimension must not be created inside a retired dimension's directory");
                context.succeed();
            });
        });
    }

    /**
     * The whole storage tree is verified before a dimension is loaded or created: a linked data folder ({@code region})
     * or a link inside one ({@code entities}, {@code data}) refuses the load and keeps everything.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void linkedDataFoldersAreRefused(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier region = id("link_region_31");
        final Identifier entities = id("link_entities_31");
        final Identifier data = id("link_data_31");
        List<Path> links = new ArrayList<>();
        Path target = null;
        try {
            target = Files.createTempDirectory("dynamicdimensions-data-link");
            Path keep = Files.writeString(target.resolve("r.0.0.mca"), "must survive");

            Path regionDir = dimensionDir(server, region).toPath();
            deleteDir(context, regionDir.toFile());
            Files.createDirectories(regionDir);
            links.add(Files.createSymbolicLink(regionDir.resolve("region"), target));

            Path entitiesDir = dimensionDir(server, entities).toPath();
            deleteDir(context, entitiesDir.toFile());
            Files.createDirectories(entitiesDir.resolve("entities"));
            links.add(Files.createSymbolicLink(entitiesDir.resolve("entities/r.0.0.mca"), keep));

            Path dataDir = dimensionDir(server, data).toPath();
            deleteDir(context, dataDir.toFile());
            Files.createDirectories(dataDir.resolve("data"));
            Files.writeString(dataDir.resolve("data/plain.dat"), "plain file");
            links.add(Files.createSymbolicLink(dataDir.resolve("data/raids.dat"), keep));

            for (Identifier id : List.of(region, entities, data)) {
                context.assertFalse(registry.canCreateDimension(id), id + " must be refused: its storage tree contains a link");
                context.assertTrue(registry.loadDynamicDimension(id, flatGenerator(server), createDimensionType(server)) == null, "loading " + id + " must fail");
                context.assertTrue(TestHooks.create(server, id) == null, "creating " + id + " must fail");
                context.assertFalse(registry.anyDimensionExists(id), "refused " + id + " must not register anything");
            }
            for (Path link : links) context.assertTrue(Files.isSymbolicLink(link), "the link " + link + " must be kept");
            context.assertTrue(Files.isRegularFile(keep), "the data behind the links must survive");
            context.assertTrue(Files.isRegularFile(dataDir.resolve("data/plain.dat")), "the dimension's own data must be kept");
        } catch (IOException e) {
            throw context.assertionException("test setup failed: " + e);
        } finally {
            // vanilla refuses to start a world that contains symlinks: always remove them
            for (Path link : links) {
                try {
                    Files.deleteIfExists(link);
                } catch (IOException ignored) {
                }
            }
            try {
                if (target != null) FileUtils.deleteDirectory(target.toFile());
            } catch (IOException ignored) {
            }
            deleteDir(context, dimensionDir(server, region));
            deleteDir(context, dimensionDir(server, entities));
            deleteDir(context, dimensionDir(server, data));
        }
        context.assertTrue(registry.canCreateDimension(region), region + " is free once the link is gone");
        context.succeed();
    }

    /**
     * Network threads encode dimension type holders (login, respawn) while the server thread rebinds retired entries:
     * the encoded raw id never changes and encoding never fails.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void rebindDoesNotRaceHolderEncoding(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final Identifier id = id("rebind_race_31");
        final Registry<DimensionType> types = server.registryAccess().lookupOrThrow(Registries.DIMENSION_TYPE);
        createAndCheck(context, server, id);
        context.runAfterDelay(1, () -> {
            Holder.Reference<DimensionType> holder = types.getOrThrow(ResourceKey.create(Registries.DIMENSION_TYPE, id));
            DimensionType original = holder.value();
            int expected = types.getId(original);
            DimensionType[] copies = {createDimensionType(server), createDimensionType(server)};
            AtomicBoolean stop = new AtomicBoolean();
            AtomicInteger encoded = new AtomicInteger();
            AtomicReference<String> failure = new AtomicReference<>();
            Thread encoder = new Thread(() -> {
                while (!stop.get() && failure.get() == null) {
                    RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), server.registryAccess());
                    try {
                        DimensionType.STREAM_CODEC.encode(buf, holder);
                        int id1 = VarInt.read(buf);
                        if (id1 != expected) failure.compareAndSet(null, "encoded raw id " + id1 + ", expected " + expected);
                        encoded.incrementAndGet();
                    } catch (RuntimeException e) {
                        failure.compareAndSet(null, e.toString());
                    } finally {
                        buf.release();
                    }
                }
            }, "dynamicdimensions-test-encoder");
            encoder.setDaemon(true);
            encoder.start();
            try {
                for (int i = 0; i < 20_000 && failure.get() == null; i++) {
                    DimensionTypeMirror.rebind(types, id, copies[i & 1]);
                }
            } finally {
                stop.set(true);
                try {
                    encoder.join(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                DimensionTypeMirror.rebind(types, id, original);
            }
            context.assertTrue(failure.get() == null, "holder encoding raced the rebind: " + failure.get());
            context.assertTrue(encoded.get() > 0, "the encoder should have run");
            context.assertValueEqual(types.getId(original), expected, "raw id after rebinding back");
            assertLoaded(context, server, id);
            context.assertTrue(registry.deleteDynamicDimension(id, TO_OVERWORLD), "cleanup " + id);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, id);
                context.succeed();
            });
        });
    }

    /**
     * New dimension type ids are refused once the join-time sync payload would exceed its budget (retired types keep
     * their entry until a restart); reusing a retired id keeps its slot and is still allowed.
     */
    @GameTest(maxTicks = MAX_TICKS)
    public void syncBudgetLimitsNewTypeIds(@NotNull GameTestHelper context) {
        final MinecraftServer server = context.getLevel().getServer();
        final DynamicDimensionRegistry registry = DynamicDimensionRegistry.from(server);
        final DynamicDimensionRegistryImpl impl = (DynamicDimensionRegistryImpl) registry;
        final Identifier a = id("budget_a_31");
        final Identifier b = id("budget_b_31");
        deleteDir(context, dimensionDir(server, a));
        // everything runs synchronously, so tests running in parallel never see the lowered budget
        DimensionType typeA = createDimensionType(server);
        int previous = DynamicDimensionRegistryImpl.setSyncBudgetBytes(impl.estimateSyncSize(a, typeA));
        try {
            context.assertTrue(registry.createDynamicDimension(a, flatGenerator(server), typeA) != null, a + " fits the budget exactly");
            context.assertFalse(registry.canCreateDimension(b), "a new id over the budget must be refused");
            context.assertTrue(TestHooks.create(server, b) == null, "creating " + b + " over the budget must fail");
            context.assertFalse(registry.anyDimensionExists(b), "the refused " + b + " must not register anything");
        } finally {
            DynamicDimensionRegistryImpl.setSyncBudgetBytes(previous);
        }
        context.runAfterDelay(1, () -> {
            assertLoaded(context, server, a);
            context.assertTrue(registry.deleteDynamicDimension(a, TO_OVERWORLD), "delete " + a);
            context.runAfterDelay(1, () -> {
                assertGone(context, server, a);
                int before = DynamicDimensionRegistryImpl.setSyncBudgetBytes(impl.estimateSyncSize(b, null) - 1);
                try {
                    context.assertFalse(registry.canCreateDimension(b), "a new id over the budget must be refused");
                    context.assertTrue(registry.canCreateDimension(a), "the retired id " + a + " keeps its slot and may be reused");
                    context.assertTrue(registry.createDynamicDimension(a, flatGenerator(server), createDimensionType(server)) != null, "reusing " + a + " over the budget");
                } finally {
                    DynamicDimensionRegistryImpl.setSyncBudgetBytes(before);
                }
                context.runAfterDelay(1, () -> {
                    assertLoaded(context, server, a);
                    context.assertTrue(registry.deleteDynamicDimension(a, TO_OVERWORLD), "cleanup " + a);
                    context.runAfterDelay(1, () -> {
                        assertGone(context, server, a);
                        context.succeed();
                    });
                });
            });
        });
    }

    private static void saveIgnoringFailures(ServerLevel level) {
        try {
            level.save(null, true, false);
        } catch (RuntimeException e) {
            Constants.LOGGER.info("expected save failure in {}: {}", level.dimension().identifier(), e.toString());
        }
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
