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

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The outstanding write failures of one {@link IOWorker} (chunk, entity or poi storage of a level), which vanilla only
 * logs.
 *
 * <p>A failure stays outstanding until the same position is written successfully: an unrelated successful write does
 * not clear it. Vanilla marks a chunk as saved before its write completes and would not save it again, so the data of
 * a failed write is kept (for up to {@link #MAX_RETAINED} positions per worker) to write it again. A chunk that is
 * still loaded is saved again from memory instead (see {@link LevelStorageGuard#retry}), which needs no kept data. A
 * failure whose data is not available ({@link #lost}) can only be cleared by a later successful write of that
 * position.</p>
 *
 * <p>Failures are recorded on the worker's I/O thread; all methods are thread-safe.</p>
 */
@ApiStatus.Internal
public final class ChunkWriteFailures {
    public static final int MAX_RETAINED = 64;

    private record Failure(@Nullable CompoundTag data, boolean retained) {}

    private static final Failure LOST = new Failure(null, false);

    private final Map<ChunkPos, Failure> failures = new LinkedHashMap<>();
    private int retained;
    private boolean closeFailed;
    private boolean flushFailed;

    /** A write of {@code data} (where {@code null} deletes the chunk) to {@code pos} failed. */
    public synchronized void failed(@NotNull ChunkPos pos, @Nullable CompoundTag data) {
        Failure previous = this.failures.get(pos);
        boolean retain = (previous != null && previous.retained()) || this.retained < MAX_RETAINED;
        this.put(pos, retain ? new Failure(data, true) : LOST);
    }

    /** A save of {@code pos} failed before its data reached the worker. */
    public synchronized void lost(@NotNull ChunkPos pos) {
        this.put(pos, LOST);
    }

    /** {@code pos} was written successfully. */
    public synchronized void succeeded(@NotNull ChunkPos pos) {
        this.put(pos, null);
    }

    private void put(@NotNull ChunkPos pos, @Nullable Failure failure) {
        Failure previous = failure == null ? this.failures.remove(pos) : this.failures.put(pos, failure);
        if (previous != null && previous.retained()) this.retained--;
        if (failure != null && failure.retained()) this.retained++;
    }

    public synchronized void closeFailed() {
        this.closeFailed = true;
    }

    /** Result of the last flush (fsync) requested by {@link LevelStorageGuard}. */
    public synchronized void flushed(boolean success) {
        this.flushFailed = !success;
    }

    public synchronized boolean isEmpty() {
        return this.failures.isEmpty() && !this.closeFailed && !this.flushFailed;
    }

    /** The positions whose last write failed. */
    public synchronized @NotNull List<ChunkPos> positions() {
        return List.copyOf(this.failures.keySet());
    }

    /**
     * Writes the kept data of every failed position again, except for the positions in {@code skip} (written again by
     * other means).
     */
    public void retry(@NotNull IOWorker worker, @NotNull Set<ChunkPos> skip) {
        Map<ChunkPos, Failure> snapshot;
        synchronized (this) {
            snapshot = new LinkedHashMap<>(this.failures);
        }
        snapshot.forEach((pos, failure) -> {
            if (failure.retained() && !skip.contains(pos)) worker.store(pos, failure.data());
        });
    }

    public synchronized @NotNull String describe() {
        List<String> parts = new ArrayList<>();
        if (!this.failures.isEmpty()) {
            long lost = this.failures.values().stream().filter(f -> !f.retained()).count();
            parts.add(this.failures.size() + " failed chunk write(s) " + this.failures.keySet().stream().limit(8).toList()
                    + (lost > 0 ? " (" + lost + " without data to write again)" : ""));
        }
        if (this.flushFailed) parts.add("flushing to disk failed");
        if (this.closeFailed) parts.add("closing the region files failed");
        return String.join(", ", parts);
    }
}
