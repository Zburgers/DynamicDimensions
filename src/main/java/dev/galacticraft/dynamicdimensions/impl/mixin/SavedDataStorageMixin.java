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

import dev.galacticraft.dynamicdimensions.impl.accessor.SavedDataFailures;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks the saved data whose write failed ({@code SavedDataStorage#tryWrite} only logs it) until it is written
 * successfully, and exposes the write chain so a removal can wait for every scheduled write (see
 * {@link SavedDataFailures}).
 */
@Mixin(SavedDataStorage.class)
public abstract class SavedDataStorageMixin implements SavedDataFailures {
    @Shadow
    @Final
    private Map<SavedDataType<?>, Optional<SavedData>> cache;
    @Shadow
    private CompletableFuture<?> pendingWriteFuture;

    @Unique
    private final Set<SavedDataType<?>> dynamicdimensions$failed = ConcurrentHashMap.newKeySet();
    @Unique
    private volatile boolean dynamicdimensions$chainBroken;

    @Shadow
    public abstract CompletableFuture<?> scheduleSave();

    @Shadow
    private Map<SavedDataType<?>, CompoundTag> collectDirtyTagsToSave() {
        throw new AssertionError();
    }

    @Redirect(method = "scheduleSave", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/storage/SavedDataStorage;collectDirtyTagsToSave()Ljava/util/Map;"))
    private Map<SavedDataType<?>, CompoundTag> dynamicdimensions$collectDirtyTags(SavedDataStorage storage) {
        try {
            return this.collectDirtyTagsToSave();
        } catch (RuntimeException e) {
            // Some entries may already have been marked clean, but this batch never reached the write queue.
            this.dynamicdimensions$chainBroken = true;
            this.cache.values().forEach(data -> data.ifPresent(SavedData::setDirty));
            throw e;
        }
    }

    @Inject(method = "tryWrite", at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"))
    private void dynamicdimensions$recordWriteFailure(SavedDataType<?> type, CompoundTag tag, CallbackInfo ci) {
        this.dynamicdimensions$failed.add(type);
    }

    @Inject(method = "tryWrite", at = @At(value = "INVOKE", target = "Lnet/minecraft/nbt/NbtIo;writeCompressed(Lnet/minecraft/nbt/CompoundTag;Ljava/nio/file/Path;)V", shift = At.Shift.AFTER))
    private void dynamicdimensions$recordWriteSuccess(SavedDataType<?> type, CompoundTag tag, CallbackInfo ci) {
        this.dynamicdimensions$failed.remove(type);
    }

    @Override
    public @NotNull CompletableFuture<?> dynamicdimensions$pendingWrites() {
        return this.pendingWriteFuture;
    }

    @Override
    public void dynamicdimensions$markChainBroken() {
        this.dynamicdimensions$chainBroken = true;
    }

    @Override
    public boolean dynamicdimensions$hasFailures() {
        return this.dynamicdimensions$chainBroken || !this.dynamicdimensions$failed.isEmpty();
    }

    @Override
    public void dynamicdimensions$retryFailures() {
        if (this.dynamicdimensions$chainBroken) {
            if (this.pendingWriteFuture.isDone()) {
                // every write chained onto the broken future was skipped: start a new chain and write everything again
                this.pendingWriteFuture = CompletableFuture.completedFuture(null);
                this.dynamicdimensions$chainBroken = false;
                this.cache.values().forEach(data -> data.ifPresent(SavedData::setDirty));
            }
        } else {
            for (SavedDataType<?> type : this.dynamicdimensions$failed) {
                Optional<SavedData> data = this.cache.get(type);
                if (data != null) data.ifPresent(SavedData::setDirty);
            }
        }
        this.scheduleSave();
    }

    @Override
    public @NotNull String dynamicdimensions$describeFailures() {
        StringBuilder description = new StringBuilder();
        if (!this.dynamicdimensions$failed.isEmpty()) {
            description.append("failed saved data write(s) ").append(this.dynamicdimensions$failed.stream().map(type -> type.id().toString()).sorted().toList());
        }
        if (this.dynamicdimensions$chainBroken) {
            if (!description.isEmpty()) description.append(", ");
            description.append("the saved data write chain failed");
        }
        return description.toString();
    }
}
