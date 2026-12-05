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
package dev.galacticraft.dynamicdimensions.impl.mixin;

import dev.galacticraft.dynamicdimensions.api.DynamicDimensionRegistry;
import dev.galacticraft.dynamicdimensions.api.PlayerRemover;
import dev.galacticraft.dynamicdimensions.api.event.DimensionAddedCallback;
import dev.galacticraft.dynamicdimensions.api.event.DimensionRemovedCallback;
import dev.galacticraft.dynamicdimensions.impl.Constants;
import dev.galacticraft.dynamicdimensions.impl.DynamicDimensionRegistryImpl;
import dev.galacticraft.dynamicdimensions.impl.accessor.DynamicDimensionProvider;
import dev.galacticraft.dynamicdimensions.impl.internal.DimensionRemovalTicket;
import dev.galacticraft.dynamicdimensions.impl.network.S2CPackets;
import dev.galacticraft.dynamicdimensions.impl.registry.RegistryUtil;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.Util;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.apache.commons.io.FileUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin implements DynamicDimensionProvider {
    /**
     * Upper bound on the chunk-system flush when unloading a level, so a misbehaving chunk task can never hang the
     * server thread (vanilla's shutdown loop is unbounded). A normal flush takes a few milliseconds.
     */
    @Unique
    private static final long MAX_FLUSH_NANOS = TimeUnit.SECONDS.toNanos(10);

    @Shadow
    @Final
    protected LevelStorageSource.LevelStorageAccess storageSource;
    @Shadow
    @Final
    private Map<ResourceKey<Level>, ServerLevel> levels;

    @Shadow
    public abstract PlayerList getPlayerList();

    @Shadow
    public abstract LayeredRegistryAccess<RegistryLayer> registries();

    @Unique
    private final @NotNull List<ServerLevel> pendingLevels = new ArrayList<>();
    @Unique
    private final @NotNull List<DimensionRemovalTicket> pendingDeletions = new ArrayList<>();
    @Unique
    private DynamicDimensionRegistryImpl dynamicDimensions;
    @Unique
    private boolean tickingLevels = false;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void initDynamicDimensions(CallbackInfo ci) {
        this.dynamicDimensions = new DynamicDimensionRegistryImpl((MinecraftServer) (Object) this);
    }

    /**
     * Load dynamic dimensions AFTER all normal levels have been loaded,
     * but still during server load (so that it's not too late).
     */
    @Inject(method = "prepareLevels", at = @At("RETURN"))
    private void loadDynamicDimensions(CallbackInfo ci) {
        this.dynamicDimensions.loadDynamicDimensions();
    }

    @Override
    public void dynamicdimensions$removeLevel(ResourceKey<Level> key, @Nullable PlayerRemover removalMode, boolean removeFiles) {
        if (removalMode == null) removalMode = PlayerRemover.DEFAULT;
        if (this.tickingLevels) {
            this.pendingDeletions.add(new DimensionRemovalTicket(key, removalMode, removeFiles));
        } else {
            this.unloadLevel(key, removalMode);
            if (removeFiles) this.dynamicdimensions$deleteLevelData(key);
        }
    }

    @Override
    public void dynamicdimensions$deleteLevelData(ResourceKey<Level> key) {
        Path dimensionPath = this.storageSource.getDimensionPath(key);
        if (dimensionPath.toFile().exists()) {
            try {
                FileUtils.deleteDirectory(dimensionPath.toFile());
            } catch (IOException e) {
                throw new RuntimeException("Failed to delete deleted level directory!", e);
            }
        }
    }

    @Override
    public boolean dynamicdimensions$isIdPendingCreation(@NotNull ResourceKey<Level> key) {
        for (ServerLevel pendingLevel : this.pendingLevels) {
            if (pendingLevel.dimension().equals(key)) return true;
        }
        return false;
    }

    @Override
    public void dynamicdimensions$registerLevel(ServerLevel level) {
        if (this.tickingLevels) {
            this.pendingLevels.add(level); //prevent co-modification
        } else {
            this.registerLevel(level);
        }
    }

    @Override
    public @NotNull DynamicDimensionRegistry dynamicdimensions$registry() {
        return this.dynamicDimensions;
    }

    @Inject(method = "tickChildren", at = @At(value = "HEAD"))
    private void addLevels(BooleanSupplier shouldKeepTicking, CallbackInfo ci) {
        if (!this.pendingLevels.isEmpty()) {
            List<ServerLevel> toAdd = new ArrayList<>(this.pendingLevels);
            this.pendingLevels.clear();
            for (ServerLevel level : toAdd) {
                this.registerLevel(level);
            }
        }

        if (!this.pendingDeletions.isEmpty()) {
            List<DimensionRemovalTicket> toRemove = new ArrayList<>(this.pendingDeletions);
            this.pendingDeletions.clear();
            for (DimensionRemovalTicket ticket : toRemove) {
                this.unloadLevel(ticket.key(), ticket.removalMode());
                if (ticket.removeFiles()) {
                    this.dynamicdimensions$deleteLevelData(ticket.key());
                }
            }
        }
    }

    /**
     * Vanilla {@code stopServer} loop for one level: drop all tickets, then tick the chunk source and run its
     * main-thread tasks (vanilla does this through {@code waitUntilNextTick}) until every chunk has been unloaded.
     */
    @Unique
    private void flushChunkSystem(ResourceKey<Level> key, ServerLevel level) {
        ServerChunkCache chunkSource = level.getChunkSource();
        long deadline = Util.getNanos() + MAX_FLUSH_NANOS;
        while (true) {
            chunkSource.deactivateTicketsOnClosing();
            chunkSource.tick(() -> true, false);
            while (chunkSource.pollTask()) {
                // drain completed chunk futures and scheduled unloads
            }
            if (!chunkSource.chunkMap.hasWork()) return;
            if (Util.getNanos() > deadline) {
                Constants.LOGGER.warn("Chunk system for {} still had pending work after {} ms; saving anyway", key, TimeUnit.NANOSECONDS.toMillis(MAX_FLUSH_NANOS));
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1)); // let worker threads finish IO / light tasks
        }
    }

    /**
     * Mirrors the per-level part of vanilla {@code MinecraftServer#stopServer}: evacuate players,
     * deactivate tickets, flush pending chunk work, save, close, then drop the level and its registry entries.
     */
    @Unique
    private void unloadLevel(ResourceKey<Level> key, PlayerRemover playerRemover) {
        ServerLevel level = this.levels.get(key);
        if (level == null) {
            Constants.LOGGER.error("Attempted to unload non-existent level {}", key);
            return;
        }
        DimensionRemovedCallback.invoke(key, level);

        List<ServerPlayer> players = new ArrayList<>(level.players()); // prevent co-modification
        for (ServerPlayer player : players) {
            playerRemover.removePlayer((MinecraftServer) (Object) this, player);
        }

        Identifier dimType = level.dimensionTypeRegistration().unwrapKey().map(ResourceKey::identifier).orElse(null);

        try {
            level.noSave = false;
            this.flushChunkSystem(key, level);
            level.save(null, true, false);
        } catch (RuntimeException e) {
            Constants.LOGGER.error("Failed to save level {} upon removal!", key, e);
        } finally {
            this.levels.remove(key);
            try {
                level.close();
            } catch (IOException | RuntimeException e) {
                Constants.LOGGER.error("Failed to close level {} upon removal! Memory may have been leaked.", key, e);
            }
        }

        RegistryUtil.unregister(this.registries().compositeAccess().lookupOrThrow(Registries.LEVEL_STEM), key.identifier());
        if (dimType != null) {
            RegistryUtil.unregister(this.registries().compositeAccess().lookupOrThrow(Registries.DIMENSION_TYPE), dimType);
        }
        this.dynamicDimensions.remove(key);

        for (ServerPlayer player : this.getPlayerList().getPlayers()) {
            S2CPackets.sendRemoveDimension(player, key.identifier());
        }
    }

    @Unique
    private void registerLevel(ServerLevel level) {
        DimensionAddedCallback.invoke(level.dimension(), level);
        this.levels.put(level.dimension(), level);
        this.dynamicDimensions.add(level.dimension());
        level.tick(() -> true);
    }

    @Inject(method = "tickChildren", at = @At(value = "HEAD"))
    private void markTickingLevels(BooleanSupplier booleanSupplier, CallbackInfo ci) {
        this.tickingLevels = true;
    }

    @Inject(method = "tickChildren", at = @At(value = "RETURN"))
    private void markNotTickingLevels(BooleanSupplier booleanSupplier, CallbackInfo ci) {
        this.tickingLevels = false;
    }
}
