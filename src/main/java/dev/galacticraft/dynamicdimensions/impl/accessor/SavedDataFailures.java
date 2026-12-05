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
package dev.galacticraft.dynamicdimensions.impl.accessor;

import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;

/**
 * Implemented by {@code SavedDataStorage} (see {@code SavedDataStorageMixin}): tracks the saved data whose last write
 * failed (vanilla only logs it) until it is written successfully. Everything except {@link #dynamicdimensions$hasFailures}
 * and {@link #dynamicdimensions$describeFailures} must be called on the thread that owns the storage (the server
 * thread).
 */
public interface SavedDataFailures {
    /** @return the chain of all scheduled writes (completes when every write scheduled so far has run) */
    @NotNull CompletableFuture<?> dynamicdimensions$pendingWrites();

    /**
     * Records that the write chain completed exceptionally (a write threw an unchecked exception): vanilla chains every
     * later write onto it, so they are all skipped.
     */
    void dynamicdimensions$markChainBroken();

    boolean dynamicdimensions$hasFailures();

    /**
     * Marks the saved data whose write failed as dirty again (all cached data if the chain broke, after replacing the
     * broken chain) and schedules a save.
     */
    void dynamicdimensions$retryFailures();

    @NotNull String dynamicdimensions$describeFailures();
}
