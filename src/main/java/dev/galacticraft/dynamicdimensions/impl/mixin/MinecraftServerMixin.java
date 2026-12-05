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
import dev.galacticraft.dynamicdimensions.impl.DynamicDimensionRegistryImpl;
import dev.galacticraft.dynamicdimensions.impl.accessor.DynamicDimensionProvider;
import dev.galacticraft.dynamicdimensions.impl.storage.StorageFailures;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/**
 * Hooks the server lifecycle; all state and logic live in {@link DynamicDimensionRegistryImpl}.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin implements DynamicDimensionProvider {
    @Unique
    private DynamicDimensionRegistryImpl dynamicDimensions;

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

    @Inject(method = "tickChildren", at = @At("HEAD"))
    private void beginTickingLevels(BooleanSupplier shouldKeepTicking, CallbackInfo ci) {
        this.dynamicDimensions.beginTickingLevels();
    }

    @Inject(method = "tickChildren", at = @At("RETURN"))
    private void endTickingLevels(BooleanSupplier shouldKeepTicking, CallbackInfo ci) {
        this.dynamicDimensions.endTickingLevels();
    }

    @Inject(method = "stopServer", at = @At("HEAD"))
    private void applyPendingOperations(CallbackInfo ci) {
        this.dynamicDimensions.onServerStopping();
    }

    /**
     * Chunk and entity save failures are only logged by vanilla; a dimension whose save failed must not be removed.
     */
    @Inject(method = "reportChunkSaveFailure", at = @At("HEAD"))
    private void recordChunkSaveFailure(Throwable throwable, RegionStorageInfo storageInfo, ChunkPos pos, CallbackInfo ci) {
        StorageFailures.record(storageInfo.dimension());
    }

    @Override
    public @NotNull DynamicDimensionRegistryImpl dynamicdimensions$registry() {
        return this.dynamicDimensions;
    }
}
