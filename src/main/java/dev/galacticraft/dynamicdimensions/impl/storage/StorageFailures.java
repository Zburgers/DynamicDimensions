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

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Records storage write and close failures that vanilla only logs.
 *
 * <p>In 26.2 several save paths swallow I/O errors: {@code SavedDataStorage#tryWrite} logs and returns,
 * {@code IOWorker#runStore} logs and fails a future nobody joins once the chunk was unloaded,
 * {@code MinecraftServer#reportChunkSaveFailure} logs, and {@code IOWorker#close} logs a failure to close the region
 * files. A dimension must not be unregistered (or have its files deleted) on the strength of a save that may have
 * failed, so the removal procedure takes a {@link #mark()} before saving and checks {@link #failedSince} afterwards.</p>
 *
 * <p>Failures are recorded from I/O threads; the history is bounded, and a check whose mark has fallen out of the
 * history conservatively reports a failure.</p>
 */
@ApiStatus.Internal
public final class StorageFailures {
    private static final int MAX_ENTRIES = 1024;
    private static final Deque<Entry> ENTRIES = new ArrayDeque<>();
    private static long sequence;
    /** Sequence number of the oldest failure that was dropped from the history. */
    private static long dropped;

    private record Entry(long seq, @Nullable ResourceKey<Level> dimension, @Nullable Path path) {}

    private StorageFailures() {}

    /**
     * Records a failure of the storage of {@code dimension}.
     */
    public static void record(@Nullable ResourceKey<Level> dimension) {
        if (dimension != null) add(new Entry(0, dimension, null));
    }

    /**
     * Records a failure to write {@code path} (resolved against the working directory).
     */
    public static void record(@Nullable Path path) {
        if (path != null) add(new Entry(0, null, path.toAbsolutePath().normalize()));
    }

    private static synchronized void add(Entry entry) {
        ENTRIES.addLast(new Entry(++sequence, entry.dimension(), entry.path()));
        while (ENTRIES.size() > MAX_ENTRIES) {
            dropped = ENTRIES.removeFirst().seq();
        }
    }

    /**
     * @return a mark to pass to {@link #failedSince}
     */
    public static synchronized long mark() {
        return sequence;
    }

    /**
     * @param dir the dimension's storage directory
     * @return {@code true} if a failure of {@code dimension}'s storage, or of a file inside {@code dir}, was recorded
     * after {@code mark} (or may have been, if the history no longer reaches back that far)
     */
    public static synchronized boolean failedSince(long mark, @NotNull ResourceKey<Level> dimension, @NotNull Path dir) {
        if (dropped > mark) return true;
        Path normalized = dir.toAbsolutePath().normalize();
        for (Entry entry : ENTRIES) {
            if (entry.seq() <= mark) continue;
            if (dimension.equals(entry.dimension())) return true;
            if (entry.path() != null && entry.path().startsWith(normalized)) return true;
        }
        return false;
    }
}
