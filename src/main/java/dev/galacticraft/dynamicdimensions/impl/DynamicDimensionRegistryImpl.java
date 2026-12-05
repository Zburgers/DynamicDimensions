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
package dev.galacticraft.dynamicdimensions.impl;

import com.google.common.collect.ImmutableList;
import dev.galacticraft.dynamicdimensions.api.DynamicDimensionProperties;
import dev.galacticraft.dynamicdimensions.api.DynamicDimensionRegistry;
import dev.galacticraft.dynamicdimensions.api.PlayerRemover;
import dev.galacticraft.dynamicdimensions.api.event.DimensionAddedCallback;
import dev.galacticraft.dynamicdimensions.api.event.DimensionRemovedCallback;
import dev.galacticraft.dynamicdimensions.api.event.DynamicDimensionLoadCallback;
import dev.galacticraft.dynamicdimensions.impl.mixin.MinecraftServerAccessor;
import dev.galacticraft.dynamicdimensions.impl.network.DimensionTypeMirror;
import dev.galacticraft.dynamicdimensions.impl.network.S2CPackets;
import dev.galacticraft.dynamicdimensions.impl.registry.RegistryUtil;
import dev.galacticraft.dynamicdimensions.impl.storage.DimensionStorage;
import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerConnectionListener;
import net.minecraft.util.Util;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.WorldData;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Server-side state and lifecycle of dynamic dimensions.
 *
 * <p>All mutating operations must run on the server thread. Adding a level to / removing a level from the server's
 * level map is done through a FIFO queue of operations: an operation requested while the server is iterating its
 * levels ({@code tickChildren}) or while another operation (or one of its callbacks) is running is queued and runs
 * in order once it is safe (at the start of the next {@code tickChildren}, after the current operation, or when the
 * server stops).</p>
 */
@ApiStatus.Internal
public class DynamicDimensionRegistryImpl implements DynamicDimensionRegistry {
    /**
     * Upper bound on the chunk-system flush when unloading a level. Vanilla's shutdown loop is unbounded; here the
     * unload is aborted instead (the level stays loaded). A normal flush takes a few milliseconds.
     */
    static final long MAX_FLUSH_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final long FLUSH_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    /**
     * Upper bound on waiting for every connection's event loop to encode the packets queued before a registry entry
     * is removed (see {@link #networkBarrier()}).
     */
    private static final long NETWORK_BARRIER_NANOS = TimeUnit.SECONDS.toNanos(2);

    /**
     * Dynamic dimensions currently loaded on this server. Not persisted: in 26.2 the world-gen settings written to disk
     * are a snapshot taken at world load, so runtime stems never leak into {@code level.dat}. Consumers re-create their
     * dimensions on every start through {@link DynamicDimensionLoadCallback}.
     */
    private final @NotNull List<ResourceKey<Level>> dynamicDimensions = new ArrayList<>();
    /** Levels that are constructed and registered, but not yet added to the server's level map. */
    private final @NotNull Set<ResourceKey<Level>> pendingCreation = new LinkedHashSet<>();
    /** Levels with a queued removal. */
    private final @NotNull Set<ResourceKey<Level>> pendingRemoval = new LinkedHashSet<>();
    /**
     * Levels that were saved but failed to close. Their registry entries and files are kept (so raw ids and data stay
     * consistent) and the id cannot be reused until the server restarts.
     */
    private final @NotNull Set<ResourceKey<Level>> quarantined = new LinkedHashSet<>();
    /** Dimension type ids registered by this library (synced to joining players with their full definition). */
    private final @NotNull Set<Identifier> ownedTypes = new LinkedHashSet<>();
    private final @NotNull ArrayDeque<PendingOp> pendingOps = new ArrayDeque<>();
    private boolean tickingLevels = false;
    private int opDepth = 0;

    private final MinecraftServer server;
    private final Registry<DimensionType> dimTypes;
    private final Registry<LevelStem> stems;

    /**
     * Properties are stored for consumers but not applied by this library (the 1.21.1 Sable physics compat has no 26.2 target).
     */
    private final Map<ResourceKey<Level>, DynamicDimensionProperties> dimensionProperties = new ConcurrentHashMap<>();

    private sealed interface PendingOp permits AddLevel, RemoveLevel {}

    private record AddLevel(@NotNull ServerLevel level) implements PendingOp {}

    private record RemoveLevel(@NotNull ResourceKey<Level> key, @NotNull PlayerRemover remover, boolean removeFiles) implements PendingOp {}

    /**
     * Thrown when a dimension is rejected before any registry or storage work has been done.
     */
    public static final class DimensionRejectedException extends IllegalStateException {
        public DimensionRejectedException(String message) {
            super(message);
        }
    }

    public DynamicDimensionRegistryImpl(MinecraftServer server) {
        this.server = server;
        this.dimTypes = server.registries().compositeAccess().lookupOrThrow(Registries.DIMENSION_TYPE);
        this.stems = server.registries().compositeAccess().lookupOrThrow(Registries.LEVEL_STEM);
    }

    // ---------------------------------------------------------------- server hooks (MinecraftServerMixin)

    public void loadDynamicDimensions() {
        this.requireServerThread("Loading dynamic dimensions");
        DynamicDimensionLoadCallback.invoke(this.server, this.startupLoader());
        Constants.LOGGER.info("Loaded {} dynamic dimensions", this.dynamicDimensions.size());
    }

    /** {@code tickChildren} HEAD: apply queued operations, then block level-map changes while levels tick. */
    public void beginTickingLevels() {
        this.drainPendingOps();
        this.tickingLevels = true;
    }

    /** {@code tickChildren} RETURN. */
    public void endTickingLevels() {
        this.tickingLevels = false;
    }

    /** {@code stopServer} HEAD: queued levels are added (so vanilla saves and closes them) and queued removals run. */
    public void onServerStopping() {
        this.tickingLevels = false;
        try {
            this.drainPendingOps();
        } catch (RuntimeException e) {
            Constants.LOGGER.error("Failed to apply pending dynamic dimension operations while stopping", e);
        }
    }

    /**
     * Sends the complete, ordered dimension type registry to a player that is entering the play phase, so that
     * dimensions created or removed while the player was in the configuration phase are reconciled before the login
     * packet (which references dimension types by raw id) is decoded.
     */
    public void syncJoiningPlayer(@NotNull ServerPlayer player) {
        List<Identifier> order;
        try {
            order = DimensionTypeMirror.ids(this.dimTypes);
        } catch (IllegalStateException e) {
            Constants.LOGGER.error("Not syncing dimension types to {}", player.getScoreboardName(), e);
            return;
        }
        Map<Identifier, DimensionType> types = new LinkedHashMap<>();
        for (Identifier id : this.ownedTypes) {
            DimensionType type = this.dimTypes.getValue(id);
            if (type != null) types.put(id, type);
        }
        S2CPackets.sendSyncDimensions(player, order, types);
    }

    // ---------------------------------------------------------------- API

    @Override
    public @Nullable ServerLevel createDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type) {
        this.requireServerThread("createDynamicDimension");
        return this.createOrNull(id, generator, type, true);
    }

    @Override
    public @Nullable ServerLevel createDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type, @NotNull DynamicDimensionProperties properties) {
        this.requireServerThread("createDynamicDimension");
        return this.createWithProperties(id, generator, type, properties, true);
    }

    @Override
    public @Nullable ServerLevel loadDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type) {
        this.requireServerThread("loadDynamicDimension");
        return this.createOrNull(id, generator, type, false);
    }

    @Override
    public @Nullable ServerLevel loadDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type, @NotNull DynamicDimensionProperties properties) {
        this.requireServerThread("loadDynamicDimension");
        return this.createWithProperties(id, generator, type, properties, false);
    }

    @Override
    public void setDimensionProperties(@NotNull ResourceKey<Level> key, @NotNull DynamicDimensionProperties properties) {
        this.dimensionProperties.put(key, properties);
    }

    @Override
    public @Nullable DynamicDimensionProperties getDimensionProperties(@NotNull ResourceKey<Level> key) {
        return this.dimensionProperties.get(key);
    }

    @Override
    public void clearDimensionProperties(@NotNull ResourceKey<Level> key) {
        this.dimensionProperties.remove(key);
    }

    @Override
    public boolean dynamicDimensionExists(@NotNull ResourceKey<Level> key) {
        return this.dynamicDimensions.contains(key) || this.pendingCreation.contains(key);
    }

    @Override
    public boolean anyDimensionExists(@NotNull Identifier id) {
        return this.server.levelKeys().contains(ResourceKey.create(Registries.DIMENSION, id))
                || this.dimTypes.containsKey(id)
                || this.stems.containsKey(id);
    }

    @Override
    public boolean canDeleteDimension(@NotNull ResourceKey<Level> key) {
        return this.dynamicDimensionExists(key) && !this.pendingRemoval.contains(key) && !this.quarantined.contains(key);
    }

    @Override
    public boolean canCreateDimension(@NotNull Identifier id) {
        return this.findCreateProblem(id, null) == null;
    }

    @Override
    public boolean deleteDynamicDimension(@NotNull Identifier id, @Nullable PlayerRemover remover) {
        this.requireServerThread("deleteDynamicDimension");
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        if (!this.canDeleteDimension(key)) return false;
        return this.submitOp(new RemoveLevel(key, remover == null ? PlayerRemover.DEFAULT : remover, true));
    }

    @Override
    public boolean unloadDynamicDimension(@NotNull Identifier id, @Nullable PlayerRemover remover) {
        this.requireServerThread("unloadDynamicDimension");
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        if (!this.canDeleteDimension(key)) return false;
        return this.submitOp(new RemoveLevel(key, remover == null ? PlayerRemover.DEFAULT : remover, false));
    }

    /**
     * The loader handed to {@link DynamicDimensionLoadCallback}s at startup: rejections and construction failures
     * throw instead of returning {@code null}.
     */
    public DynamicDimensionLoadCallback.@NotNull DynamicDimensionLoader startupLoader() {
        return new StartupLoader();
    }

    public @NotNull List<ResourceKey<Level>> dynamicDimensions() {
        return List.copyOf(this.dynamicDimensions);
    }

    public boolean isQuarantined(@NotNull ResourceKey<Level> key) {
        return this.quarantined.contains(key);
    }

    public boolean isRemovalPending(@NotNull ResourceKey<Level> key) {
        return this.pendingRemoval.contains(key);
    }

    // ---------------------------------------------------------------- validation

    /**
     * @param type the dimension type that will be registered, or {@code null} to skip the instance check
     * @return why a dynamic dimension with this id cannot be created/loaded right now, or {@code null} if it can
     */
    public @Nullable String findCreateProblem(@NotNull Identifier id, @Nullable DimensionType type) {
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        if (this.quarantined.contains(key)) {
            return "the dimension failed to close earlier and is quarantined until the server restarts";
        }
        if (this.dynamicDimensionExists(key)) {
            return "a dynamic dimension with this id already exists";
        }
        if (this.anyDimensionExists(id)) {
            return "a dimension, dimension type or level stem with this id is already registered";
        }
        if (this.pendingRemoval.contains(key)) {
            return "a removal of this dimension is still pending";
        }
        // The same DimensionType instance cannot be registered under two ids.
        if (type != null && this.dimTypes.stream().anyMatch(t -> t == type)) {
            return "this DimensionType instance is already registered under another id; pass a new DimensionType instance";
        }
        return DimensionStorage.findProblem(this.storage(), key, this.otherKnownKeys(key));
    }

    private @NotNull Set<ResourceKey<Level>> otherKnownKeys(@NotNull ResourceKey<Level> self) {
        Set<ResourceKey<Level>> keys = new LinkedHashSet<>(this.server.levelKeys());
        for (ResourceKey<LevelStem> stem : this.stems.registryKeySet()) {
            keys.add(ResourceKey.create(Registries.DIMENSION, stem.identifier()));
        }
        keys.addAll(this.pendingCreation);
        keys.addAll(this.dynamicDimensions);
        keys.addAll(this.quarantined);
        keys.remove(self);
        return keys;
    }

    private void requireServerThread(String action) {
        if (!this.server.isSameThread()) {
            throw new IllegalStateException("Dynamic Dimensions: " + action + " must be called on the server thread (called from '" + Thread.currentThread().getName() + "')");
        }
    }

    // ---------------------------------------------------------------- creation

    private @Nullable ServerLevel createOrNull(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type, boolean deleteData) {
        try {
            return this.createChecked(id, generator, type, deleteData);
        } catch (DimensionRejectedException e) {
            Constants.LOGGER.warn("Cannot {} dynamic dimension '{}': {}", deleteData ? "create" : "load", id, e.getMessage());
            return null;
        } catch (RuntimeException e) {
            // construction failed and was rolled back (logged by createChecked); the runtime API reports failure as null
            return null;
        }
    }

    /**
     * Validates before touching the stored properties, so a rejected request never overwrites (or clears) the
     * properties of a live dimension; restores the previous value if creation fails afterwards.
     */
    private @Nullable ServerLevel createWithProperties(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type, @NotNull DynamicDimensionProperties properties, boolean deleteData) {
        String problem = this.findCreateProblem(id, type);
        if (problem != null) {
            Constants.LOGGER.warn("Cannot {} dynamic dimension '{}': {}", deleteData ? "create" : "load", id, problem);
            return null;
        }
        return this.withProperties(ResourceKey.create(Registries.DIMENSION, id), properties, () -> this.createOrNull(id, generator, type, deleteData));
    }

    private @Nullable ServerLevel withProperties(@NotNull ResourceKey<Level> key, @NotNull DynamicDimensionProperties properties, @NotNull Supplier<@Nullable ServerLevel> create) {
        DynamicDimensionProperties previous = this.dimensionProperties.put(key, properties);
        boolean created = false;
        try {
            ServerLevel level = create.get();
            created = level != null;
            return level;
        } finally {
            if (!created) {
                if (previous != null) {
                    this.dimensionProperties.put(key, previous);
                } else {
                    this.dimensionProperties.remove(key, properties);
                }
            }
        }
    }

    /**
     * Validates the request, then registers the dimension type and level stem, tells clients about the new type
     * (before any callback can run and register something else, so clients see registrations in server order),
     * constructs the level and finally adds it to the server (possibly deferred, see the class javadoc).
     * If construction fails the registrations are rolled back and the exception is rethrown.
     *
     * @throws DimensionRejectedException if the dimension cannot be created; nothing has been changed in that case
     */
    private @NotNull ServerLevel createChecked(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type, boolean deleteData) {
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        String problem = this.findCreateProblem(id, type);
        if (problem != null) throw new DimensionRejectedException(problem);
        Constants.LOGGER.debug("Attempting to {} dynamic dimension '{}'", deleteData ? "create" : "load", id);

        if (deleteData && !DimensionStorage.deleteOwnedDirectory(this.storage(), key, this.otherKnownKeys(key))) {
            throw new DimensionRejectedException("the existing data of this dimension could not be deleted");
        }

        boolean typeRegistered = false;
        boolean stemRegistered = false;
        ServerLevel level = null;
        try {
            Holder.Reference<DimensionType> typeHolder = RegistryUtil.registerUnfreeze(this.dimTypes, id, type);
            typeRegistered = true;
            this.ownedTypes.add(id);
            LevelStem stem = new LevelStem(typeHolder, generator);
            RegistryUtil.registerUnfreeze(this.stems, id, stem);
            stemRegistered = true;

            for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
                S2CPackets.sendCreateDimension(player, id, type);
            }

            level = this.constructLevel(key, this.server.getWorldData(), stem);
            this.initLevel(level);
        } catch (Throwable t) {
            Constants.LOGGER.error("Failed to construct dynamic dimension '{}'; rolling back its registration", id, t);
            if (level != null) {
                try {
                    level.close();
                } catch (Throwable closeFailure) {
                    t.addSuppressed(closeFailure);
                }
            }
            if (stemRegistered) RegistryUtil.unregister(this.stems, id);
            if (typeRegistered) this.unregisterTypeSynced(id, id);
            throw t;
        }

        this.submitOp(new AddLevel(level));
        return level;
    }

    /**
     * Mirrors the non-overworld branch of vanilla {@code MinecraftServer#createLevels}.
     */
    private @NotNull ServerLevel constructLevel(ResourceKey<Level> key, WorldData worldData, LevelStem stem) {
        MinecraftServerAccessor accessor = (MinecraftServerAccessor) this.server;
        final DerivedLevelData data = new DerivedLevelData(worldData, worldData.overworldData());
        return new ServerLevel(
                this.server,
                accessor.getExecutor(),
                accessor.getStorageSource(),
                data,
                key,
                stem,
                worldData.isDebugWorld(),
                BiomeManager.obfuscateSeed(this.server.getWorldGenSettings().options().seed()),
                ImmutableList.of(),
                false
        );
    }

    /**
     * The per-level part of vanilla {@code createLevels}/{@code prepareLevels}/{@code updateMobSpawningFlags}.
     */
    private void initLevel(@NotNull ServerLevel level) {
        level.getWorldBorder().setAbsoluteMaxSize(this.server.getAbsoluteMaxWorldSize());
        this.server.getPlayerList().addWorldborderListener(level);

        // View/simulation distance are taken from the PlayerList by the ServerChunkCache constructor.
        activateSavedTickets(level);

        level.setSpawnSettings(level.isSpawningMonsters());
    }

    private static void activateSavedTickets(@NotNull ServerLevel level) {
        TicketStorage savedTickets = level.getDataStorage().get(TicketStorage.TYPE);
        if (savedTickets != null) {
            savedTickets.activateAllDeactivatedTickets();
        }
    }

    // ---------------------------------------------------------------- operation queue

    /**
     * @return {@code true} if the operation was queued or completed successfully
     */
    private boolean submitOp(@NotNull PendingOp op) {
        switch (op) {
            case AddLevel add -> this.pendingCreation.add(add.level().dimension());
            case RemoveLevel remove -> this.pendingRemoval.add(remove.key());
        }
        if (this.tickingLevels || this.opDepth > 0) {
            this.pendingOps.add(op);
            return true;
        }
        this.drainPendingOps(); // keep FIFO order with anything queued earlier
        boolean result = this.runOp(op);
        this.drainPendingOps(); // operations requested by callbacks of this one
        return result;
    }

    private void drainPendingOps() {
        if (this.tickingLevels || this.opDepth > 0) return;
        PendingOp op;
        while ((op = this.pendingOps.poll()) != null) {
            this.runOp(op);
        }
    }

    private boolean runOp(@NotNull PendingOp op) {
        this.opDepth++;
        try {
            return switch (op) {
                case AddLevel add -> {
                    this.addLevel(add.level());
                    yield true;
                }
                case RemoveLevel remove -> this.removeLevel(remove.key(), remove.remover(), remove.removeFiles());
            };
        } finally {
            if (op instanceof RemoveLevel remove) this.pendingRemoval.remove(remove.key());
            if (op instanceof AddLevel add) this.pendingCreation.remove(add.level().dimension());
            this.opDepth--;
        }
    }

    private void addLevel(@NotNull ServerLevel level) {
        ResourceKey<Level> key = level.dimension();
        this.pendingCreation.remove(key);
        this.levels().put(key, level);
        this.dynamicDimensions.add(key);
        // Players who joined after the create payload was sent got the dimension type through the join sync, but their
        // login packet listed the server's levels before this one was added. The payload is idempotent on the client.
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            S2CPackets.sendCreateDimension(player, key.identifier(), level.dimensionType());
        }
        DimensionAddedCallback.invoke(key, level);
        level.tick(() -> true);
    }

    // ---------------------------------------------------------------- removal

    /**
     * Mirrors the per-level part of vanilla {@code MinecraftServer#stopServer}, but every step that can fail aborts the
     * removal while the level is still intact:
     * <ol>
     *     <li>evacuate players (the dimension stays loaded if any player cannot be moved out);</li>
     *     <li>deactivate tickets and flush the chunk system, bounded by {@link #MAX_FLUSH_NANOS} (on timeout the tickets
     *     are reactivated and the dimension stays loaded);</li>
     *     <li>save (on failure the dimension stays loaded and nothing is deleted);</li>
     *     <li>fire {@link DimensionRemovedCallback}, drop the level and close it (on failure the dimension is quarantined:
     *     registry entries and files are kept);</li>
     *     <li>unregister the level stem and dimension type, tell clients, and delete the files if requested.</li>
     * </ol>
     *
     * @return {@code true} if the level was removed (and its files deleted, if requested)
     */
    private boolean removeLevel(@NotNull ResourceKey<Level> key, @NotNull PlayerRemover remover, boolean removeFiles) {
        ServerLevel level = this.levels().get(key);
        if (level == null || !this.dynamicDimensions.contains(key)) {
            Constants.LOGGER.error("Attempted to remove dynamic dimension {} which is not loaded", key.identifier());
            return false;
        }

        if (!this.evacuate(level, remover)) {
            Constants.LOGGER.error("Removal of dynamic dimension {} aborted: players could not be moved out; the dimension stays loaded", key.identifier());
            return false;
        }

        boolean noSave = level.noSave;
        level.noSave = false;
        if (!this.flushChunkSystem(level)) {
            level.noSave = noSave;
            activateSavedTickets(level);
            Constants.LOGGER.error("Removal of dynamic dimension {} aborted: the chunk system still had pending work after {} ms; the dimension stays loaded",
                    key.identifier(), TimeUnit.NANOSECONDS.toMillis(MAX_FLUSH_NANOS));
            return false;
        }
        try {
            level.save(null, true, false);
        } catch (RuntimeException e) {
            level.noSave = noSave;
            activateSavedTickets(level);
            Constants.LOGGER.error("Removal of dynamic dimension {} aborted: saving failed; the dimension stays loaded and no files are deleted", key.identifier(), e);
            return false;
        }

        DimensionRemovedCallback.invoke(key, level);

        Identifier typeId = level.dimensionTypeRegistration().unwrapKey().map(ResourceKey::identifier).orElse(null);
        this.levels().remove(key);
        this.dynamicDimensions.remove(key);
        try {
            level.close();
        } catch (IOException | RuntimeException e) {
            this.quarantined.add(key);
            Constants.LOGGER.error("Failed to close dynamic dimension {} after saving it. It is quarantined: its registry entries and files are kept and the id cannot be reused until the server restarts.", key.identifier(), e);
            return false;
        }

        RegistryUtil.unregister(this.stems, key.identifier());
        this.unregisterTypeSynced(key.identifier(), typeId);

        if (removeFiles) {
            this.dimensionProperties.remove(key);
            return DimensionStorage.deleteOwnedDirectory(this.storage(), key, this.otherKnownKeys(key));
        }
        return true;
    }

    /**
     * Moves every player out of {@code level}: first with the requested remover, then with {@link PlayerRemover#DEFAULT}
     * for anyone it left behind, then by force to the overworld spawn.
     *
     * @return {@code true} if the level is empty afterwards
     */
    private boolean evacuate(@NotNull ServerLevel level, @NotNull PlayerRemover remover) {
        for (ServerPlayer player : List.copyOf(level.players())) {
            try {
                remover.removePlayer(this.server, player);
            } catch (RuntimeException e) {
                Constants.LOGGER.error("Player remover failed for {} in {}", player.getScoreboardName(), level.dimension().identifier(), e);
            }
        }
        if (level.players().isEmpty()) return true;

        if (remover != PlayerRemover.DEFAULT) {
            for (ServerPlayer player : List.copyOf(level.players())) {
                Constants.LOGGER.warn("Player remover left {} in {}; using the default remover", player.getScoreboardName(), level.dimension().identifier());
                try {
                    PlayerRemover.DEFAULT.removePlayer(this.server, player);
                } catch (RuntimeException e) {
                    Constants.LOGGER.error("Default player remover failed for {}", player.getScoreboardName(), e);
                }
            }
            if (level.players().isEmpty()) return true;
        }

        for (ServerPlayer player : List.copyOf(level.players())) {
            try {
                player.teleport(PlayerEvacuation.worldSpawn(this.server, player, level));
            } catch (RuntimeException e) {
                Constants.LOGGER.error("Failed to move {} to the overworld", player.getScoreboardName(), e);
            }
        }
        return level.players().isEmpty();
    }

    /**
     * Vanilla {@code stopServer} loop for one level: drop all tickets, tick the chunk source and run main-thread tasks
     * (server tasks and every level's chunk tasks, through {@link MinecraftServer#managedBlock}, as vanilla's
     * {@code waitUntilNextTick} does) until every chunk has been unloaded, but never longer than {@link #MAX_FLUSH_NANOS}.
     *
     * @return {@code true} if the chunk system has no pending work left
     */
    private boolean flushChunkSystem(@NotNull ServerLevel level) {
        ServerChunkCache chunkSource = level.getChunkSource();
        long deadline = Util.getNanos() + MAX_FLUSH_NANOS;
        while (true) {
            chunkSource.deactivateTicketsOnClosing();
            chunkSource.tick(() -> true, false);
            if (!chunkSource.chunkMap.hasWork()) return true;
            long now = Util.getNanos();
            if (now >= deadline) return false;
            long sliceEnd = Math.min(deadline, now + FLUSH_SLICE_NANOS);
            this.server.managedBlock(() -> Util.getNanos() >= sliceEnd);
        }
    }

    /**
     * Unregisters a dimension type and tells clients, without shifting the raw ids of packets that are still in flight.
     *
     * <p>Vanilla encodes dimension type holders by raw id on the connection's event loop, when the packet is written.
     * Removing an entry from the middle of the registry shifts the raw ids of every later entry, so packets queued
     * before the removal must be encoded before the registry changes: {@link #networkBarrier()} waits until every
     * connection's event loop has processed everything queued so far. The removal payload is sent afterwards, so every
     * packet before it in the stream uses the old ids and every packet after it the new ones; the client applies the
     * removal while decoding that payload (see {@code S2CPacketReceivers}).</p>
     */
    private void unregisterTypeSynced(@NotNull Identifier levelId, @Nullable Identifier typeId) {
        this.networkBarrier();
        if (typeId != null) {
            RegistryUtil.unregister(this.dimTypes, typeId);
            this.ownedTypes.remove(typeId);
        }
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            S2CPackets.sendRemoveDimension(player, levelId);
        }
    }

    private void networkBarrier() {
        ServerConnectionListener listener = this.server.getConnection();
        if (listener == null) return;
        List<io.netty.util.concurrent.Future<?>> barriers = new ArrayList<>();
        List<Connection> connections = listener.getConnections();
        synchronized (connections) {
            for (Connection connection : connections) {
                Channel channel = connection.channel;
                if (channel == null || !channel.isOpen()) continue;
                EventLoop loop = channel.eventLoop();
                if (loop.inEventLoop()) continue;
                try {
                    barriers.add(loop.submit(() -> {}));
                } catch (RuntimeException ignored) {
                    // event loop shutting down; nothing left to encode
                }
            }
        }
        long deadline = Util.getNanos() + NETWORK_BARRIER_NANOS;
        for (io.netty.util.concurrent.Future<?> barrier : barriers) {
            long remaining = deadline - Util.getNanos();
            if (remaining <= 0 || !barrier.awaitUninterruptibly(remaining, TimeUnit.NANOSECONDS)) {
                Constants.LOGGER.warn("Timed out waiting for network threads to flush before removing a dimension type; a slow client may receive stale dimension type ids");
                return;
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private @NotNull Map<ResourceKey<Level>, ServerLevel> levels() {
        return ((MinecraftServerAccessor) this.server).getLevels();
    }

    private LevelStorageSource.@NotNull LevelStorageAccess storage() {
        return ((MinecraftServerAccessor) this.server).getStorageSource();
    }

    /**
     * Loader handed to {@link DynamicDimensionLoadCallback}s at startup: the same validation as runtime loads, but a
     * rejected dimension throws (the loader contract returns a non-null level) before any registry or storage work.
     */
    private final class StartupLoader implements DynamicDimensionLoadCallback.DynamicDimensionLoader {
        @Override
        public @NotNull ServerLevel loadDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator chunkGenerator, @NotNull DimensionType type) {
            DynamicDimensionRegistryImpl.this.requireServerThread("DynamicDimensionLoader.loadDynamicDimension");
            Constants.LOGGER.debug("Loading dynamic dimension '{}'", id);
            try {
                return DynamicDimensionRegistryImpl.this.createChecked(id, chunkGenerator, type, false);
            } catch (DimensionRejectedException e) {
                throw new DimensionRejectedException("Cannot load dynamic dimension '" + id + "': " + e.getMessage());
            }
        }

        @Override
        public @NotNull ServerLevel loadDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator chunkGenerator, @NotNull DimensionType type, @NotNull DynamicDimensionProperties properties, @NotNull MinecraftServer server) {
            DynamicDimensionRegistryImpl.this.requireServerThread("DynamicDimensionLoader.loadDynamicDimension");
            String problem = DynamicDimensionRegistryImpl.this.findCreateProblem(id, type);
            if (problem != null) {
                throw new DimensionRejectedException("Cannot load dynamic dimension '" + id + "': " + problem);
            }
            ServerLevel level = DynamicDimensionRegistryImpl.this.withProperties(ResourceKey.create(Registries.DIMENSION, id), properties, () -> this.loadDynamicDimension(id, chunkGenerator, type));
            assert level != null;
            return level;
        }
    }
}
