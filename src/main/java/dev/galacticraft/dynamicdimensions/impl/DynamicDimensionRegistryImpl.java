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
import dev.galacticraft.dynamicdimensions.impl.accessor.HolderIdSnapshot;
import dev.galacticraft.dynamicdimensions.impl.mixin.MinecraftServerAccessor;
import dev.galacticraft.dynamicdimensions.impl.network.DimensionTypeMirror;
import dev.galacticraft.dynamicdimensions.impl.network.S2CPackets;
import dev.galacticraft.dynamicdimensions.impl.registry.RegistryUtil;
import dev.galacticraft.dynamicdimensions.impl.storage.DimensionStorage;
import dev.galacticraft.dynamicdimensions.impl.storage.LevelStorageGuard;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Util;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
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
import java.util.Collections;
import java.util.IdentityHashMap;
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
    /**
     * Largest encoded size, in bytes, the join-time {@link S2CPackets.SyncDimensions} payload may grow to through a new
     * dimension type id. Retired types keep their registry entry (and their place in the payload) until the server
     * restarts, so unbounded creation of unique ids would eventually make the payload exceed the 1 MiB custom payload
     * limit and nobody could join. Half of the limit leaves room for packet framing and other registry sync data.
     */
    public static final int DEFAULT_SYNC_BUDGET_BYTES = 512 * 1024;
    private static volatile int syncBudgetBytes = DEFAULT_SYNC_BUDGET_BYTES;
    private static final long FLUSH_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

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
    /**
     * Owned dimension types whose dimension was removed. They stay registered until the server stops, so the raw ids of
     * the dimension types after them never shift while clients are connected (see {@link #retireType}); a new dimension
     * with the same id takes the entry over.
     */
    private final @NotNull Set<Identifier> retiredTypes = new LinkedHashSet<>();
    /**
     * Players between the join sync and their insertion into the player list (Fabric's {@code JOIN} event runs in
     * between): they already received the server's dimension types and must receive later changes too.
     */
    private final @NotNull Set<ServerPlayer> joining = Collections.newSetFromMap(new IdentityHashMap<>());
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

    /**
     * @param notified players that received the create payload when the dimension type was registered
     */
    private record AddLevel(@NotNull ServerLevel level, @NotNull Set<ServerPlayer> notified) implements PendingOp {}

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
        // packets encode dimension type holders on network threads while retired entries are rebound on this one
        ((HolderIdSnapshot) this.dimTypes).dynamicdimensions$enableHolderIdSnapshot();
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
        if (S2CPackets.sendSyncDimensions(player, order, types)) {
            this.joining.add(player);
        }
    }

    /** {@code placeNewPlayer} RETURN: the player is in the player list now (or failed to join). */
    public void onPlayerPlaced(@NotNull ServerPlayer player) {
        this.joining.remove(player);
    }

    /**
     * @return every player that has received the dimension type registry: the player list plus players that are being
     * placed (see {@link #joining})
     */
    private @NotNull List<ServerPlayer> syncedPlayers() {
        this.joining.removeIf(ServerPlayer::hasDisconnected);
        Set<ServerPlayer> players = Collections.newSetFromMap(new IdentityHashMap<>());
        List<ServerPlayer> result = new ArrayList<>();
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            if (players.add(player)) result.add(player);
        }
        for (ServerPlayer player : this.joining) {
            if (players.add(player)) result.add(player);
        }
        return result;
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
        this.requireServerThread("setDimensionProperties");
        this.dimensionProperties.put(key, properties);
    }

    @Override
    public @Nullable DynamicDimensionProperties getDimensionProperties(@NotNull ResourceKey<Level> key) {
        return this.dimensionProperties.get(key);
    }

    @Override
    public void clearDimensionProperties(@NotNull ResourceKey<Level> key) {
        this.requireServerThread("clearDimensionProperties");
        this.dimensionProperties.remove(key);
    }

    @Override
    public boolean dynamicDimensionExists(@NotNull ResourceKey<Level> key) {
        return this.dynamicDimensions.contains(key) || this.pendingCreation.contains(key);
    }

    @Override
    public boolean anyDimensionExists(@NotNull Identifier id) {
        return this.server.levelKeys().contains(ResourceKey.create(Registries.DIMENSION, id))
                || (this.dimTypes.containsKey(id) && !this.retiredTypes.contains(id))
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
     * The loader handed to {@link DynamicDimensionLoadCallback}s at startup: a rejected dimension, or one that fails to
     * construct, is logged and skipped (the loader returns {@code null}); its data is kept and the other dimensions
     * still load.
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

    public boolean isTypeRetired(@NotNull Identifier id) {
        return this.retiredTypes.contains(id);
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
        String budgetProblem = this.findSyncBudgetProblem(id, type);
        if (budgetProblem != null) return budgetProblem;
        return DimensionStorage.findProblem(this.storage(), key, this.otherKnownKeys(key));
    }

    /**
     * Test hook: replaces the sync payload budget.
     *
     * @return the previous budget
     */
    public static int setSyncBudgetBytes(int bytes) {
        int previous = syncBudgetBytes;
        syncBudgetBytes = bytes;
        return previous;
    }

    /**
     * A new dimension type id adds an entry to the join-time sync payload until the server restarts (retired types
     * stay registered). A replacement keeps its slot, but its new definition still has to fit.
     */
    private @Nullable String findSyncBudgetProblem(@NotNull Identifier id, @Nullable DimensionType type) {
        if (type == null && this.retiredTypes.contains(id)) return null;
        int size;
        try {
            size = this.estimateSyncSize(id, type);
        } catch (RuntimeException e) {
            Constants.LOGGER.warn("Could not estimate the dimension sync size for {}", id, e);
            return "the size of the dimension type sync could not be estimated: " + e;
        }
        int budget = syncBudgetBytes;
        if (size > budget) {
            return "the join-time dimension type sync would grow to " + size + " bytes (budget " + budget + "); reuse a removed dimension's id or restart the server";
        }
        return null;
    }

    /** The encoded size of the sync payload a joining player would receive if {@code id} were registered with this type. */
    public int estimateSyncSize(@NotNull Identifier id, @Nullable DimensionType type) {
        List<Identifier> order = new ArrayList<>(DimensionTypeMirror.ids(this.dimTypes));
        Map<Identifier, DimensionType> types = new LinkedHashMap<>();
        for (Identifier owned : this.ownedTypes) {
            DimensionType value = this.dimTypes.getValue(owned);
            if (value != null) types.put(owned, value);
        }
        if (!order.contains(id)) order.add(id);
        DimensionType value = type != null ? type : this.dimTypes.getValueOrThrow(BuiltinDimensionTypes.OVERWORLD);
        types.put(id, value);
        return S2CPackets.encodedSyncSize(this.server.registryAccess(), order, types);
    }

    private @NotNull Set<ResourceKey<Level>> otherKnownKeys(@NotNull ResourceKey<Level> self) {
        Set<ResourceKey<Level>> keys = new LinkedHashSet<>(this.server.levelKeys());
        for (ResourceKey<LevelStem> stem : this.stems.registryKeySet()) {
            keys.add(ResourceKey.create(Registries.DIMENSION, stem.identifier()));
        }
        keys.addAll(this.pendingCreation);
        keys.addAll(this.dynamicDimensions);
        keys.addAll(this.quarantined);
        // dimension types this library registered, retired ones included: their dimension's files may still be on disk
        // (unloaded, or removal failed after closing) and the id may be reused later
        for (Identifier id : this.ownedTypes) keys.add(ResourceKey.create(Registries.DIMENSION, id));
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
        Set<ServerPlayer> notified = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            Holder.Reference<DimensionType> typeHolder;
            if (this.retiredTypes.contains(id)) {
                // take over the retired entry (same raw id); clients rebind it when they receive the create payload
                DimensionTypeMirror.rebind(this.dimTypes, id, type);
                this.retiredTypes.remove(id);
                typeHolder = this.dimTypes.getOrThrow(ResourceKey.create(Registries.DIMENSION_TYPE, id));
            } else {
                typeHolder = RegistryUtil.registerUnfreeze(this.dimTypes, id, type);
                this.ownedTypes.add(id);
            }
            typeRegistered = true;
            LevelStem stem = new LevelStem(typeHolder, generator);
            RegistryUtil.registerUnfreeze(this.stems, id, stem);
            stemRegistered = true;

            for (ServerPlayer player : this.syncedPlayers()) {
                if (S2CPackets.sendCreateDimension(player, id, type)) notified.add(player);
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
            if (typeRegistered) this.retireType(id, id);
            throw t;
        }

        this.submitOp(new AddLevel(level, notified));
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
                    this.addLevel(add.level(), add.notified());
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

    private void addLevel(@NotNull ServerLevel level, @NotNull Set<ServerPlayer> notified) {
        ResourceKey<Level> key = level.dimension();
        this.pendingCreation.remove(key);
        this.levels().put(key, level);
        this.dynamicDimensions.add(key);
        // Players who joined after the create payload was sent got the dimension type through the join sync, but their
        // login packet listed the server's levels before this one was added. The payload is idempotent on the client.
        for (ServerPlayer player : this.syncedPlayers()) {
            if (!notified.contains(player)) {
                S2CPackets.sendCreateDimension(player, key.identifier(), level.dimensionType());
            }
        }
        // The level is ticked with the others from the next tick on, as vanilla levels are.
        DimensionAddedCallback.invoke(key, level);
    }

    // ---------------------------------------------------------------- removal

    /**
     * Mirrors the per-level part of vanilla {@code MinecraftServer#stopServer}, but every step that can fail aborts the
     * removal while the level is still intact, and nothing is unregistered or deleted unless saving and closing are
     * known to have succeeded:
     * <ol>
     *     <li>evacuate players (the dimension stays loaded if any player cannot be moved out);</li>
     *     <li>deactivate tickets and flush the chunk system, bounded by {@link #MAX_FLUSH_NANOS} (on timeout the tickets
     *     are reactivated and the dimension stays loaded);</li>
     *     <li>save, then wait for every pending write of the level (saved data, chunk, poi and entity storage, including
     *     writes scheduled before the removal, see {@link LevelStorageGuard}); data whose write failed (now or earlier) is
     *     written again once. On an exception, a timeout or a failure that is still outstanding the dimension stays
     *     loaded and nothing is deleted;</li>
     *     <li>fire {@link DimensionRemovedCallback}, then check again that the level is empty (a callback may have moved
     *     a player in; anyone found is evacuated with {@link PlayerRemover#DEFAULT}, and if that fails the dimension
     *     stays loaded);</li>
     *     <li>drop the level and close it (close saves once more; on an exception or a write/close failure the dimension
     *     is quarantined: clients are told the level is gone, but its registry entries and files are kept);</li>
     *     <li>unregister the level stem, retire the dimension type, tell clients, and delete the files if requested.</li>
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

        LevelStorageGuard storage = LevelStorageGuard.of(level);
        boolean noSave = level.noSave;
        level.noSave = false;
        if (!this.flushChunkSystem(level)) {
            restore(level, noSave);
            Constants.LOGGER.error("Removal of dynamic dimension {} aborted: the chunk system still had pending work after {} ms; the dimension stays loaded",
                    key.identifier(), TimeUnit.NANOSECONDS.toMillis(MAX_FLUSH_NANOS));
            return false;
        }
        try {
            storage.recoverSavedDataChain();
            level.save(null, true, false);
        } catch (RuntimeException e) {
            restore(level, noSave);
            Constants.LOGGER.error("Removal of dynamic dimension {} aborted: saving failed; the dimension stays loaded and no files are deleted", key.identifier(), e);
            return false;
        }
        if (!this.settleWrites(key, level, noSave, storage)) return false;

        DimensionRemovedCallback.invoke(key, level);

        if (!level.players().isEmpty()) {
            Constants.LOGGER.warn("A removal callback moved players into dynamic dimension {}; moving them out again", key.identifier());
            if (!this.evacuate(level, PlayerRemover.DEFAULT)) {
                restore(level, noSave);
                Constants.LOGGER.error("Removal of dynamic dimension {} aborted: players moved in by a removal callback could not be moved out; the dimension stays loaded", key.identifier());
                return false;
            }
        }

        // A removal listener can schedule asynchronous writes of its own.
        if (!this.settleWrites(key, level, noSave, storage)) return false;

        Identifier typeId = level.dimensionTypeRegistration().unwrapKey().map(ResourceKey::identifier).orElse(null);
        this.levels().remove(key);
        this.dynamicDimensions.remove(key);
        Throwable closeFailure = null;
        try {
            level.close();
        } catch (IOException | RuntimeException e) {
            closeFailure = e;
        }
        List<String> closeProblems = storage.failures();
        if (closeFailure != null || !closeProblems.isEmpty()) {
            this.quarantined.add(key);
            // The level is gone from the server: clients must drop its level key too. The dimension type, level stem
            // and files are kept.
            for (ServerPlayer player : this.syncedPlayers()) {
                S2CPackets.sendRemoveDimension(player, key.identifier());
            }
            Constants.LOGGER.error("Failed to save or close dynamic dimension {} while closing it{}. It is quarantined: its registry entries and files are kept and the id cannot be reused until the server restarts.",
                    key.identifier(), closeProblems.isEmpty() ? "" : " (" + String.join("; ", closeProblems) + ")", closeFailure);
            return false;
        }

        RegistryUtil.unregister(this.stems, key.identifier());
        this.retireType(key.identifier(), typeId);

        if (removeFiles) {
            this.dimensionProperties.remove(key);
            return DimensionStorage.deleteOwnedDirectory(this.storage(), key, this.otherKnownKeys(key));
        }
        return true;
    }

    /** Undoes the preparation of an aborted removal: the level keeps running as before. */
    private static void restore(@NotNull ServerLevel level, boolean noSave) {
        level.noSave = noSave;
        activateSavedTickets(level);
    }

    private boolean settleWrites(ResourceKey<Level> key, ServerLevel level, boolean noSave, LevelStorageGuard storage) {
        try {
            String problem = finishWrites(storage);
            if (problem == null) return true;
            Constants.LOGGER.error("Removal of dynamic dimension {} aborted: {}; the dimension stays loaded and no files are deleted", key.identifier(), problem);
        } catch (RuntimeException e) {
            Constants.LOGGER.error("Removal of dynamic dimension {} aborted while settling pending writes; the dimension stays loaded and no files are deleted", key.identifier(), e);
        }
        restore(level, noSave);
        return false;
    }

    /** Drains pending writes and retries failures once. Returns the reason for aborting, or null on success. */
    private static @Nullable String finishWrites(@NotNull LevelStorageGuard storage) {
        long deadline = Util.getNanos() + MAX_FLUSH_NANOS;
        if (!storage.drain(deadline)) return "its pending writes did not finish within " + TimeUnit.NANOSECONDS.toMillis(MAX_FLUSH_NANOS) + " ms";
        if (storage.failures().isEmpty()) return null;
        try {
            storage.retry();
        } catch (RuntimeException e) {
            Constants.LOGGER.error("Failed to write failed data again", e);
        }
        if (!storage.drain(deadline)) return "its pending writes did not finish within " + TimeUnit.NANOSECONDS.toMillis(MAX_FLUSH_NANOS) + " ms";
        List<String> failures = storage.failures();
        return failures.isEmpty() ? null : "writing its data failed and could not be repeated (" + String.join("; ", failures) + ")";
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
     * Retires the dimension type of a removed dimension and tells clients the level is gone.
     *
     * <p>Vanilla encodes dimension type holders by raw id, on the connection's event loop, when a packet is written,
     * and the client decodes them ahead of the thread that applies registry changes. Unregistering an entry from the
     * middle of the registry would shift the raw ids of every later entry while packets (including tag updates, whose
     * raw ids are fixed when the packet is created) are in flight. The type therefore stays registered, with an
     * unchanged raw id, until the server stops: it no longer counts as an existing dimension
     * ({@link #anyDimensionExists}), and a new dimension with the same id takes the entry over (see
     * {@link #createChecked}). Clients keep their copy of the entry as well.</p>
     *
     * <p>The retired entry is rebound to a copy of its value, so the caller's {@link DimensionType} instance can be
     * registered again under another id, as it could before.</p>
     */
    private void retireType(@NotNull Identifier levelId, @Nullable Identifier typeId) {
        if (typeId != null && this.ownedTypes.contains(typeId)) {
            this.retiredTypes.add(typeId);
            DimensionType value = this.dimTypes.getValue(typeId);
            if (value != null) {
                RegistryOps<net.minecraft.nbt.Tag> ops = RegistryOps.create(NbtOps.INSTANCE, this.server.registryAccess());
                DimensionType.DIRECT_CODEC.encodeStart(ops, value)
                        .flatMap(tag -> DimensionType.DIRECT_CODEC.parse(ops, tag))
                        .ifSuccess(copy -> DimensionTypeMirror.rebind(this.dimTypes, typeId, copy))
                        .ifError(error -> Constants.LOGGER.warn("Could not copy retired dimension type {}: {}", typeId, error.message()));
            }
        }
        for (ServerPlayer player : this.syncedPlayers()) {
            S2CPackets.sendRemoveDimension(player, levelId);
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
     * Loader handed to {@link DynamicDimensionLoadCallback}s at startup: the same validation as runtime loads. A
     * dimension that is rejected (for example an id that collides with another dimension) or fails to construct is
     * logged and skipped: the loader returns {@code null}, its data is left untouched, and the server keeps starting.
     */
    private final class StartupLoader implements DynamicDimensionLoadCallback.DynamicDimensionLoader {
        @Override
        public @Nullable ServerLevel loadDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator chunkGenerator, @NotNull DimensionType type) {
            DynamicDimensionRegistryImpl.this.requireServerThread("DynamicDimensionLoader.loadDynamicDimension");
            Constants.LOGGER.debug("Loading dynamic dimension '{}'", id);
            try {
                return DynamicDimensionRegistryImpl.this.createChecked(id, chunkGenerator, type, false);
            } catch (DimensionRejectedException e) {
                Constants.LOGGER.warn("Not loading dynamic dimension '{}': {}. Its data is kept.", id, e.getMessage());
                return null;
            } catch (RuntimeException e) {
                // construction failed and was rolled back (logged by createChecked)
                Constants.LOGGER.warn("Not loading dynamic dimension '{}': it failed to construct. Its data is kept.", id);
                return null;
            }
        }

        @Override
        public @Nullable ServerLevel loadDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator chunkGenerator, @NotNull DimensionType type, @NotNull DynamicDimensionProperties properties, @NotNull MinecraftServer server) {
            DynamicDimensionRegistryImpl.this.requireServerThread("DynamicDimensionLoader.loadDynamicDimension");
            String problem = DynamicDimensionRegistryImpl.this.findCreateProblem(id, type);
            if (problem != null) {
                Constants.LOGGER.warn("Not loading dynamic dimension '{}': {}. Its data is kept.", id, problem);
                return null;
            }
            return DynamicDimensionRegistryImpl.this.withProperties(ResourceKey.create(Registries.DIMENSION, id), properties, () -> this.loadDynamicDimension(id, chunkGenerator, type));
        }
    }
}
