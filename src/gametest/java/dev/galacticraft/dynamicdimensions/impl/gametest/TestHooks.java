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

import dev.galacticraft.dynamicdimensions.api.DynamicDimensionRegistry;
import dev.galacticraft.dynamicdimensions.api.PlayerRemover;
import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.command.DynamicDimensionsCommands;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/**
 * Shared state between the test entrypoints, the test-only mixins and the tests. The client GameTest's dedicated server
 * runs in the same JVM, so these statics are seen by both sides.
 */
@ApiStatus.Internal
public final class TestHooks {
    /** Added callbacks of this dimension throw from one listener, then delete it and create {@link #REENTER_B} from another. */
    public static final Identifier REENTER_A = id("reenter_a");
    public static final Identifier REENTER_B = id("reenter_b");
    public static volatile boolean reenterDeleteQueued;
    public static volatile boolean reenterCreated;

    /** When a dimension with id {@code nestedParent} is added, a listener creates {@code nestedChild}. */
    public static volatile @Nullable Identifier nestedParent;
    public static volatile @Nullable Identifier nestedChild;
    public static volatile boolean nestedCreated;

    /** Run (once) on the server thread when the next joining player's {@code PrepareSpawnTask} has chosen a spawn level. */
    public static volatile @Nullable Consumer<MinecraftServer> onSpawnChosen;
    /**
     * Run (once) on the server thread when the next joining player finishes the configuration phase, right before
     * {@code PrepareSpawnTask.spawnPlayer} (after the spawn search completed).
     */
    public static volatile @Nullable Runnable beforeSpawnPlayer;
    /** Run (once) by a {@code ServerPlayConnectionEvents.JOIN} listener when the next player joins. */
    public static volatile @Nullable Consumer<MinecraftServer> onJoin;

    /** Fault injection (test mixins): region file writes of one chunk position of a dimension fail. */
    public record FailingChunk(ResourceKey<Level> dimension, ChunkPos pos) {}
    public static final Set<FailingChunk> failingChunkWrites = ConcurrentHashMap.newKeySet();

    /**
     * Fault injection (test mixin): saved data writes of one {@code SavedDataStorage} wait at their start until
     * {@link #release} is opened ({@link #entered} opens when the first one starts), and fail while {@link #fail} is set.
     * {@link #completed} records that one was written successfully.
     */
    public static final class SavedDataGate {
        public final CountDownLatch entered = new CountDownLatch(1);
        public final CountDownLatch release = new CountDownLatch(1);
        public volatile boolean fail;
        public volatile boolean completed;
    }

    /** Gates by {@code SavedDataStorage} (identity), so tests running in parallel do not interfere. */
    public static final Map<Object, SavedDataGate> savedDataGates = Collections.synchronizedMap(new IdentityHashMap<>());

    /** Fault injection (test mixins): closing the region files of these dimensions fails after the real close. */
    public static final Set<ResourceKey<Level>> failingCloses = ConcurrentHashMap.newKeySet();
    /** Fault injection (test mixins): the chunk systems of these dimensions always report pending work. */
    public static final Set<ResourceKey<Level>> stuckChunkSystems = ConcurrentHashMap.newKeySet();

    /** Run (once) by a {@code DimensionRemovedCallback} when the dimension with this id is removed. */
    public static final Map<Identifier, Consumer<ServerLevel>> removalHooks = new ConcurrentHashMap<>();

    private TestHooks() {}

    public static @NotNull Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(Constants.MOD_ID, path);
    }

    public static @NotNull ResourceKey<Level> key(Identifier id) {
        return ResourceKey.create(Registries.DIMENSION, id);
    }

    public static @NotNull FlatLevelSource flatGenerator(MinecraftServer server) {
        var access = server.registryAccess();
        return new FlatLevelSource(FlatLevelGeneratorSettings.getDefault(access.lookupOrThrow(Registries.BIOME),
                access.lookupOrThrow(Registries.STRUCTURE_SET), access.lookupOrThrow(Registries.PLACED_FEATURE)));
    }

    public static @Nullable ServerLevel create(MinecraftServer server, Identifier id) {
        return DynamicDimensionRegistry.from(server).createDynamicDimension(id, flatGenerator(server), DynamicDimensionsCommands.copyOverworldType(server.registryAccess()));
    }

    static void onJoin(MinecraftServer server) {
        Consumer<MinecraftServer> hook = onJoin;
        if (hook != null) {
            onJoin = null;
            hook.accept(server);
        }
    }

    static void onDimensionRemoved(ResourceKey<Level> key, ServerLevel level) {
        Consumer<ServerLevel> hook = removalHooks.remove(key.identifier());
        if (hook != null) hook.accept(level);
    }

    static void onDimensionAdded(ResourceKey<Level> key, ServerLevel level) {
        MinecraftServer server = level.getServer();
        if (key.identifier().equals(REENTER_A)) {
            reenterDeleteQueued = DynamicDimensionRegistry.from(server).deleteDynamicDimension(REENTER_A, PlayerRemover.DEFAULT);
            reenterCreated = create(server, REENTER_B) != null;
        }
        Identifier parent = nestedParent;
        Identifier child = nestedChild;
        if (parent != null && child != null && key.identifier().equals(parent)) {
            nestedParent = null;
            nestedCreated = create(server, child) != null;
        }
    }
}
