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
package dev.galacticraft.dynamicdimensions.impl.storage;

import dev.galacticraft.dynamicdimensions.impl.accessor.IOWorkerFailures;
import dev.galacticraft.dynamicdimensions.impl.accessor.SavedDataFailures;
import dev.galacticraft.dynamicdimensions.impl.mixin.ChunkMapAccessor;
import dev.galacticraft.dynamicdimensions.impl.mixin.EntityStorageAccessor;
import dev.galacticraft.dynamicdimensions.impl.mixin.PersistentEntitySectionManagerAccessor;
import dev.galacticraft.dynamicdimensions.impl.mixin.SectionStorageAccessor;
import dev.galacticraft.dynamicdimensions.impl.mixin.ServerLevelAccessor;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The storages of one level that write asynchronously: its saved data and its chunk, poi and entity region storages.
 *
 * <p>Vanilla only logs most write failures, and {@code ServerLevel#save(..., flush=true, ...)} does not wait for saved
 * data writes that were scheduled before it (an autosave, for example). A dimension must not be dropped (or have its
 * files deleted) while a write is pending or after a write failed, so the removal procedure {@link #drain drains}
 * every pending write, {@link #retry writes failed data again} and only proceeds once {@link #failures()} is empty.
 * Failures are tracked per storage until the failed data is written successfully (see {@link ChunkWriteFailures} and
 * {@link SavedDataFailures}).</p>
 */
@ApiStatus.Internal
public final class LevelStorageGuard {
    private final SavedDataFailures savedData;
    private final ChunkMap chunkMap;
    /** Worker by storage name (chunk, poi, entities); a missing storage is {@code null}. */
    private final Map<String, @Nullable IOWorker> workers = new LinkedHashMap<>();

    private LevelStorageGuard(@NotNull ServerLevel level) {
        this.savedData = (SavedDataFailures) level.getDataStorage();
        ChunkMap chunkMap = level.getChunkSource().chunkMap;
        this.chunkMap = chunkMap;
        this.workers.put("chunk", worker(chunkMap));
        this.workers.put("poi", worker(((SectionStorageAccessor) ((ChunkMapAccessor) chunkMap).dynamicdimensions$getPoiManager()).dynamicdimensions$getSimpleRegionStorage()));
        Object entityStorage = ((PersistentEntitySectionManagerAccessor) ((ServerLevelAccessor) level).dynamicdimensions$getEntityManager()).dynamicdimensions$getPermanentStorage();
        this.workers.put("entities", entityStorage instanceof EntityStorage storage ? worker(((EntityStorageAccessor) storage).dynamicdimensions$getSimpleRegionStorage()) : null);
    }

    public static @NotNull LevelStorageGuard of(@NotNull ServerLevel level) {
        return new LevelStorageGuard(level);
    }

    private static @Nullable IOWorker worker(@NotNull SimpleRegionStorage storage) {
        return storage.chunkScanner() instanceof IOWorker worker ? worker : null;
    }

    public void recoverSavedDataChain() {
        if (this.savedData.dynamicdimensions$pendingWrites().isCompletedExceptionally()) {
            this.savedData.dynamicdimensions$markChainBroken();
            this.savedData.dynamicdimensions$retryFailures();
        }
    }

    /**
     * Waits until every write scheduled so far has run and the region files are flushed. A failed write is recorded
     * by the storage (it shows up in {@link #failures()}); the wait itself never throws. Must not be called after the
     * level was closed.
     *
     * @return {@code false} if the writes did not finish before {@code deadline} ({@link Util#getNanos()} time)
     */
    public boolean drain(long deadline) {
        CompletableFuture<?> savedDataWrites = this.savedData.dynamicdimensions$pendingWrites();
        switch (await(savedDataWrites, deadline)) {
            case TIMEOUT -> {
                return false;
            }
            case FAILED -> this.savedData.dynamicdimensions$markChainBroken();
            case DONE -> {}
        }
        for (IOWorker worker : this.workers.values()) {
            if (worker == null) continue;
            switch (await(worker.synchronize(true), deadline)) {
                case TIMEOUT -> {
                    return false;
                }
                // a failed write is recorded by the worker; the flush did not run
                case FAILED -> failures(worker).flushed(false);
                case DONE -> failures(worker).flushed(true);
            }
        }
        return true;
    }

    /**
     * Writes the data of every failed write again: saved data is marked dirty and saved again, a failed chunk that is
     * still loaded is saved again from memory, and the kept data of other failed writes is written again. Call
     * {@link #drain} afterwards to wait for the writes. Server thread only.
     */
    public void retry() {
        if (this.savedData.dynamicdimensions$hasFailures()) {
            this.savedData.dynamicdimensions$retryFailures();
        }
        IOWorker chunkWorker = this.workers.get("chunk");
        Set<ChunkPos> retriedFromMemory = new HashSet<>();
        if (chunkWorker != null) {
            ChunkMapAccessor accessor = (ChunkMapAccessor) this.chunkMap;
            for (ChunkPos pos : failures(chunkWorker).positions()) {
                ChunkHolder holder = accessor.dynamicdimensions$getVisibleChunkIfPresent(pos.pack());
                ChunkAccess chunk = holder == null ? null : holder.getLatestChunk();
                // any loaded chunk, proto chunks included (as vanilla's periodic save does)
                if (chunk != null) {
                    // A failed attempt here must not be covered up by writing an earlier snapshot.
                    retriedFromMemory.add(pos);
                    chunk.markUnsaved();
                    accessor.dynamicdimensions$save(chunk);
                }
            }
        }
        for (IOWorker worker : this.workers.values()) {
            if (worker != null && !failures(worker).isEmpty()) {
                failures(worker).retry(worker, worker == chunkWorker ? retriedFromMemory : Set.of());
            }
        }
    }

    /**
     * @return a description of every outstanding failure (empty if there is none)
     */
    public @NotNull List<String> failures() {
        List<String> failures = new ArrayList<>();
        if (this.savedData.dynamicdimensions$hasFailures()) {
            failures.add("saved data: " + this.savedData.dynamicdimensions$describeFailures());
        }
        this.workers.forEach((name, worker) -> {
            if (worker == null) {
                failures.add(name + " storage: not found, cannot verify its writes");
            } else if (!failures(worker).isEmpty()) {
                failures.add(name + " storage: " + failures(worker).describe());
            }
        });
        return failures;
    }

    private static @NotNull ChunkWriteFailures failures(@NotNull IOWorker worker) {
        return ((IOWorkerFailures) worker).dynamicdimensions$failures();
    }

    private enum Result { DONE, FAILED, TIMEOUT }

    private static @NotNull Result await(@NotNull Future<?> future, long deadline) {
        try {
            future.get(Math.max(0, deadline - Util.getNanos()), TimeUnit.NANOSECONDS);
            return Result.DONE;
        } catch (ExecutionException | java.util.concurrent.CancellationException e) {
            return Result.FAILED;
        } catch (TimeoutException e) {
            return Result.TIMEOUT;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.TIMEOUT;
        }
    }
}
