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
import dev.galacticraft.dynamicdimensions.api.event.DynamicDimensionLoadCallback;
import dev.galacticraft.dynamicdimensions.impl.accessor.DynamicDimensionProvider;
import dev.galacticraft.dynamicdimensions.impl.mixin.MinecraftServerAccessor;
import dev.galacticraft.dynamicdimensions.impl.network.S2CPackets;
import dev.galacticraft.dynamicdimensions.impl.registry.RegistryUtil;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.WorldData;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class DynamicDimensionRegistryImpl implements DynamicDimensionRegistry {
    /**
     * Dynamic dimensions currently loaded on this server. Not persisted: in 26.2 the world-gen settings written to disk
     * are a snapshot taken at world load, so runtime stems never leak into {@code level.dat}. Consumers re-create their
     * dimensions on every start through {@link DynamicDimensionLoadCallback}.
     */
    private final @NotNull List<ResourceKey<Level>> dynamicDimensions = new ArrayList<>();
    private final MinecraftServer server;
    private final Registry<DimensionType> dimTypes;
    private final Registry<LevelStem> stems;

    /**
     * Properties are stored for consumers but not applied by this library (the 1.21.1 Sable physics compat has no 26.2 target).
     */
    private final Map<ResourceKey<Level>, DynamicDimensionProperties> dimensionProperties = new HashMap<>();

    public DynamicDimensionRegistryImpl(MinecraftServer server) {
        this.server = server;
        this.dimTypes = server.registries().compositeAccess().lookupOrThrow(Registries.DIMENSION_TYPE);
        this.stems = server.registries().compositeAccess().lookupOrThrow(Registries.LEVEL_STEM);
    }

    public void loadDynamicDimensions() {
        DynamicDimensionLoadCallback.invoke(this.server, (id, chunkGenerator, type) -> {
            Constants.LOGGER.debug("Loading dynamic dimension '{}'", id);
            ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
            return this.createDynamicLevel(id, chunkGenerator, type, key);
        });

        Constants.LOGGER.info("Loaded {} dynamic dimensions", this.dynamicDimensions.size());
    }

    @Override
    public @Nullable ServerLevel createDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type) {
        return this.createDynamicLevel(id, generator, type, true);
    }

    @Override
    public @Nullable ServerLevel createDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type, @NotNull DynamicDimensionProperties properties) {
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        this.setDimensionProperties(key, properties);

        ServerLevel level = this.createDynamicLevel(id, generator, type, true);
        if (level == null) {
            this.clearDimensionProperties(key);
        }

        return level;
    }

    @Override
    public @Nullable ServerLevel loadDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type) {
        return this.createDynamicLevel(id, generator, type, false);
    }

    @Override
    public @Nullable ServerLevel loadDynamicDimension(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type, @NotNull DynamicDimensionProperties properties) {
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        this.setDimensionProperties(key, properties);

        ServerLevel level = this.createDynamicLevel(id, generator, type, false);
        if (level == null) {
            this.clearDimensionProperties(key);
        }

        return level;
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
        return this.dynamicDimensions.contains(key) || ((DynamicDimensionProvider) this.server).dynamicdimensions$isIdPendingCreation(key);
    }

    @Override
    public boolean anyDimensionExists(@NotNull Identifier id) {
        return this.server.levelKeys().contains(ResourceKey.create(Registries.DIMENSION, id))
                || this.dimTypes.containsKey(id)
                || this.stems.containsKey(id);
    }

    @Override
    public boolean canDeleteDimension(@NotNull ResourceKey<Level> key) {
        return this.dynamicDimensionExists(key);
    }

    @Override
    public boolean canCreateDimension(@NotNull Identifier id) {
        return !this.anyDimensionExists(id) && !this.dynamicDimensionExists(ResourceKey.create(Registries.DIMENSION, id));
    }

    @Override
    public boolean deleteDynamicDimension(@NotNull Identifier id, @Nullable PlayerRemover remover) {
        if (remover == null) remover = PlayerRemover.DEFAULT;
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        if (!this.canDeleteDimension(key)) return false;

        ((DynamicDimensionProvider) this.server).dynamicdimensions$removeLevel(key, remover, true);
        this.dimensionProperties.remove(key);

        return true;
    }

    @Override
    public boolean unloadDynamicDimension(@NotNull Identifier id, @Nullable PlayerRemover remover) {
        if (remover == null) remover = PlayerRemover.DEFAULT;
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        if (!this.canDeleteDimension(key)) return false;

        ((DynamicDimensionProvider) this.server).dynamicdimensions$removeLevel(key, remover, false);

        return true;
    }

    private @Nullable ServerLevel createDynamicLevel(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type, boolean deleteData) {
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        if (!this.canCreateDimension(id)) return null;
        Constants.LOGGER.debug("Attempting to create dynamic dimension '{}'", id);

        // The same DimensionType instance cannot be registered under two ids.
        if (this.dimTypes.stream().anyMatch(t -> t == type)) {
            Constants.LOGGER.error("Dimension type instance for '{}' is already registered; pass a new DimensionType instance", id);
            return null;
        }

        if (deleteData) ((DynamicDimensionProvider) this.server).dynamicdimensions$deleteLevelData(key);
        return this.createDynamicLevel(id, generator, type, key);
    }

    private @NotNull ServerLevel createDynamicLevel(@NotNull Identifier id, @NotNull ChunkGenerator generator, @NotNull DimensionType type, ResourceKey<Level> key) {
        Holder.Reference<DimensionType> typeHolder = RegistryUtil.registerUnfreeze(this.dimTypes, id, type);
        LevelStem stem = new LevelStem(typeHolder, generator);
        RegistryUtil.registerUnfreeze(this.stems, id, stem);

        return this.createDynamicLevel(key, this.server.getWorldData(), stem);
    }

    /**
     * Mirrors the non-overworld branch of vanilla {@code MinecraftServer#createLevels} plus the per-level part of
     * {@code prepareLevels}/{@code updateMobSpawningFlags}.
     */
    private @NotNull ServerLevel createDynamicLevel(ResourceKey<Level> key, WorldData worldData, LevelStem stem) {
        MinecraftServerAccessor accessor = (MinecraftServerAccessor) this.server;
        final DerivedLevelData data = new DerivedLevelData(worldData, worldData.overworldData());
        final ServerLevel level = new ServerLevel(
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
        level.getWorldBorder().setAbsoluteMaxSize(this.server.getAbsoluteMaxWorldSize());
        this.server.getPlayerList().addWorldborderListener(level);

        // View/simulation distance are taken from the PlayerList by the ServerChunkCache constructor.
        TicketStorage savedTickets = level.getDataStorage().get(TicketStorage.TYPE);
        if (savedTickets != null) {
            savedTickets.activateAllDeactivatedTickets();
        }

        level.setSpawnSettings(level.isSpawningMonsters());

        ((DynamicDimensionProvider) this.server).dynamicdimensions$registerLevel(level);

        DimensionType dimensionType = stem.type().value();
        for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
            S2CPackets.sendCreateDimension(player, key.identifier(), dimensionType);
        }
        return level;
    }

    public void remove(ResourceKey<Level> key) {
        this.dynamicDimensions.remove(key);
    }

    public void add(ResourceKey<Level> key) {
        this.dynamicDimensions.add(key);
    }

    public @NotNull List<ResourceKey<Level>> dynamicDimensions() {
        return List.copyOf(this.dynamicDimensions);
    }
}
