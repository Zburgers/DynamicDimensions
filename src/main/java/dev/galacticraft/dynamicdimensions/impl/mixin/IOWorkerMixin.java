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

import dev.galacticraft.dynamicdimensions.impl.accessor.IOWorkerFailures;
import dev.galacticraft.dynamicdimensions.impl.storage.ChunkWriteFailures;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import org.jetbrains.annotations.NotNull;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.HashSet;
import java.util.SequencedMap;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Tracks the write and close failures {@code IOWorker} only logs (see {@link ChunkWriteFailures}). All stores of one
 * worker run on its consecutive executor, so failures and successes are recorded in write order.
 */
@Mixin(IOWorker.class)
public abstract class IOWorkerMixin implements IOWorkerFailures {
    @Shadow @Final
    private SequencedMap<ChunkPos, IOWorker.PendingStore> pendingWrites;

    @Shadow
    private <T> CompletableFuture<T> submitThrowingTask(IOWorker.ThrowingSupplier<T> task) {
        throw new AssertionError();
    }

    @Unique
    private final ChunkWriteFailures dynamicdimensions$failures = new ChunkWriteFailures();
    // Worker-thread only. An older write can still be pending when a newer serialization fails at the same position.
    @Unique
    private final Set<ChunkPos> dynamicdimensions$supersededWrites = new HashSet<>();

    @Redirect(method = "store(Lnet/minecraft/world/level/ChunkPos;Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/storage/IOWorker;submitTask(Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;"))
    private <T> CompletableFuture<T> dynamicdimensions$submitStore(IOWorker worker, Supplier<T> task, ChunkPos pos, Supplier<?> data) {
        // Vanilla's submitTask leaves the write future incomplete when the chunk serialization supplier throws.
        return this.submitThrowingTask(() -> {
            try {
                T result = task.get();
                this.dynamicdimensions$supersededWrites.remove(pos);
                return result;
            } catch (RuntimeException e) {
                this.dynamicdimensions$recordSerializationFailure(pos);
                throw e;
            }
        });
    }

    @Override
    public void dynamicdimensions$enqueueSerializationFailure(@NotNull ChunkPos pos) {
        this.submitThrowingTask(() -> {
            this.dynamicdimensions$recordSerializationFailure(pos);
            return null;
        });
    }

    @Unique
    private void dynamicdimensions$recordSerializationFailure(ChunkPos pos) {
        if (this.pendingWrites.containsKey(pos)) this.dynamicdimensions$supersededWrites.add(pos);
        this.dynamicdimensions$failures.lost(pos);
    }

    @Inject(method = "runStore", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;completeExceptionally(Ljava/lang/Throwable;)Z"))
    private void dynamicdimensions$recordStoreFailure(ChunkPos pos, IOWorker.PendingStore write, CallbackInfo ci) {
        if (!this.dynamicdimensions$supersededWrites.remove(pos)) {
            this.dynamicdimensions$failures.failed(pos, write.data);
        }
    }

    @Inject(method = "runStore", at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;complete(Ljava/lang/Object;)Z"))
    private void dynamicdimensions$recordStoreSuccess(ChunkPos pos, IOWorker.PendingStore write, CallbackInfo ci) {
        if (!this.dynamicdimensions$supersededWrites.remove(pos)) {
            this.dynamicdimensions$failures.succeeded(pos);
        }
    }

    @Inject(method = "close", at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V"))
    private void dynamicdimensions$recordCloseFailure(CallbackInfo ci) {
        this.dynamicdimensions$failures.closeFailed();
    }

    @Override
    public @NotNull ChunkWriteFailures dynamicdimensions$failures() {
        return this.dynamicdimensions$failures;
    }
}
